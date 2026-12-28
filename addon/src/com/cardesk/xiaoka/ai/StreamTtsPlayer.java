package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.text.TextUtils;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Ultra-lightweight TTS player for 820A+4GB:
 * - Cloud mode: fetches low-bitrate MP3 via OpenAI-compatible /audio/speech, plays via MediaPlayer,
 *   and immediately releases MediaPlayer + deletes temp file.
 * - Fallback: automatically falls back to stock XCTtsService (offline) on any error or when tts_mode="stock".
 */
public final class StreamTtsPlayer {
    private static final String TAG = "XiaokaAI.TTS";
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean sCancelled = new AtomicBoolean(false);
    private static volatile MediaPlayer sPlayer;

    public static void stop() {
        sCancelled.set(true);
        MediaPlayer mp = sPlayer;
        sPlayer = null;
        if (mp != null) {
            try {
                if (mp.isPlaying()) mp.stop();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
        StockBridge.stopStockTts();
    }

    public static void speak(final String text, final Runnable onComplete) {
        if (TextUtils.isEmpty(text)) {
            if (onComplete != null) onComplete.run();
            return;
        }
        sCancelled.set(false);
        final AiConfig cfg = AiConfig.get();
        if (!cfg.isCloudTtsReady() || !StockBridge.isNetworkAvailable()) {
            StockBridge.playStockTts(text, onComplete);
            return;
        }
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                if (sCancelled.get()) return;
                File tmp = null;
                try {
                    tmp = fetchCloudAudio(cfg, text);
                    if (sCancelled.get() || tmp == null || !tmp.exists() || tmp.length() == 0) {
                        cleanup(tmp);
                        if (!sCancelled.get()) {
                            StockBridge.playStockTts(text, onComplete);
                        }
                        return;
                    }
                    playFile(tmp, onComplete);
                } catch (Throwable t) {
                    Log.w(TAG, "Cloud TTS failed, fallback to stock XCTtsService: " + t.getMessage());
                    cleanup(tmp);
                    if (!sCancelled.get()) {
                        StockBridge.playStockTts(text, onComplete);
                    }
                }
            }
        });
    }

    private static File fetchCloudAudio(AiConfig cfg, String text) throws Exception {
        Context ctx = StockBridge.getAppContext();
        File cacheDir = (ctx != null && ctx.getCacheDir() != null)
                ? ctx.getCacheDir() : new File("/sdcard/xiaoka_ai");
        File out = new File(cacheDir, "ai_tts_" + System.currentTimeMillis() + ".mp3");

        HttpURLConnection conn = (HttpURLConnection) new URL(cfg.ttsUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(Math.max(cfg.connectTimeoutMs, 5000));
        conn.setReadTimeout(Math.max(cfg.readTimeoutMs, 12000));
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        String key = !TextUtils.isEmpty(cfg.ttsApiKey) ? cfg.ttsApiKey : cfg.apiKey;
        if (!TextUtils.isEmpty(key)) {
            conn.setRequestProperty("Authorization", "Bearer " + key);
        }

        JSONObject body = new JSONObject();
        body.put("model", cfg.ttsModel);
        body.put("voice", cfg.ttsVoice);
        body.put("input", text);
        body.put("response_format", "mp3");

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }

        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IllegalStateException("TTS HTTP " + code);
        }
        try (InputStream is = conn.getInputStream();
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) {
                if (sCancelled.get()) {
                    conn.disconnect();
                    cleanup(out);
                    return null;
                }
                fos.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        return out;
    }

    private static void playFile(final File file, final Runnable onComplete) throws Exception {
        final MediaPlayer mp = new MediaPlayer();
        sPlayer = mp;
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
        mp.setDataSource(file.getAbsolutePath());
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mediaPlayer) {
                releasePlayer(mediaPlayer, file);
                if (!sCancelled.get() && onComplete != null) {
                    onComplete.run();
                }
            }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
                releasePlayer(mediaPlayer, file);
                if (!sCancelled.get() && onComplete != null) {
                    onComplete.run();
                }
                return true;
            }
        });
        mp.prepare();
        if (sCancelled.get()) {
            releasePlayer(mp, file);
            return;
        }
        mp.start();
    }

    private static void releasePlayer(MediaPlayer mp, File file) {
        if (sPlayer == mp) {
            sPlayer = null;
        }
        try {
            mp.release();
        } catch (Throwable ignored) {
        }
        cleanup(file);
    }

    private static void cleanup(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
