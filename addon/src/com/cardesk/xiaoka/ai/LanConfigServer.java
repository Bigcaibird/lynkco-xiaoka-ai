package com.cardesk.xiaoka.ai;

import android.text.TextUtils;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * On-demand ultra-lightweight LAN HTTP config server (port 18920).
 * Starts ONLY when the config panel is opened and shuts down immediately on close (0 idle RAM/CPU).
 */
public final class LanConfigServer {
    private static final String TAG = "XiaokaAI.WebCfg";
    public static final int PORT = 18920;

    private static volatile ServerSocket sServer;
    private static volatile Thread sThread;
    private static volatile Runnable sOnConfigUpdated;

    public static synchronized String start(Runnable onConfigUpdated) {
        sOnConfigUpdated = onConfigUpdated;
        if (sServer == null || sServer.isClosed()) {
            try {
                final ServerSocket ss = new ServerSocket(PORT);
                sServer = ss;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        Log.i(TAG, "LAN config server started on port " + PORT);
                        while (!ss.isClosed()) {
                            try {
                                final Socket client = ss.accept();
                                handleClient(client);
                            } catch (Throwable ignored) {
                            }
                        }
                        Log.i(TAG, "LAN config server stopped");
                    }
                }, "XiaokaAiWebCfg");
                t.setDaemon(true);
                t.start();
                sThread = t;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to start LAN config server: " + t.getMessage());
            }
        }
        return "http://" + getLanIpAddress() + ":" + PORT;
    }

    public static synchronized void stop() {
        ServerSocket ss = sServer;
        sServer = null;
        sThread = null;
        sOnConfigUpdated = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static String getLanIpAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "127.0.0.1";
    }

    private static void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(5000);
            java.io.InputStream is = sock.getInputStream();
            java.io.ByteArrayOutputStream hdrBuf = new java.io.ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0, cur;
            while ((cur = is.read()) != -1) {
                hdrBuf.write(cur);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && cur == '\n') {
                    break;
                }
                prev3 = prev2; prev2 = prev1; prev1 = cur;
                if (hdrBuf.size() > 16384) return;
            }
            String headerText = new String(hdrBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = headerText.split("\r\n");
            if (lines.length == 0 || TextUtils.isEmpty(lines[0])) return;
            String[] parts = lines[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/";

            int contentLen = 0;
            for (int i = 1; i < lines.length; i++) {
                String header = lines[i];
                int colon = header.indexOf(':');
                if (colon > 0 && "content-length".equalsIgnoreCase(header.substring(0, colon).trim())) {
                    try {
                        contentLen = Integer.parseInt(header.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            String body = "";
            if (contentLen > 0 && contentLen < 65536) {
                byte[] buf = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = is.read(buf, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            OutputStream os = sock.getOutputStream();
            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                sendResponse(os, 200, "text/html; charset=UTF-8", buildHtmlPage());
            } else if ("GET".equals(method) && "/api/config".equals(path)) {
                sendResponse(os, 200, "application/json; charset=UTF-8", AiConfig.get().toJson().toString());
            } else if ("POST".equals(method) && "/api/save".equals(path)) {
                JSONObject in = new JSONObject(body);
                boolean ok = AiConfig.saveFromJson(in);
                Runnable cb = sOnConfigUpdated;
                if (ok && cb != null) cb.run();
                JSONObject res = new JSONObject();
                res.put("ok", ok);
                res.put("message", ok ? "已保存到车机并热生效" : "保存失败");
                sendResponse(os, 200, "application/json; charset=UTF-8", res.toString());
            } else if ("POST".equals(method) && "/api/test".equals(path)) {
                JSONObject in = TextUtils.isEmpty(body) ? AiConfig.get().toJson() : new JSONObject(body);
                JSONObject res = testLlmConnection(
                        in.optString("api_base_url", AiConfig.get().apiBaseUrl),
                        in.optString("api_key", AiConfig.get().apiKey),
                        in.optString("model", AiConfig.get().model));
                sendResponse(os, 200, "application/json; charset=UTF-8", res.toString());
            } else {
                sendResponse(os, 404, "text/plain; charset=UTF-8", "Not Found");
            }
        } catch (Throwable t) {
            Log.d(TAG, "Client error: " + t.getMessage());
        } finally {
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static JSONObject testLlmConnection(String url, String key, String model) {
        JSONObject out = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            if (TextUtils.isEmpty(url) || TextUtils.isEmpty(key)) {
                out.put("ok", false);
                out.put("message", "请先填写 API URL 和 API Key");
                return out;
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Authorization", "Bearer " + key);

            JSONObject req = new JSONObject();
            req.put("model", TextUtils.isEmpty(model) ? "deepseek-chat" : model);
            req.put("stream", false);
            req.put("max_tokens", 16);
            req.put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "user").put("content", "回复两个字：正常")));
            try (OutputStream os = conn.getOutputStream()) {
                os.write(req.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            long cost = System.currentTimeMillis() - t0;
            conn.disconnect();
            out.put("ok", code >= 200 && code < 300);
            out.put("latency_ms", cost);
            out.put("message", (code >= 200 && code < 300)
                    ? ("连接成功 (" + cost + " ms)") : ("HTTP " + code));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("message", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void sendResponse(OutputStream os, int code, String contentType, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        os.write(hdr.getBytes(StandardCharsets.UTF_8));
        os.write(bytes);
        os.flush();
    }

    private static String buildHtmlPage() {
        String plat = StockBridge.isE03() ? "E03" : "820A";
        return "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>领克" + plat + " 小咔AI配置</title><style>"
            + "body{font-family:-apple-system,sans-serif;background:#0f1419;color:#e7edf3;margin:0;padding:16px}"
            + ".card{max-width:520px;margin:0 auto;background:#1a222c;border-radius:14px;padding:18px;box-shadow:0 6px 24px rgba(0,0,0,.35)}"
            + "h2{margin:0 0 12px;font-size:19px}label{display:block;font-size:13px;color:#9fb0c3;margin:10px 0 4px}"
            + "input,select{width:100%;box-sizing:border-box;padding:10px;border-radius:8px;border:1px solid #303d4d;background:#0f1419;color:#fff;font-size:14px}"
            + ".presets{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0 12px}"
            + ".presets button{padding:6px 10px;border-radius:8px;border:1px solid #384a5e;background:#24303e;color:#d6e4f0;font-size:12px}"
            + ".actions{display:flex;gap:10px;margin-top:16px}"
            + ".btn{flex:1;padding:12px;border:none;border-radius:10px;font-size:15px;font-weight:600}"
            + ".primary{background:#10b981;color:#052e1f}.secondary{background:#2d3b4e;color:#e7edf3}"
            + "#msg{margin-top:12px;font-size:13px;color:#34d399;min-height:20px}"
            + "</style></head><body><div class='card'><h2>小咔 AI 车机配置（" + plat + "）</h2>"
            + "<div class='presets'>"
            + "<button style='background:#1e3a5f;border-color:#38bdf8;color:#e0f2fe;font-weight:600' onclick=\"sf()\">硅基流动(文本+ASR一键)</button>"
            + "<button onclick=\"p('https://api.deepseek.com/v1/chat/completions','deepseek-chat')\">DeepSeek</button>"
            + "<button onclick=\"p('https://ark.cn-beijing.volces.com/api/v3/chat/completions','ep-你的接入点')\">豆包(火山)</button>"
            + "<button onclick=\"p('https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions','qwen-plus')\">通义千问</button>"
            + "<button onclick=\"p('https://open.bigmodel.cn/api/paas/v4/chat/completions','glm-4-flash')\">智谱GLM</button>"
            + "<button onclick=\"p('https://generativelanguage.googleapis.com/v1beta/openai/chat/completions','gemini-2.5-flash')\">Gemini</button>"
            + "</div>"
            + "<label>API 地址 (OpenAI 兼容)</label><input id='url'>"
            + "<label>API Key</label><input id='key' type='password' placeholder='粘贴 sk-...'>"
            + "<label>模型名称 (Model)</label><input id='model'>"
            + "<label>自定义唤醒词（2~8字，保存即生效）</label><input id='wuw' placeholder='例如：贾维斯'>"
            + "<label>语音识别 (ASR) 模式</label><select id='asr_mode' onchange='syncCloud()'><option value='stock'>本地原厂识别 (Nuance/OneCloud，零流量)</option><option value='cloud'>云端高精度 ASR 接管（方言/英文歌名/高噪大幅提升，断网自动回落）</option></select>"
            + "<div id='cloud_asr_box' style='padding-left:10px;border-left:2px solid #2d3b4e;margin-top:6px'>"
            + "<div class='presets'>"
            + "<button onclick=\"ap('https://api.siliconflow.cn/v1/audio/transcriptions','FunAudioLLM/SenseVoiceSmall')\">硅基流动 SenseVoice</button>"
            + "<button onclick=\"ap('https://api.groq.com/openai/v1/audio/transcriptions','whisper-large-v3-turbo')\">Groq Whisper-v3</button>"
            + "<button onclick=\"ap('https://api.openai.com/v1/audio/transcriptions','whisper-1')\">OpenAI Whisper</button>"
            + "</div>"
            + "<label>云端 ASR 地址 (OpenAI /audio/transcriptions 兼容)</label><input id='asr_url' placeholder='https://api.siliconflow.cn/v1/audio/transcriptions'>"
            + "<label>云端 ASR Key（留空则复用上方 API Key）</label><input id='asr_key' type='password' placeholder='可选，留空复用主 Key'>"
            + "<label>云端 ASR 模型</label><input id='asr_model' placeholder='FunAudioLLM/SenseVoiceSmall'>"
            + "</div>"
            + "<label>TTS 语音播报模式</label><select id='tts_mode' onchange='syncCloud()'><option value='stock'>本地原厂离线语音 (XCTtsService)</option><option value='cloud_stream'>云端流式自然人声 (断网自动回落)</option></select>"
            + "<div id='cloud_tts_box' style='padding-left:10px;border-left:2px solid #2d3b4e;margin-top:6px'>"
            + "<div class='presets'>"
            + "<button onclick=\"tp('https://api.siliconflow.cn/v1/audio/speech','FunAudioLLM/CosyVoice2-0.5B','FunAudioLLM/CosyVoice2-0.5B:anna')\">硅基流动 CosyVoice2</button>"
            + "<button onclick=\"tp('https://api.openai.com/v1/audio/speech','tts-1','nova')\">OpenAI TTS</button>"
            + "</div>"
            + "<label>云端 TTS 地址 (OpenAI /v1/audio/speech 兼容)</label><input id='tts_url' placeholder='https://api.siliconflow.cn/v1/audio/speech'>"
            + "<label>云端 TTS Key（留空则复用上方 API Key）</label><input id='tts_key' type='password' placeholder='可选，留空复用主 Key'>"
            + "<label>云端 TTS 模型</label><input id='tts_model' placeholder='FunAudioLLM/CosyVoice2-0.5B'>"
            + "<label>云端 TTS 音色 (Voice)</label><input id='tts_voice' placeholder='FunAudioLLM/CosyVoice2-0.5B:anna'>"
            + "</div>"
            + "<label>连续对话窗口（秒，0 为关闭）</label><input id='csec' type='number'>"
            + "<div class='actions'><button class='btn secondary' onclick='testConn()'>测试连接</button>"
            + "<button class='btn primary' onclick='save()'>保存并热生效</button></div>"
            + "<div id='msg'></div></div><script>"
            + "const $=id=>document.getElementById(id);"
            + "function syncCloud(){$('cloud_asr_box').style.display=$('asr_mode').value==='cloud'?'block':'none';"
            + "$('cloud_tts_box').style.display=$('tts_mode').value==='cloud_stream'?'block':'none';}"
            + "function sf(){$('url').value='https://api.siliconflow.cn/v1/chat/completions';$('model').value='Qwen/Qwen2.5-7B-Instruct';"
            + "$('asr_mode').value='stock';$('asr_url').value='https://api.siliconflow.cn/v1/audio/transcriptions';"
            + "$('asr_model').value='FunAudioLLM/SenseVoiceSmall';$('asr_key').value='';"
            + "$('tts_url').value='https://api.siliconflow.cn/v1/audio/speech';"
            + "$('tts_model').value='FunAudioLLM/CosyVoice2-0.5B';$('tts_voice').value='FunAudioLLM/CosyVoice2-0.5B:anna';$('tts_key').value='';"
            + "syncCloud();$('msg').innerText='已套用硅基流动模板（Qwen2.5 7B），只需填入 API Key 点保存即可';}"
            + "function p(u,m){$('url').value=u;$('model').value=m;}"
            + "function ap(u,m){$('asr_mode').value='cloud';$('asr_url').value=u;$('asr_model').value=m;syncCloud();}"
            + "function tp(u,m,v){$('tts_mode').value='cloud_stream';$('tts_url').value=u;$('tts_model').value=m;$('tts_voice').value=v;syncCloud();}"
            + "fetch('/api/config').then(r=>r.json()).then(c=>{"
            + "$('url').value=c.api_base_url||'';$('key').value=c.api_key||'';$('model').value=c.model||'';"
            + "$('wuw').value=c.custom_wuw||'';$('asr_mode').value=c.asr_mode||'stock';"
            + "$('asr_url').value=c.asr_url||'';$('asr_key').value=c.asr_api_key||'';$('asr_model').value=c.asr_model||'FunAudioLLM/SenseVoiceSmall';"
            + "$('tts_mode').value=c.tts_mode||'stock';"
            + "$('tts_url').value=c.tts_url||'';$('tts_key').value=c.tts_api_key||'';$('tts_model').value=c.tts_model||'tts-1';$('tts_voice').value=c.tts_voice||'alloy';"
            + "$('csec').value=c.continuous_dialog_sec??8;syncCloud();});"
            + "function body(){return{api_base_url:$('url').value.trim(),api_key:$('key').value.trim(),"
            + "model:$('model').value.trim(),custom_wuw:$('wuw').value.trim(),"
            + "asr_mode:$('asr_mode').value,asr_url:$('asr_url').value.trim(),asr_api_key:$('asr_key').value.trim(),asr_model:$('asr_model').value.trim(),"
            + "tts_mode:$('tts_mode').value,tts_url:$('tts_url').value.trim(),tts_api_key:$('tts_key').value.trim(),tts_model:$('tts_model').value.trim(),tts_voice:$('tts_voice').value.trim(),"
            + "continuous_dialog_sec:parseInt($('csec').value||'8',10)};}"
            + "function save(){$('msg').innerText='保存中...';fetch('/api/save',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body())})"
            + ".then(r=>r.json()).then(d=>{$('msg').innerText=d.message||'完成';}).catch(e=>{$('msg').innerText='失败:'+e;});}"
            + "function testConn(){$('msg').innerText='正在测试连接...';fetch('/api/test',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body())})"
            + ".then(r=>r.json()).then(d=>{$('msg').innerText=d.message||'完成';}).catch(e=>{$('msg').innerText='失败:'+e;});}"
            + "</script></body></html>";
    }
}
