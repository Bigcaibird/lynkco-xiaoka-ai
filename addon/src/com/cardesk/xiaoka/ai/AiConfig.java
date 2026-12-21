package com.cardesk.xiaoka.ai;

import android.text.TextUtils;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * External hot-reloadable config stored at /sdcard/xiaoka_ai/config.json.
 * Zero extra dependencies; uses Android built-in org.json.
 */
public final class AiConfig {
    private static final String TAG = "XiaokaAI.Config";
    public static final String CONFIG_DIR = "/sdcard/xiaoka_ai";
    public static final String CONFIG_PATH = CONFIG_DIR + "/config.json";

    public boolean enabled = true;
    public String apiBaseUrl = "https://api.deepseek.com/v1/chat/completions";
    public String apiKey = "";
    public String model = "deepseek-chat";
    public String systemPrompt = "你是领克820A车载智能语音助手。用户输入来自车载语音识别，可能含同音错别字或断句误差，请结合车机场景自动纠错理解。回答必须口语化、自然、简洁，不输出Markdown符号。\n"
            + "【车控执行准则】\n"
            + "1. 涉及车控（空调/车窗/座椅加热通风/除霜/循环等）、音乐播放或导航时，必须且只能通过调用工具执行（车控/音乐调用 exec_car_commands，导航调用 amap_navigate）。严禁在未调用工具时口头声称已完成。\n"
            + "2. 遇到包含多条连续指令时，必须在 exec_car_commands 的 commands 列表中逐项拆解为干净简短的标准指令（如 [\"打开空调\", \"打开车窗\", \"播放我喜欢的音乐\"]），严禁遗漏任何一条指令。";

    // Wakeup & routing
    public String customWakeupWord = "";
    public boolean customWakeupDirectLlm = true;
    public boolean eagerSmartPath = true;

    // Cloud ASR takeover: "stock" (Nuance/OneCloud default) or "cloud" (OpenAI-compatible /v1/audio/transcriptions)
    public String asrMode = "stock";
    public String asrUrl = "";
    public String asrApiKey = "";
    public String asrModel = "FunAudioLLM/SenseVoiceSmall";
    public String asrLanguage = "zh";

    // Continuous dialogue & safety
    public int continuousDialogSec = 8;
    public int drivingBriefSpeedKmh = 5;
    public int connectTimeoutMs = 3000;
    public int readTimeoutMs = 15000;

    // TTS: "stock" (XCTtsService offline) or "cloud_stream" (OpenAI-compatible /audio/speech)
    public String ttsMode = "stock";
    public String ttsUrl = "";
    public String ttsApiKey = "";
    public String ttsModel = "tts-1";
    public String ttsVoice = "alloy";

    // Local scene macros: name -> list of NLU commands
    public final Map<String, String[]> sceneMacros = new HashMap<>();

    private static volatile AiConfig sInstance = new AiConfig();

    public static AiConfig get() {
        return sInstance;
    }

