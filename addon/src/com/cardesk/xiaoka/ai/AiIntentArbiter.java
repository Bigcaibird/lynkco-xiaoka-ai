package com.cardesk.xiaoka.ai;

import android.text.TextUtils;
import java.util.regex.Pattern;

/**
 * Pure-voice 3-tier intent arbiter (< 2ms local evaluation, zero network cost).
 *
 * Tier 1: Explicit voice commands for continuous chat mode ("进入智能模式" / "退出聊天") & local scene macros.
 * Tier 2: Fast Path (simple single stock car/navi/media commands) vs Smart Path (multi-intent / fuzzy / QA).
 * Tier 3: Stock NLU fallback interception (handled by AiBrainHub when stockDomainHandled == false).
 */
public final class AiIntentArbiter {

    public enum Decision {
        OPEN_AI_CONFIG,
        ENTER_CONTINUOUS_CHAT,
        EXIT_CONTINUOUS_CHAT,
        LOCAL_SCENE_MACRO,
        EAGER_LLM,
        ALLOW_STOCK_WITH_FALLBACK
    }

    private static final Pattern OPEN_CONFIG_PATTERN = Pattern.compile(
            ".*(打开AI设置|打开ai设置|打开智能设置|配置大模型|大模型设置|小咔AI设置|小咔ai设置|语音AI设置).*");

    private static final Pattern ENTER_CHAT_PATTERN = Pattern.compile(
            ".*(进入智能模式|开启智能模式|进入聊天模式|我们来聊会儿天|陪我聊聊天|陪我聊聊|打开大模型|切换大模型).*");

    private static final Pattern EXIT_CHAT_PATTERN = Pattern.compile(
            "^(退下|退出|退出聊天|退出智能模式|好了|没事了|不用了|关闭语音|闭嘴|再见|拜拜)[啊吧呢啦哦。！!]*$");

    private static final Pattern SIMPLE_STOCK_FAST_PATH = Pattern.compile(
            "^(打开|关闭|调高|调低|增大|减小|暂停|继续|停止|播放|上一首|下一首|切歌|重播|收藏|取消收藏|"
            + "导航到|去|回家|去公司|退出导航|静音|取消静音|打电话给|拨打).{0,10}$");

    private static final Pattern MULTI_INTENT_CONNECTORS = Pattern.compile(
            ".*(顺便|并且|而且|同时|然后|再帮我|还要|另外|以及|顺路).*");

    private static final Pattern MULTI_ACTION_VERBS = Pattern.compile(
            "(打开|关闭|调高|调低|增大|减小|升起|降下|播放|暂停|停止|导航|回家|去公司)");

    private static final Pattern SMART_QA_OR_FUZZY = Pattern.compile(
            ".*(为什么|怎么|什么是|什么意思|帮我查|查一下|推荐|讲个|讲一个|翻译|算一下|算算|计算|等于几|是多少|是谁|哪位|介绍一下|科普|限号|限行|"
            + "好不好|怎么样|区别|对比|攻略|计划|规划|路线推荐|故事|笑话|冷笑话|诗|百科|新闻|"
            + "有点冷|有点热|好冷|好热|太闷|透透气|好困|有点吵|脚冷|吹脸|不舒服|心情).*");

    public static Decision evaluate(String text, boolean forceLlm, boolean continuousChat) {
        if (TextUtils.isEmpty(text)) {
            return Decision.ALLOW_STOCK_WITH_FALLBACK;
        }
        String t = text.trim();

        if (OPEN_CONFIG_PATTERN.matcher(t).matches()) {
            return Decision.OPEN_AI_CONFIG;
        }
        if (EXIT_CHAT_PATTERN.matcher(t).matches()) {
            return Decision.EXIT_CONTINUOUS_CHAT;
        }
        if (ENTER_CHAT_PATTERN.matcher(t).matches()) {
            return Decision.ENTER_CONTINUOUS_CHAT;
        }

        // Check local scene macros first (zero latency, works offline!)
        if (findMatchingMacro(t) != null) {
            return Decision.LOCAL_SCENE_MACRO;
        }

        if (forceLlm || continuousChat) {
            return Decision.EAGER_LLM;
        }

        if (!AiConfig.get().eagerSmartPath) {
            return Decision.ALLOW_STOCK_WITH_FALLBACK;
        }

        // Multi-intent (connectors, punctuation, or multiple action verbs) or fuzzy comfort / QA -> eager LLM
        boolean multiPunctuation = t.length() >= 6
                && (t.contains("，") || t.contains(",") || t.contains("、"));
        if (multiPunctuation || MULTI_INTENT_CONNECTORS.matcher(t).matches() || SMART_QA_OR_FUZZY.matcher(t).matches()) {
            return Decision.EAGER_LLM;
        }

        // Multiple action verbs in one sentence (e.g. "打开车窗打开空调")
        java.util.regex.Matcher vm = MULTI_ACTION_VERBS.matcher(t);
        int verbCount = 0;
        while (vm.find()) {
            verbCount++;
            if (verbCount >= 2) break;
        }
        if (verbCount >= 2) {
            return Decision.EAGER_LLM;
        }

        // Short clear stock commands -> Fast Path (stock NLU, with fallback if stock rejects)
        if (SIMPLE_STOCK_FAST_PATH.matcher(t).matches()) {
            return Decision.ALLOW_STOCK_WITH_FALLBACK;
        }

        // Long utterances (>= 16 chars) are almost always complex/conversational
        if (t.length() >= 16) {
            return Decision.EAGER_LLM;
        }

        return Decision.ALLOW_STOCK_WITH_FALLBACK;
    }

    public static String findMatchingMacro(String text) {
        if (TextUtils.isEmpty(text)) return null;
        for (String name : AiConfig.get().sceneMacros.keySet()) {
            if (!TextUtils.isEmpty(name) && text.contains(name)) {
                return name;
            }
        }
        return null;
    }

    /** Detect stock "I don't understand" / weak fallback phrases. */
    public static boolean isStockRefusalPhrase(String text) {
        if (TextUtils.isEmpty(text)) return false;
        return text.contains("还在学习")
                || text.contains("没听懂")
                || text.contains("不明白")
                || text.contains("不太明白")
                || text.contains("没听清")
                || text.contains("无法理解")
                || text.contains("暂不支持")
                || text.contains("换个说法")
                || text.contains("这个问题有点难");
    }
}
