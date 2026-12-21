package com.cardesk.xiaoka.ai;

import android.text.TextUtils;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Zero-dependency OpenAI-compatible streaming SSE + Function Calling client.
 * Uses Android built-in HttpURLConnection & org.json to keep RAM overhead near 0 MB.
 */
public final class LlmClient {
    private static final String TAG = "XiaokaAI.LLM";
    private static final int MAX_HISTORY_MESSAGES = 12; // 6 turns

    public interface Callback {
        void onPartialText(String fullSoFar);
        void onComplete(String finalReply, List<ToolCall> toolCalls);
        void onError(String reason);
    }

    public static final class ToolCall {
        public String id;
        public String name;
        public String argumentsJson;
    }

    private static final Deque<JSONObject> sHistory = new ArrayDeque<>();

    public static synchronized void clearHistory() {
        sHistory.clear();
    }

    public static synchronized void appendHistory(String role, String content) {
        if (TextUtils.isEmpty(content)) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("role", role);
            msg.put("content", content);
            sHistory.addLast(msg);
            while (sHistory.size() > MAX_HISTORY_MESSAGES) {
                sHistory.removeFirst();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void chatStream(String userText, int micPosition, Callback cb) {
        AiConfig cfg = AiConfig.get();
        if (!cfg.isLlmReady()) {
            cb.onError("LLM未配置api_key");
            return;
        }
        if (!StockBridge.isNetworkAvailable()) {
            cb.onError("当前无网络");
            return;
        }

        HttpURLConnection conn = null;
        try {
            JSONObject req = buildRequestBody(cfg, userText, micPosition);
            conn = (HttpURLConnection) new URL(cfg.apiBaseUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(cfg.connectTimeoutMs);
            conn.setReadTimeout(cfg.readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);

            byte[] payload = req.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String errBody = readStreamQuietly(conn.getErrorStream());
                Log.w(TAG, "LLM HTTP " + code + ": " + errBody);
                cb.onError("HTTP " + code);
                return;
            }

            StringBuilder replyBuf = new StringBuilder();
            Map<Integer, ToolCall> toolMap = new HashMap<>();
            long lastUiPush = 0L;

            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty() || !line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    try {
                        JSONObject chunk = new JSONObject(data);
                        JSONArray choices = chunk.optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject choice = choices.getJSONObject(0);
                        JSONObject delta = choice.optJSONObject("delta");
                        if (delta == null) {
                            // Some proxies return non-streaming message in one shot
                            delta = choice.optJSONObject("message");
                        }
                        if (delta == null) continue;

                        String content = delta.optString("content", "");
                        if (!TextUtils.isEmpty(content) && !"null".equals(content)) {
                            replyBuf.append(content);
                            long now = System.currentTimeMillis();
                            if (now - lastUiPush >= 120L) {
                                lastUiPush = now;
                                cb.onPartialText(cleanForCar(replyBuf.toString()));
                            }
                        }

                        JSONArray tcArr = delta.optJSONArray("tool_calls");
                        if (tcArr != null) {
                            for (int i = 0; i < tcArr.length(); i++) {
                                JSONObject tcObj = tcArr.getJSONObject(i);
                                int idx = tcObj.optInt("index", i);
                                ToolCall tc = toolMap.get(idx);
                                if (tc == null) {
                                    tc = new ToolCall();
                                    tc.argumentsJson = "";
                                    toolMap.put(idx, tc);
                                }
                                String id = tcObj.optString("id", "");
                                if (!TextUtils.isEmpty(id)) tc.id = id;
                                JSONObject fn = tcObj.optJSONObject("function");
                                if (fn != null) {
                                    String name = fn.optString("name", "");
                                    if (!TextUtils.isEmpty(name)) tc.name = name;
                                    String args = fn.optString("arguments", "");
                                    if (!TextUtils.isEmpty(args)) {
                                        tc.argumentsJson = tc.argumentsJson + args;
                                    }
                                }
                            }
                        }
                    } catch (Throwable parseErr) {
                        Log.d(TAG, "Skip SSE chunk: " + parseErr.getMessage());
                    }
                }
            }

            String finalText = cleanForCar(replyBuf.toString());
            List<ToolCall> calls = new ArrayList<>(toolMap.values());
            appendHistory("user", userText);
            if (!TextUtils.isEmpty(finalText)) {
                appendHistory("assistant", finalText);
            }
            cb.onComplete(finalText, calls);
        } catch (Throwable t) {
            Log.e(TAG, "chatStream failed", t);
            cb.onError(t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static JSONObject buildRequestBody(AiConfig cfg, String userText, int micPosition) throws Exception {
        JSONObject req = new JSONObject();
        req.put("model", cfg.model);
        req.put("stream", true);
        req.put("temperature", 0.6);

        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", cfg.systemPrompt + "\n[实时车况] " + StockBridge.buildCarContextSummary(micPosition));
        messages.put(sys);

        synchronized (LlmClient.class) {
            for (JSONObject h : sHistory) {
                messages.put(h);
            }
        }
        JSONObject usr = new JSONObject();
        usr.put("role", "user");
        usr.put("content", userText);
        messages.put(usr);

        req.put("messages", messages);
        req.put("tools", buildToolsSchema());
        return req;
    }

    private static JSONArray buildToolsSchema() throws Exception {
        JSONArray tools = new JSONArray();

        // Tool 1: exec_car_commands (multi-intent car/media/stock control via NLU pipeline)
        JSONObject t1 = new JSONObject();
        t1.put("type", "function");
        JSONObject f1 = new JSONObject();
        f1.put("name", "exec_car_commands");
        f1.put("description", "执行一条或多条车机控制、空调、车窗、座椅加热通风、除霜、循环或音乐播放控制指令。当用户包含车控/音乐意图（即使是多条连续指令）时必须调用此工具。");
        JSONObject p1 = new JSONObject();
        p1.put("type", "object");
        JSONObject props1 = new JSONObject();
        JSONObject cmdsProp = new JSONObject();
        cmdsProp.put("type", "array");
        JSONObject itemProp = new JSONObject();
        itemProp.put("type", "string");
        cmdsProp.put("items", itemProp);
        cmdsProp.put("description", "拆解后的标准简短中文车控或音乐指令列表，例如：[\"打开车窗\", \"空调调到24度\", \"播放我喜欢的音乐\", \"下一首\"]");
        props1.put("commands", cmdsProp);
        p1.put("properties", props1);
        p1.put("required", new JSONArray().put("commands"));
        f1.put("parameters", p1);
        t1.put("function", f1);
        tools.put(t1);

        // Tool 2: amap_navigate
        JSONObject t2 = new JSONObject();
        t2.put("type", "function");
        JSONObject f2 = new JSONObject();
        f2.put("name", "amap_navigate");
        f2.put("description", "调用高德车机导航搜索或前往目的地。");
        JSONObject p2 = new JSONObject();
        p2.put("type", "object");
        JSONObject props2 = new JSONObject();
        props2.put("poi", new JSONObject().put("type", "string").put("description", "目的地名称或关键词"));
        p2.put("properties", props2);
        p2.put("required", new JSONArray().put("poi"));
        f2.put("parameters", p2);
        t2.put("function", f2);
        tools.put(t2);

        // Tool 3: run_scene_macro
        JSONObject t3 = new JSONObject();
        t3.put("type", "function");
        JSONObject f3 = new JSONObject();
        f3.put("name", "run_scene_macro");
        f3.put("description", "执行预设的车机一键场景模式，如：午休模式、透气模式、清爽模式、温暖模式。");
        JSONObject p3 = new JSONObject();
        p3.put("type", "object");
        JSONObject props3 = new JSONObject();
        props3.put("scene_name", new JSONObject().put("type", "string").put("description", "场景名称"));
        p3.put("properties", props3);
        p3.put("required", new JSONArray().put("scene_name"));
        f3.put("parameters", p3);
        t3.put("function", f3);
        tools.put(t3);

        return tools;
    }

    private static String cleanForCar(String s) {
        if (s == null) return "";
        return s.replace("**", "")
                .replace("##", "")
                .replace("`", "")
                .trim();
    }

    private static String readStreamQuietly(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 512) {
                sb.append(line);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
