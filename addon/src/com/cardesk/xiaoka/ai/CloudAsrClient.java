package com.cardesk.xiaoka.ai;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.text.TextUtils;
import android.util.Log;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Zero-idle-overhead optional Cloud ASR takeover for 820A + 4GB RAM.
 *
 * - Idle RAM / CPU: 0 MB / 0% (completely dormant until VR wakes up AND asr_mode == "cloud").
 * - Capture: prioritizes in-process hardware-AEC PCM tapped from PcmPlugin.regDataCallback/singleDataCallback;
 *   if no PcmPlugin frames arrive within 180ms, opens a short-lived AudioRecord(16kHz, MONO, PCM16)
 *   strictly for the active utterance (capped at 10s = 320 KB) and releases immediately on stop.
 * - Upload: wraps PCM in a 44-byte WAV header and POSTs multipart/form-data to any OpenAI-compatible
 *   /v1/audio/transcriptions endpoint (SiliconFlow SenseVoiceSmall / Groq Whisper-v3-Turbo / OpenAI Whisper).
 * - Failure / offline: transparently falls back to stock ASR text.
 */
public final class CloudAsrClient {
    private static final String TAG = "XiaokaAI.ASR";
    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_PCM_BYTES = SAMPLE_RATE * 2 * 10; // 10 seconds @ 16kHz 16-bit mono = 320 KB
    private static final int MIN_PCM_BYTES = SAMPLE_RATE * 2 / 4;  // 250 ms minimum valid audio

    public interface Callback {
        void onResult(String transcript, boolean fromCloud);
    }

    private static final ExecutorService UPLOAD_EXEC = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();

    private static volatile boolean sCapturing = false;
    private static volatile boolean sGotPluginPcm = false;
    private static volatile boolean sFallbackActive = false;
    private static ByteArrayOutputStream sPcmBuf;

    /** Hooked from PcmPlugin.regDataCallback([B) — hardware AEC recognition stream. */
    public static void onRegPcm(byte[] data) {
        if (!sCapturing || data == null || data.length == 0) return;
        sGotPluginPcm = true;
        appendPcm(data, data.length);
    }

    /** Hooked from PcmPlugin.singleDataCallback([B) — fallback AEC stream if regData is silent. */
    public static void onSinglePcm(byte[] data) {
        if (!sCapturing || sGotPluginPcm || data == null || data.length == 0) return;
        sGotPluginPcm = true;
        appendPcm(data, data.length);
    }

    private static void appendPcm(byte[] data, int len) {
        synchronized (LOCK) {
            if (!sCapturing || sPcmBuf == null) return;
            if (sPcmBuf.size() + len <= MAX_PCM_BYTES) {
                sPcmBuf.write(data, 0, len);
            }
        }
    }