    public static synchronized AiConfig reload() {
        AiConfig cfg = new AiConfig();
        cfg.initDefaultMacros();
        File file = new File(CONFIG_PATH);
        if (!file.exists()) {
            writeDefaultTemplate(file, cfg);
            sInstance = cfg;
            return cfg;
        }
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            JSONObject obj = new JSONObject(sb.toString());
            cfg.enabled = obj.optBoolean("enabled", true);
            cfg.apiBaseUrl = obj.optString("api_base_url", cfg.apiBaseUrl);
            cfg.apiKey = obj.optString("api_key", "");
            cfg.model = obj.optString("model", cfg.model);
            cfg.systemPrompt = obj.optString("system_prompt", cfg.systemPrompt);
            cfg.customWakeupWord = obj.optString("custom_wuw", obj.optString("custom_wakeup_word", ""));
            cfg.customWakeupDirectLlm = obj.has("custom_wuw_direct_llm")
                    ? obj.optBoolean("custom_wuw_direct_llm", true)
                    : obj.optBoolean("custom_wakeup_direct_llm", true);
            cfg.eagerSmartPath = obj.optBoolean("eager_smart_path", true);
            cfg.asrMode = obj.optString("asr_mode", "stock");
            cfg.asrUrl = obj.optString("asr_url", "");
            cfg.asrApiKey = obj.optString("asr_api_key", "");
            cfg.asrModel = obj.optString("asr_model", cfg.asrModel);
            cfg.asrLanguage = obj.optString("asr_language", "zh");
            cfg.continuousDialogSec = obj.optInt("continuous_dialog_sec", 8);
            cfg.drivingBriefSpeedKmh = obj.optInt("driving_brief_speed_kmh", 5);
            cfg.connectTimeoutMs = obj.optInt("connect_timeout_ms", 3000);
            cfg.readTimeoutMs = obj.optInt("read_timeout_ms", 15000);
            cfg.ttsMode = obj.optString("tts_mode", "stock");
            cfg.ttsUrl = obj.optString("tts_url", "");
            cfg.ttsApiKey = obj.optString("tts_api_key", "");
            cfg.ttsModel = obj.optString("tts_model", "tts-1");
            cfg.ttsVoice = obj.optString("tts_voice", "alloy");

            JSONObject macros = obj.optJSONObject("scene_macros");
            if (macros != null) {
                Iterator<String> keys = macros.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONArray arr = macros.optJSONArray(key);
                    if (arr != null && arr.length() > 0) {
                        String[] cmds = new String[arr.length()];
                        for (int i = 0; i < arr.length(); i++) {
                            cmds[i] = arr.optString(i, "");
                        }
                        cfg.sceneMacros.put(key, cmds);
                    }
                }
            }
            Log.i(TAG, "Loaded config: enabled=" + cfg.enabled
                    + " model=" + cfg.model
                    + " hasKey=" + !TextUtils.isEmpty(cfg.apiKey)
                    + " customWuw=" + cfg.customWakeupWord
                    + " ttsMode=" + cfg.ttsMode);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to parse " + CONFIG_PATH + ", using defaults", t);
        }
        sInstance = cfg;
        return cfg;
    }

    public boolean isLlmReady() {
        return enabled && !TextUtils.isEmpty(apiBaseUrl) && !TextUtils.isEmpty(apiKey);
    }

    public boolean isCloudTtsReady() {
        return "cloud_stream".equalsIgnoreCase(ttsMode) && !TextUtils.isEmpty(ttsUrl);
    }

    public boolean isCloudAsrReady() {
        return enabled && "cloud".equalsIgnoreCase(asrMode) && !TextUtils.isEmpty(asrUrl);
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("enabled", enabled);
            obj.put("api_base_url", apiBaseUrl != null ? apiBaseUrl : "");
            obj.put("api_key", apiKey != null ? apiKey : "");
            obj.put("model", model != null ? model : "");
            obj.put("system_prompt", systemPrompt != null ? systemPrompt : "");
            obj.put("custom_wuw", customWakeupWord != null ? customWakeupWord : "");
            obj.put("custom_wuw_direct_llm", customWakeupDirectLlm);
            obj.put("eager_smart_path", eagerSmartPath);
            obj.put("asr_mode", asrMode != null ? asrMode : "stock");
            obj.put("asr_url", asrUrl != null ? asrUrl : "");
            obj.put("asr_api_key", asrApiKey != null ? asrApiKey : "");
            obj.put("asr_model", asrModel != null ? asrModel : "");
            obj.put("asr_language", asrLanguage != null ? asrLanguage : "zh");
            obj.put("continuous_dialog_sec", continuousDialogSec);
            obj.put("driving_brief_speed_kmh", drivingBriefSpeedKmh);
            obj.put("tts_mode", ttsMode != null ? ttsMode : "stock");
            obj.put("tts_url", ttsUrl != null ? ttsUrl : "");
            obj.put("tts_api_key", ttsApiKey != null ? ttsApiKey : "");
            obj.put("tts_model", ttsModel != null ? ttsModel : "tts-1");
            obj.put("tts_voice", ttsVoice != null ? ttsVoice : "alloy");
            JSONObject macros = new JSONObject();
            for (Map.Entry<String, String[]> e : sceneMacros.entrySet()) {
                JSONArray arr = new JSONArray();
                for (String c : e.getValue()) {
                    arr.put(c);
                }
                macros.put(e.getKey(), arr);
            }
            obj.put("scene_macros", macros);
        } catch (Throwable ignored) {
        }
        return obj;
    }

    public static synchronized boolean saveFromJson(JSONObject obj) {
        if (obj == null) return false;
        try {
            AiConfig cur = get();
            String oldWuw = cur.customWakeupWord == null ? "" : cur.customWakeupWord;
            JSONObject merged = cur.toJson();
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                merged.put(k, obj.get(k));
            }
            File file = new File(CONFIG_PATH);
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(merged.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            AiConfig updated = reload();
            if (!TextUtils.isEmpty(updated.customWakeupWord)
                    && !updated.customWakeupWord.equals(oldWuw)) {
                StockBridge.applyCustomWakeupWord(updated.customWakeupWord);
            }
            Log.i(TAG, "Saved config to " + CONFIG_PATH);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to save config", t);
            return false;
        }
    }

    private void initDefaultMacros() {
        sceneMacros.put("午休模式", new String[]{"关闭所有车窗", "关闭遮阳帘", "空调调到24度", "暂停播放"});
        sceneMacros.put("透气模式", new String[]{"打开主驾车窗", "打开天窗", "切换外循环"});
        sceneMacros.put("清爽模式", new String[]{"打开空调", "空调调到22度", "打开主驾座椅通风"});
        sceneMacros.put("温暖模式", new String[]{"打开空调", "空调调到26度", "打开主驾座椅加热"});
    }

    private static void writeDefaultTemplate(File file, AiConfig cfg) {
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            JSONObject obj = new JSONObject();
            obj.put("enabled", cfg.enabled);
            obj.put("api_base_url", cfg.apiBaseUrl);
            obj.put("api_key", "");
            obj.put("model", cfg.model);
            obj.put("system_prompt", cfg.systemPrompt);
            obj.put("custom_wuw", "");
            obj.put("custom_wuw_direct_llm", true);
            obj.put("eager_smart_path", true);
            obj.put("continuous_dialog_sec", cfg.continuousDialogSec);
            obj.put("driving_brief_speed_kmh", cfg.drivingBriefSpeedKmh);
            obj.put("tts_mode", "stock");
            obj.put("tts_url", "");
            obj.put("tts_api_key", "");
            obj.put("tts_model", "tts-1");
            obj.put("tts_voice", "alloy");
            JSONObject macros = new JSONObject();
            for (Map.Entry<String, String[]> e : cfg.sceneMacros.entrySet()) {
                JSONArray arr = new JSONArray();
                for (String c : e.getValue()) {
                    arr.put(c);
                }
                macros.put(e.getKey(), arr);
            }
            obj.put("scene_macros", macros);
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            Log.i(TAG, "Created default config template at " + CONFIG_PATH);
        } catch (Throwable t) {
            Log.w(TAG, "Could not write default config template: " + t.getMessage());
        }
    }
}
