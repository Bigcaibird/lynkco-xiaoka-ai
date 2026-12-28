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

    public interface CancelCheck {
        boolean isCancelled();
    }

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
        chatStream(userText, micPosition, null, cb);
    }

    public static void chatStream(String userText, int micPosition, CancelCheck cancelCheck, Callback cb) {
        AiConfig cfg = AiConfig.get();
        if (!cfg.isLlmReady()) {
            cb.onError("LLM未配置api_key");
            return;
        }
        if (!StockBridge.isNetworkAvailable()) {
            cb.onError("当前无网络");
            return;
        }

        JSONObject req;
        try {
            req = buildRequestBody(cfg, userText, micPosition);
        } catch (Throwable t) {
            Log.e(TAG, "buildRequestBody failed", t);
            cb.onError(t.getClass().getSimpleName() + ": " + t.getMessage());
            return;
        }

        final int maxAttempts = 2;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (cancelCheck != null && cancelCheck.isCancelled()) {
                Log.i(TAG, "chatStream aborted before attempt " + attempt + " (turn superseded)");
                return;
            }
            long attemptStartMs = System.currentTimeMillis();
            HttpURLConnection conn = null;
            StringBuilder replyBuf = new StringBuilder();
            StringBuilder rawNonSseBuf = new StringBuilder();
            Map<Integer, ToolCall> toolMap = new HashMap<>();
            try {
                conn = (HttpURLConnection) new URL(cfg.apiBaseUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(Math.max(cfg.connectTimeoutMs, 6000));
                conn.setReadTimeout(Math.max(cfg.readTimeoutMs, 20000));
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
                    Log.w(TAG, "LLM HTTP " + code + " (attempt " + attempt + "): " + errBody);
                    long elapsedMs = System.currentTimeMillis() - attemptStartMs;
                    if (attempt < maxAttempts && elapsedMs < 12000L
                            && (code == 408 || code == 429 || code >= 500)
                            && (cancelCheck == null || !cancelCheck.isCancelled())) {
                        try { Thread.sleep(350L); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    cb.onError("HTTP " + code);
                    return;
                }

                long lastUiPush = 0L;
                boolean sawSseData = false;

                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (cancelCheck != null && cancelCheck.isCancelled()) {
                            Log.i(TAG, "chatStream aborted mid-stream (turn superseded)");
                            return;
                        }
                        if (line.isEmpty()) {
                            continue;
                        }
                        if (!line.startsWith("data:")) {
                            if (!sawSseData) {
                                rawNonSseBuf.append(line);
                            }
                            continue;
                        }
                        sawSseData = true;
                        String data = line.substring(5).trim();
                        if ("[DONE]".equals(data)) {
                            break;
                        }
                        try {
                            JSONObject chunk = new JSONObject(data);
                            long now = System.currentTimeMillis();
                            if (consumeChoiceChunk(chunk, replyBuf, toolMap, cb, now, lastUiPush)) {
                                lastUiPush = now;
                            }
                        } catch (Throwable parseErr) {
                            Log.d(TAG, "Skip SSE chunk: " + parseErr.getMessage());
                        }
                    }
                }

                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    return;
                }

                // Fallback for proxies/gateways that return a single non-streaming JSON body despite stream=true
                if (!sawSseData && rawNonSseBuf.length() > 0) {
                    try {
                        JSONObject bodyObj = new JSONObject(rawNonSseBuf.toString().trim());
                        consumeChoiceChunk(bodyObj, replyBuf, toolMap, cb, System.currentTimeMillis(), 0L);
                    } catch (Throwable parseErr) {
                        Log.w(TAG, "Failed to parse non-SSE JSON body: " + parseErr.getMessage());
                    }
                }

                String finalText = cleanForCar(replyBuf.toString());
                List<ToolCall> calls = new ArrayList<>();
                List<Integer> sortedIdx = new ArrayList<>(toolMap.keySet());
                java.util.Collections.sort(sortedIdx);
                for (Integer idx : sortedIdx) {
                    ToolCall tc = toolMap.get(idx);
                    if (tc != null && !TextUtils.isEmpty(tc.name)) {
                        calls.add(tc);
                    }
                }
                Log.i(TAG, "chatStream done (attempt " + attempt + "): replyLen=" + finalText.length()
                        + " toolCalls=" + calls.size() + " sawSse=" + sawSseData);
                for (ToolCall tc : calls) {
                    Log.i(TAG, "  toolCall name=" + tc.name + " args=" + tc.argumentsJson);
                }
                appendHistory("user", userText);
                if (!TextUtils.isEmpty(finalText)) {
                    appendHistory("assistant", finalText);
                } else if (!calls.isEmpty()) {
                    appendHistory("assistant", "[已调用工具执行车控指令]");
                }
                cb.onComplete(finalText, calls);
                return;
            } catch (Throwable t) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    Log.i(TAG, "chatStream cancelled after error on attempt " + attempt);
                    return;
                }
                boolean hasPartial = replyBuf.length() > 0 || !toolMap.isEmpty();
                long elapsedMs = System.currentTimeMillis() - attemptStartMs;
                Log.w(TAG, "chatStream attempt " + attempt + " failed (elapsed=" + elapsedMs
                        + "ms, hasPartial=" + hasPartial + "): " + t.getClass().getSimpleName() + ": " + t.getMessage());
                // Only retry fast failures (< 12s, e.g. connect/TLS/reset); never stack another 25s read timeout
                if (attempt < maxAttempts && !hasPartial && elapsedMs < 12000L && StockBridge.isNetworkAvailable()) {
                    try { Thread.sleep(350L); } catch (InterruptedException ignored) {}
                    continue;
                }
                cb.onError(t.getClass().getSimpleName() + ": " + t.getMessage());
                return;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }

    private static final String MANDATORY_TOOL_RULE =
            "\n【车控执行准则】\n"
            + "1. 涉及车控（空调/车窗/座椅加热通风/除霜/循环/后视镜/氛围灯等）、音乐播放或导航时，必须且只能通过调用工具执行（车控/音乐调用 exec_car_commands，导航调用 amap_navigate）。严禁在未调用工具时口头声称已完成或已执行。\n"
            + "2. 遇到单条或多条连续指令时，必须在 exec_car_commands 的 commands 列表中逐项拆解为干净简短的标准中文指令（如 [\"打开空调\", \"打开车窗\", \"播放我喜欢的音乐\"]），严禁遗漏任何一条指令。";

    private static boolean consumeChoiceChunk(
            JSONObject chunk,
            StringBuilder replyBuf,
            Map<Integer, ToolCall> toolMap,
            Callback cb,
            long now,
            long lastUiPush) throws Exception {
        JSONArray choices = chunk.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return false;
        JSONObject choice = choices.getJSONObject(0);
        JSONObject delta = choice.optJSONObject("delta");
        if (delta == null) {
            delta = choice.optJSONObject("message");
        }
        if (delta == null) return false;

        boolean pushedUi = false;
        String content = safeOptString(delta, "content");
        if (!TextUtils.isEmpty(content)) {
            replyBuf.append(content);
            if (now - lastUiPush >= 120L) {
                pushedUi = true;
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
                String id = safeOptString(tcObj, "id");
                if (!TextUtils.isEmpty(id)) tc.id = id;
                JSONObject fn = tcObj.optJSONObject("function");
                if (fn != null) {
                    String name = safeOptString(fn, "name");
                    if (!TextUtils.isEmpty(name)) {
                        if (TextUtils.isEmpty(tc.name)) {
                            tc.name = name;
                        } else if (!tc.name.equals(name)) {
                            tc.name = tc.name + name;
                        }
                    }
                    if (fn.has("arguments") && !fn.isNull("arguments")) {
                        Object rawArgs = fn.opt("arguments");
                        if (rawArgs instanceof JSONObject || rawArgs instanceof JSONArray) {
                            tc.argumentsJson = rawArgs.toString();
                        } else if (rawArgs instanceof String) {
                            String argsStr = (String) rawArgs;
                            if (!TextUtils.isEmpty(argsStr) && !"null".equals(argsStr)) {
                                tc.argumentsJson = tc.argumentsJson + argsStr;
                            }
                        }
                    }
                }
            }
        }
        return pushedUi;
    }

    private static String safeOptString(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) {
            return "";
        }
        String val = obj.optString(key, "");
        return "null".equals(val) ? "" : val;
    }

    private static JSONObject buildRequestBody(AiConfig cfg, String userText, int micPosition) throws Exception {
        JSONObject req = new JSONObject();
        req.put("model", cfg.model);
        req.put("stream", true);
        req.put("temperature", 0.6);

        String sysPrompt = cfg.systemPrompt == null ? "" : cfg.systemPrompt;
        if (!sysPrompt.contains("exec_car_commands") || !sysPrompt.contains("严禁在未调用工具时口头声称已完成")) {
            sysPrompt = sysPrompt + MANDATORY_TOOL_RULE;
        }

        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", sysPrompt + "\n[实时车况] " + StockBridge.buildCarContextSummary(micPosition));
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