    public static void startCaptureIfEnabled() {
        AiConfig cfg = AiConfig.get();
        if (!cfg.isCloudAsrReady() || !StockBridge.isNetworkAvailable()) {
            return;
        }
        // CRITICAL 820A HARDWARE CONSTRAINT:
        // On real 820A hardware, Nuance captures 7-channel raw audio directly from ALSA via
        // libnuanceAudio.so (XKVrEngine.mIsSupportPcmPlugin == false, StarRec_PAL_AudioStreamOpen).
        // Opening any competing AudioRecord starves Nuance's hardware DMA thread (RED ALERT timeout),
        // breaking onboard WUW / PTT / ASR entirely. AudioRecord fallback is STRICTLY allowed only on
        // E03 or when PcmPlugin pushed frames.
        synchronized (LOCK) {
            sPcmBuf = new ByteArrayOutputStream(32768);
            sGotPluginPcm = false;
            sCapturing = true;
        }
        Log.i(TAG, "Cloud ASR capture started (waiting for PcmPlugin frames)");

        // Only on non-820A platforms (e.g. E03) where AudioRecord does not conflict with ALSA:
        if (StockBridge.isE03()) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(180L);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    if (!sCapturing || sGotPluginPcm) return;
                    runFallbackAudioRecord();
                }
            }, "XiaokaAiAsrRec");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void runFallbackAudioRecord() {
        AudioRecord rec = null;
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 3200;
            rec = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, 3200));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                rec = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        Math.max(minBuf, 3200));
            }
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "Fallback AudioRecord init failed");
                return;
            }
            sFallbackActive = true;
            rec.startRecording();
            byte[] chunk = new byte[1280]; // 40ms
            while (sCapturing && !sGotPluginPcm) {
                int n = rec.read(chunk, 0, chunk.length);
                if (n > 0) {
                    appendPcm(chunk, n);
                    synchronized (LOCK) {
                        if (sPcmBuf != null && sPcmBuf.size() >= MAX_PCM_BYTES) break;
                    }
                } else {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Fallback AudioRecord error: " + t.getMessage());
        } finally {
            sFallbackActive = false;
            if (rec != null) {
                try { rec.stop(); } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
            }
        }
    }

    public static void cancelCapture() {
        synchronized (LOCK) {
            sCapturing = false;
            sPcmBuf = null;
        }
    }

    /**
     * Stop capture and transcribe via Cloud ASR. Falls back to stockFallbackText on any failure
     * or if captured audio is too short (< 250ms).
     */
    public static void stopAndTranscribe(final String stockFallbackText, final Callback cb) {
        final byte[] pcm;
        synchronized (LOCK) {
            sCapturing = false;
            pcm = (sPcmBuf != null) ? sPcmBuf.toByteArray() : null;
            sPcmBuf = null;
        }
        final AiConfig cfg = AiConfig.get();
        if (!cfg.isCloudAsrReady() || !StockBridge.isNetworkAvailable()
                || pcm == null || pcm.length < MIN_PCM_BYTES) {
            cb.onResult(stockFallbackText, false);
            return;
        }
        transcribePcmAsync(pcm, stockFallbackText, cb);
    }

    /** Direct PCM transcription entry (also used for end-to-end testing via AI_CMD). */
    public static void transcribePcmAsync(final byte[] pcm, final String fallbackText, final Callback cb) {
        final AiConfig cfg = AiConfig.get();
        UPLOAD_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    byte[] wav = wrapWav(pcm, SAMPLE_RATE, 1, 16);
                    String text = uploadWavMultipart(cfg, wav);
                    if (!TextUtils.isEmpty(text)) {
                        long cost = System.currentTimeMillis() - t0;
                        Log.i(TAG, "Cloud ASR ok (" + cost + "ms, " + wav.length + "B): " + text);
                        cb.onResult(text.trim(), true);
                        return;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Cloud ASR failed, falling back to stock ASR: " + t.getMessage());
                }
                cb.onResult(fallbackText, false);
            }
        });
    }

    private static String uploadWavMultipart(AiConfig cfg, byte[] wavBytes) throws Exception {
        String boundary = "----XiaokaAiAsr" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(cfg.asrUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(Math.max(cfg.connectTimeoutMs, 6000));
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        String key = !TextUtils.isEmpty(cfg.asrApiKey) ? cfg.asrApiKey : cfg.apiKey;
        if (!TextUtils.isEmpty(key)) {
            conn.setRequestProperty("Authorization", "Bearer " + key);
        }

        try (OutputStream os = conn.getOutputStream()) {
            // model field
            writeFormField(os, boundary, "model",
                    TextUtils.isEmpty(cfg.asrModel) ? "FunAudioLLM/SenseVoiceSmall" : cfg.asrModel);
            // language hint (zh)
            if (!TextUtils.isEmpty(cfg.asrLanguage)) {
                writeFormField(os, boundary, "language", cfg.asrLanguage);
            }
            // audio file part
            String fileHdr = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n";
            os.write(fileHdr.getBytes(StandardCharsets.UTF_8));
            os.write(wavBytes);
            os.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readAll(is);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("ASR HTTP " + code + ": " + resp);
        }
        JSONObject obj = new JSONObject(resp);
        return obj.optString("text", "");
    }

    private static void writeFormField(OutputStream os, String boundary, String name, String value) throws Exception {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        os.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] wrapWav(byte[] pcm, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int dataSize = pcm.length;
        int chunkSize = 36 + dataSize;
        byte[] out = new byte[44 + dataSize];
        // RIFF header
        out[0] = 'R'; out[1] = 'I'; out[2] = 'F'; out[3] = 'F';
        putLe32(out, 4, chunkSize);
        out[8] = 'W'; out[9] = 'A'; out[10] = 'V'; out[11] = 'E';
        // fmt subchunk
        out[12] = 'f'; out[13] = 'm'; out[14] = 't'; out[15] = ' ';
        putLe32(out, 16, 16);
        putLe16(out, 20, 1); // PCM
        putLe16(out, 22, channels);
        putLe32(out, 24, sampleRate);
        putLe32(out, 28, byteRate);
        putLe16(out, 32, channels * bitsPerSample / 8);
        putLe16(out, 34, bitsPerSample);
        // data subchunk
        out[36] = 'd'; out[37] = 'a'; out[38] = 't'; out[39] = 'a';
        putLe32(out, 40, dataSize);
        System.arraycopy(pcm, 0, out, 44, dataSize);
        return out;
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 4096) {
                sb.append(line);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
