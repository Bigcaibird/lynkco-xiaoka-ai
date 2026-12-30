package com.cardesk.xiaoka.ai;

import android.text.TextUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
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
        DIRECT_MEDIA_ACTION,
        DIRECT_AC_TEMP_ACTION,
        DIRECT_LOCAL_CAR_ACTION,
        DIRECT_MULTI_CAR_ACTION,
        EAGER_LLM,
        ALLOW_STOCK_WITH_FALLBACK
    }

    private static final Pattern OPEN_CONFIG_PATTERN = Pattern.compile(
            ".*(打开AI设置|打开ai设置|打开智能设置|配置大模型|大模型设置|小咔AI设置|小咔ai设置|语音AI设置).*");

    private static final Pattern ENTER_CHAT_PATTERN = Pattern.compile(
            ".*(进入智能模式|开启智能模式|进入聊天模式|我们来聊会儿天|陪我聊聊天|陪我聊聊|打开大模型|切换大模型).*");

    private static final Pattern EXIT_CHAT_PATTERN = Pattern.compile(
            "^(?:小[咔咖]|领克|你好小[咔咖]|你好领克)?[,，、 ]*"
            + "(?:你|您|请|先|那就|行了|好了|可以|快|不用了|没事了)?[,，、 ]*(?:你|您|请|先)?(?:帮我)?"
            + "(退下|跪安|退了|退出去|退出|退出聊天|退出对话|退出智能模式|结束|结束聊天|结束对话|下去|不用了|没事了|没有了|关闭语音|关闭小[咔咖]|关掉语音|关掉小[咔咖]|别说了|别说话了|闭嘴|闭麦|再见|拜拜|滚|滚吧|滚蛋|安静|休眠)"
            + "(?:吧|啦|了|去|啊|呗|嘛|哦|呢)*[。！!～~ ]*$");

    public static final Pattern MEDIA_FAVORITE_PLAY = Pattern.compile(
            "^(播放|放|听|打开|来首|来一个|播)?(我的|我)?最?(喜欢|收藏)(的|夹)?(音乐|歌曲|歌|歌单)?[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_RESUME_PLAY = Pattern.compile(
            "^(播放|继续播放|播放音乐|放歌|放音乐|听歌|听音乐|打开音乐|来首歌|音乐播放|音乐起|来点音乐|播放歌曲|放歌曲)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_PAUSE = Pattern.compile(
            "^(暂停|暂停播放|暂停音乐|别放了|停止播放|停止音乐|别唱了|先别放了|关闭音乐|关闭播放)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_NEXT = Pattern.compile(
            "^(下一首|下一首歌|切歌|换首歌|换一首|切一首歌|下一个|换歌|切到下一首)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_PREV = Pattern.compile(
            "^(上一首|上一首歌|切到上一首|上一个|前一首)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_COLLECT = Pattern.compile(
            "^(收藏|收藏这首歌|收藏音乐|喜欢这首歌|加到收藏|加入收藏|把这首歌收藏|爱心)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_UNCOLLECT = Pattern.compile(
            "^(取消收藏|取消喜欢|移出收藏|不喜欢了)[啊吧呢啦哦。！!]*$");

    public static final Pattern MEDIA_SEARCH_PLAY = Pattern.compile(
            "^(播放|想听|来一首|来首|听一首|放一首|放首|搜一首|搜一下|搜索)(.+)$");

    private static final Pattern SIMPLE_STOCK_FAST_PATH = Pattern.compile(
            "^(打开|关闭|调高|调低|增大|减小|暂停|继续|停止|播放|上一首|下一首|切歌|重播|收藏|取消收藏|"
            + "导航到|去|回家|去公司|退出导航|静音|取消静音|打电话给|拨打).{0,10}$");

    private static final Pattern MULTI_INTENT_CONNECTORS = Pattern.compile(
            ".*(顺便|并且|而且|同时|然后|再帮我|还要|另外|以及|顺路).*");

    private static final Pattern MULTI_ACTION_VERBS = Pattern.compile(
            "(打开|关闭|开启|关上|升起|降下|调高|调低|增大|减小|播放|暂停|停止|导航|回家|去公司)");

    private static final Pattern CONNECTORS_SPLIT = Pattern.compile(
            "[,，、;；!！\n\r]+|(?:顺便|并且|而且|同时|然后|再帮我|然后再|顺路|另外|还要|以及|还有|再把)");

    private static final Pattern VERBS_SPLIT = Pattern.compile(
            "(?:打开|开启|开一下|关闭|关上|关掉|关了|升起|降下|调高|调低|调到|调至|设为|设到|开到|调大|调小|"
            + "增大|减小|加大|升高|降低|切换|切到|播放|暂停|停止|下一首|上一首|切歌|静音|取消静音|搜索|搜一下|导航到|"
            + "(?<![开关闭])(?:开|关)(?=(?:空调|车窗|天窗|遮阳帘|座椅|主驾|副驾|外循环|内循环|除霜|除雾|雨刮|氛围灯|后视镜)))");

    private static final String[] DOMAIN_KEYWORDS = {
            "空调", "车窗", "天窗", "遮阳帘", "座椅", "加热", "通风", "音乐", "歌",
            "外循环", "内循环", "除霜", "除雾", "雨刮", "导航", "温度", "风量", "风速",
            "后视镜", "氛围灯", "音量", "静音", "后备箱", "尾门", "方向盘", "屏幕", "亮度", "大灯", "阅读灯", "香氛"
    };

    private static final Pattern WHOLE_SENTENCE_QUESTION_PATTERN = Pattern.compile(
            ".*(?:为什么|怎么回事|啥意思|什么意思|什么是|会不会|要不要|需不需要|能不能|可以吗|有没有|是不是|"
            + "多久|多少钱|几[个度点时天年次档]|哪[里儿个位些]|介绍一下|科普|原理|区别|对比|好不好|怎么样|"
            + "建议|攻略|规划|推荐|查一下|讲个|讲一个|笑话|故事|天气|怎么操作|怎么用|怎么开|怎么关|"
            + "[吗么？\\?]$).*");

    private static final Pattern QUESTION_EXCLUSION_PATTERN = Pattern.compile(
            ".*(?:为什么|怎么回事|啥意思|什么意思|什么是|会不会|要不要|需不需要|能不能|可以吗|有没有|是不是|"
            + "多久|多少钱|介绍一下|科普|原理|区别|对比|好不好|怎么样|建议|攻略|规划|推荐|查一下|"
            + "讲个|讲一个|笑话|故事|天气|怎么操作|怎么用|怎么开|怎么关|[吗么？\\?]).*");

    private static final Pattern NEGATION_EXCLUSION_PATTERN = Pattern.compile(
            ".*(?:千万别|千万不要|没让你|先别|别再|不要|不用|不必|不想|别).{0,6}(?:打开|开启|关闭|关上|关掉|升起|降下|调|设|开|关|播放|放|导航).*");

    private static final Pattern SHARED_LEAD_VERB_PATTERN = Pattern.compile(
            "^(打开|开启|关闭|关上|关掉|升起|降下|开|关)(.+)$");

    private static final Pattern STOCK_REALTIME_QUERY_PATTERN = Pattern.compile(
            "^(?:今天|明天|后天|现在|外面|室外|车外|本地)?(?:会)?(?:下雨|下雪|天气|气温|几度|几点|几号|星期几|周几).*|"
            + ".*(?:到.{1,10}还[要有]多久|还[要有]多久到).*");

    private static final Pattern ACTIONABLE_VERB_PATTERN = Pattern.compile(
            "(?:(?:^|[把再帮请顺])(?:开|关)|打开|开启|关闭|关上|关掉|升起|降下|开到|关到|调高|调低|升高|降低|调暖|调凉|"
            + "调到|调至|设为|设到|增大|减小|加大|调大|调小|大一点|小一点|高一点|低一点|切换|静音|取消静音|"
            + "播放|暂停|停止|下一首|上一首|切歌|收藏|取消收藏|导航|回家|去公司)");

    private static final Pattern NAVI_ACTION_PATTERN = Pattern.compile(
            "^(?:导航到|导航去|带我去|帮我导航|我要去|回家|去公司|退出导航|结束导航|关闭导航).*");

    private static final Pattern COMFORT_ACTION_PATTERN = Pattern.compile(
            "^(?:我|车里|车内|里面)?(?:觉得|感觉)?(?:有点冷|好冷|太冷|有点热|好热|太热|太闷|好闷|透透气|脚冷|吹脸)[啊吧呢啦哦。！!]*$");

    private static final Pattern AC_TEMP_NON_TEMP_EXCLUSION = Pattern.compile(
            ".*(?:音量|声音|亮度|风量|风速|车窗|天窗|座椅|导航|音乐|歌曲|视频|电台|收音机|速度|车速|限速|里程|续航|电量|油量|气温|天气|湿度|角度).*");

    private static final Pattern AC_TEMP_ABS_PATTERN = Pattern.compile(
            "^(?:打开|开启|开)?"
            + "(?:(?:主驾|副驾|驾驶位|左边|左侧|右边|右侧|全车|双区|前排|我这边|这边)?(?:的)?)?"
            + "(?:(?:空调|温度|空调温度)(?:的)?(?:温度)?)?"
            + "(?:打开|开启)?"
            + "(?:调到|调至|设为|设到|设成|开到|定到|调成|调为|调|设)?\\s*"
            + "([123][0-9](?:\\.[05])?|(?:十[五六七八九]|[一二三][十]?[一二三四五六七八九]?)(?:点[五5])?)\\s*度(?:吧|啊|哦|呢|啦)?$");

    private static final Pattern AC_TEMP_REL_PATTERN = Pattern.compile(
            "^(?:(?:主驾|副驾|驾驶位|左边|左侧|右边|右侧|全车|双区|前排|我这边|这边)?(?:的)?)?"
            + "(?:空调|温度|空调温度)?(?:的)?(?:温度)?"
            + "(?:再|往)?(?:调高|升高|加高|提高|升|高|调暖|暖和|调热|调低|降低|降|低|调冷|调凉|凉快)"
            + "(?:一点|一些|一格|一下|点|[零一两二三四五半0-9]+(?:\\.[05]|点[五5])?度)?(?:吧|啊|哦|呢|啦)?$");

    private static final Pattern AC_TEMP_REL_PREFIX_PATTERN = Pattern.compile(
            "^(?:(?:主驾|副驾|驾驶位|左边|左侧|右边|右侧|全车|双区|前排|我这边|这边)?(?:的)?)?"
            + "(?:再)?(?:调高|升高|加高|提高|调暖|调热|调低|降低|调冷|调凉)"
            + "(?:一点|一些|一格|一下|[零一两二三四五半0-9]+(?:\\.[05]|点[五5])?度)?(?:的)?(?:空调)?温度(?:吧|啊|哦|呢|啦)?$");

    private static final Pattern AC_TEMP_EXTREME_PATTERN = Pattern.compile(
            "^(?:打开|开启|开)?"
            + "(?:(?:主驾|副驾|驾驶位|左边|左侧|右边|右侧|全车|双区|前排)?(?:的)?)?"
            + "(?:空调|温度|空调温度)(?:的)?(?:温度)?"
            + "(?:打开|开启)?"
            + "(?:调到|调至|设为|设到|开到|调成)?(?:最低|最冷|最高|最热)(?:温度|度)?$");

    /**
     * Detect whether a single cleaned utterance is a concrete AC temperature adjustment command
     * (e.g. "空调调到24度", "打开空调24度", "把主驾温度调高两度", "温度低一点", "副驾22.5度", "空调调到最低").
     */
    public static boolean isAcTempCommand(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String whole = text.trim();
        if (WHOLE_SENTENCE_QUESTION_PATTERN.matcher(whole).matches()) return false;
        if (NEGATION_EXCLUSION_PATTERN.matcher(whole).matches()) return false;
        if (MULTI_INTENT_CONNECTORS.matcher(whole).matches()) return false;
        if (whole.contains("，") || whole.contains(",") || whole.contains("、")) return false;
        String clean = cleanCommand(whole);
        if (TextUtils.isEmpty(clean) || clean.length() < 3 || clean.length() > 22) return false;
        if (QUESTION_EXCLUSION_PATTERN.matcher(clean).matches()) return false;
        if (NEGATION_EXCLUSION_PATTERN.matcher(clean).matches()) return false;
        if (AC_TEMP_NON_TEMP_EXCLUSION.matcher(clean).matches()) return false;

        if (AC_TEMP_EXTREME_PATTERN.matcher(clean).matches()) {
            return true;
        }
        if (AC_TEMP_ABS_PATTERN.matcher(clean).matches()) {
            // Require AC/temp/zone context or explicit "调到/设为/开到" verb so bare "25度" doesn't misfire
            return clean.contains("空调") || clean.contains("温度")
                    || clean.contains("主驾") || clean.contains("副驾")
                    || clean.contains("调") || clean.contains("设") || clean.contains("开到");
        }
        if (AC_TEMP_REL_PREFIX_PATTERN.matcher(clean).matches()) {
            return true;
        }
        if (AC_TEMP_REL_PATTERN.matcher(clean).matches()) {
            return clean.contains("空调") || clean.contains("温度") || clean.contains("度")
                    || clean.contains("调暖") || clean.contains("调冷") || clean.contains("调凉") || clean.contains("调热");
        }
        return false;
    }

    /**
     * Determine whether a single cleaned utterance is a concrete actionable car/media/navigation command
     * (and NOT a general QA/chit-chat query). Used for client-side fallback when LLM omits tool calls.
     */
    public static boolean isLikelyActionableCarCommand(String text) {
        String clean = cleanCommand(text);
        if (TextUtils.isEmpty(clean) || clean.length() < 2) {
            return false;
        }
        if (QUESTION_EXCLUSION_PATTERN.matcher(clean).matches()
                || NEGATION_EXCLUSION_PATTERN.matcher(clean).matches()) {
            return false;
        }
        if (isMediaCommand(clean) || isAcTempCommand(clean)) {
            return true;
        }
        if (NAVI_ACTION_PATTERN.matcher(clean).matches() && clean.length() <= 24) {
            return true;
        }
        if (COMFORT_ACTION_PATTERN.matcher(clean).matches()) {
            return true;
        }
        if (ACTIONABLE_VERB_PATTERN.matcher(clean).find()) {
            for (String kw : DOMAIN_KEYWORDS) {
                if (clean.contains(kw)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extract a pure, unambiguous multi-command list (size >= 2) where EVERY split clause is a concrete
     * actionable car/media/navigation command and the utterance contains no QA/fuzzy intent.
     * Allows 0ms local execution without LLM round-trip, weak-network timeouts, or Qwen tag leaks.
     */
    public static List<String> extractPureMultiCommands(String text) {
        List<String> empty = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return empty;
        String whole = text.trim();
        if (WHOLE_SENTENCE_QUESTION_PATTERN.matcher(whole).matches()) return empty;
        if (NEGATION_EXCLUSION_PATTERN.matcher(whole).matches()) return empty;
        if (SMART_QA_OR_FUZZY.matcher(whole).matches()) return empty;

        List<String> all = extractSequentialCommands(whole);
        if (all.size() < 2) return empty;

        java.util.LinkedHashSet<String> dedup = new java.util.LinkedHashSet<>();
        for (String sub : all) {
            if (!isLikelyActionableCarCommand(sub)) {
                // Any non-actionable clause (e.g. conversational / fuzzy part) -> let LLM handle the whole utterance
                return empty;
            }
            dedup.add(sub);
        }
        if (dedup.size() < 2) return empty;
        return new ArrayList<>(dedup);
    }

    /** Filter extracted sequential commands down to only concrete actionable car/media/navigation commands. */
    public static List<String> extractActionableCommands(String text) {
        List<String> actionable = new ArrayList<>();
        if (TextUtils.isEmpty(text)) {
            return actionable;
        }
        String whole = text.trim();
        if (WHOLE_SENTENCE_QUESTION_PATTERN.matcher(whole).matches()
                || NEGATION_EXCLUSION_PATTERN.matcher(whole).matches()) {
            return actionable;
        }
        List<String> all = extractSequentialCommands(whole);
        java.util.LinkedHashSet<String> dedup = new java.util.LinkedHashSet<>();
        for (String cmd : all) {
            if (isLikelyActionableCarCommand(cmd)) {
                dedup.add(cmd);
            }
        }
        actionable.addAll(dedup);
        return actionable;
    }

    /** Strip conversational fluff from leading/trailing edge of command. */
    public static String cleanCommand(String s) {
        if (TextUtils.isEmpty(s)) return "";
        String t = s.trim();
        t = t.replaceAll("^(帮我把|帮我|顺便把|顺便|然后再把|然后再|再把|另外把|另外|把|请把|请|还要|同时把|同时|并且把|并且)", "");
        t = t.replaceAll("[啊吧呢啦哦。！!~]+$", "");
        // Normalize common ASR stutter/verb reduplication: "打开开" -> "打开", "关关" -> "关闭", "开开" -> "打开"
        t = t.replaceAll("^(打开|开启)开+", "$1");
        t = t.replaceAll("^(关闭|关上)关+", "$1");
        t = t.replaceAll("^开开+", "打开");
        t = t.replaceAll("^关关+", "关闭");
        return t.trim();
    }

    /**
     * Extracts and normalizes sequential sub-commands from compound utterances.
     * e.g. "把空调调到24度顺便播放我喜欢的音乐" -> ["空调调到24度", "播放我喜欢的音乐"]
     * e.g. "打开车窗打开空调" -> ["打开车窗", "打开空调"]
     */
    public static List<String> extractSequentialCommands(String text) {
        List<String> res = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return res;

        String[] parts = CONNECTORS_SPLIT.split(text.trim());
        for (String p : parts) {
            String cleanPart = cleanCommand(p);
            if (TextUtils.isEmpty(cleanPart)) continue;

            Matcher vm = VERBS_SPLIT.matcher(cleanPart);
            List<Integer> splitIndices = new ArrayList<>();
            while (vm.find()) {
                splitIndices.add(vm.start());
            }

            if (splitIndices.size() >= 2) {
                for (int i = 0; i < splitIndices.size(); i++) {
                    int start = splitIndices.get(i);
                    int end = (i + 1 < splitIndices.size()) ? splitIndices.get(i + 1) : cleanPart.length();
                    String rawSub = cleanPart.substring(start, end);
                    if (i + 1 < splitIndices.size()) {
                        rawSub = rawSub.replaceAll("[和跟]+$", "");
                    }
                    String sub = cleanCommand(rawSub);
                    // Handle "把温度调到24度" following "打开空调": if prefix before verb is "把温度"/"温度" attach it
                    if (i > 0 && (sub.startsWith("调到") || sub.startsWith("调至") || sub.startsWith("设为") || sub.startsWith("设到") || sub.startsWith("开到"))) {
                        if (!sub.contains("温度") && !sub.contains("空调") && !sub.contains("风量") && sub.contains("度")) {
                            sub = "温度" + sub;
                        }
                    }
                    if (sub.length() >= 2) {
                        expandSharedVerbConjunction(sub, res);
                    }
                }
            } else if (splitIndices.size() == 1 && splitIndices.get(0) == 0
                    && (cleanPart.contains("和") || cleanPart.contains("跟"))) {
                expandSharedVerbConjunction(cleanPart, res);
            } else if (splitIndices.size() == 1 && splitIndices.get(0) >= 3) {
                int vStart = splitIndices.get(0);
                String before = cleanPart.substring(0, vStart).trim();
                String after = cleanPart.substring(vStart).trim();
                boolean beforeHasKw = false;
                for (String kw : DOMAIN_KEYWORDS) {
                    if (before.contains(kw)) {
                        beforeHasKw = true;
                        break;
                    }
                }
                boolean afterHasKwOrLen = false;
                for (String kw : DOMAIN_KEYWORDS) {
                    if (after.contains(kw)) {
                        afterHasKwOrLen = true;
                        break;
                    }
                }
                if (!afterHasKwOrLen && after.length() >= 5) {
                    afterHasKwOrLen = true;
                }

                if (beforeHasKw && afterHasKwOrLen) {
                    String b = cleanCommand(before);
                    String a = cleanCommand(after);
                    if (b.length() >= 2) res.add(b);
                    if (a.length() >= 2) res.add(a);
                } else {
                    res.add(cleanPart);
                }
            } else {
                if (cleanPart.length() >= 2) {
                    res.add(cleanPart);
                }
            }
        }
        return res;
    }

    /**
     * Expand shared-verb conjunctions like "打开车窗和天窗" -> ["打开车窗", "打开天窗"],
     * or keep the original clause unchanged if any split target is not a car domain keyword.
     */
    private static void expandSharedVerbConjunction(String clause, List<String> out) {
        if (TextUtils.isEmpty(clause) || clause.length() < 2) return;
        if (clause.contains("和") || clause.contains("跟")) {
            Matcher leadVerb = SHARED_LEAD_VERB_PATTERN.matcher(clause);
            if (leadVerb.matches()) {
                String verb = leadVerb.group(1);
                String rest = leadVerb.group(2);
                String[] targets = rest.split("[和跟]");
                if (targets.length >= 2 && targets.length <= 4) {
                    List<String> cand = new ArrayList<>();
                    boolean allDomain = true;
                    for (String tgt : targets) {
                        String tClean = cleanCommand(tgt);
                        boolean hasKw = false;
                        for (String kw : DOMAIN_KEYWORDS) {
                            if (tClean.contains(kw)) {
                                hasKw = true;
                                break;
                            }
                        }
                        if (!hasKw || tClean.length() < 2) {
                            allDomain = false;
                            break;
                        }
                        cand.add(verb + tClean);
                    }
                    if (allDomain) {
                        out.addAll(cand);
                        return;
                    }
                }
            }
        }
        out.add(clause);
    }

    private static final Pattern SMART_QA_OR_FUZZY = Pattern.compile(
            ".*(为什么|怎么|什么是|什么意思|帮我查|查一下|推荐|讲个|讲一个|翻译|算一下|算算|计算|等于几|是多少|是谁|哪位|介绍一下|科普|限号|限行|"
            + "会不会|要不要|需不需要|能不能|可以吗|有没有|是不是|多久|多少钱|几[个度点时天年次档]|哪[里儿个位些]|"
            + "好不好|怎么样|区别|对比|攻略|计划|规划|路线推荐|故事|笑话|冷笑话|诗|百科|新闻|"
            + "有点冷|有点热|好冷|好热|太闷|透透气|好困|有点吵|太吵|好吵|脚冷|吹脸|不舒服|心情|[吗么？\\?]$).*");

    /** Shared helper for LocalCarController: detect questions, fuzzy comfort, or multi-intent connectors. */
    public static boolean isQuestionOrFuzzy(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String t = text.trim();
        return WHOLE_SENTENCE_QUESTION_PATTERN.matcher(t).matches()
                || QUESTION_EXCLUSION_PATTERN.matcher(t).matches()
                || MULTI_INTENT_CONNECTORS.matcher(t).matches()
                || SMART_QA_OR_FUZZY.matcher(t).matches();
    }

    /** True only for closed-set media playback controls (excludes open-vocabulary MEDIA_SEARCH_PLAY). */
    public static boolean isClosedSetMediaCommand(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String t = text.trim();
        return MEDIA_FAVORITE_PLAY.matcher(t).matches()
                || MEDIA_RESUME_PLAY.matcher(t).matches()
                || MEDIA_PAUSE.matcher(t).matches()
                || MEDIA_NEXT.matcher(t).matches()
                || MEDIA_PREV.matcher(t).matches()
                || MEDIA_COLLECT.matcher(t).matches()
                || MEDIA_UNCOLLECT.matcher(t).matches();
    }

    /** True when stock ASR already clearly matched a closed-set zero-latency local command (skip Cloud ASR upload). */
    public static boolean shouldBypassCloudAsr(String text) {
        if (TextUtils.isEmpty(text)) return false;
        Decision d = evaluate(text, false, false);
        if (d == Decision.DIRECT_MEDIA_ACTION) {
            // Do NOT bypass Cloud ASR for open-vocabulary song/artist search so Cloud ASR can still fix song titles
            return isClosedSetMediaCommand(text);
        }
        return d == Decision.DIRECT_AC_TEMP_ACTION
                || d == Decision.DIRECT_LOCAL_CAR_ACTION
                || d == Decision.DIRECT_MULTI_CAR_ACTION
                || d == Decision.LOCAL_SCENE_MACRO
                || d == Decision.EXIT_CONTINUOUS_CHAT;
    }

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

        // Direct media actions (zero latency, multi-channel dispatch, works offline & with 3rd-party players)
        if (isMediaCommand(t)) {
            return Decision.DIRECT_MEDIA_ACTION;
        }

        // Direct AC temperature actions (0ms hardware bus on 820A via BaseACV2Control, NLU fallback on E03)
        if (isAcTempCommand(t)) {
            return Decision.DIRECT_AC_TEMP_ACTION;
        }

        // Pure unambiguous multi-command car/media/navi utterances (e.g. "关闭座椅加热打开空调")
        // Execute locally in 0ms without LLM latency, weak-network timeouts, or Qwen leaked JSON braces.
        if (!extractPureMultiCommands(t).isEmpty()) {
            return Decision.DIRECT_MULTI_CAR_ACTION;
        }

        // Single unambiguous car-control command on 820A (e.g. "打开车窗", "关闭空调", "打开座椅加热")
        // Execute directly via LocalCarController on CAN bus (< 50ms for windows/seats, bypassing 2-3s cloud NLU/LLM).
        if (!StockBridge.isE03() && LocalCarController.canHandle(t)) {
            return Decision.DIRECT_LOCAL_CAR_ACTION;
        }

        if (forceLlm || continuousChat) {
            return Decision.EAGER_LLM;
        }

        if (!AiConfig.get().eagerSmartPath) {
            return Decision.ALLOW_STOCK_WITH_FALLBACK;
        }

        // Multi-intent (connectors, punctuation, or multiple action verbs) or fuzzy comfort / QA -> eager LLM
        // Preserve stock real-time weather/time/ETA queries for native head-unit cards.
        boolean multiPunctuation = t.length() >= 6
                && (t.contains("，") || t.contains(",") || t.contains("、"));
        boolean isSmartQa = SMART_QA_OR_FUZZY.matcher(t).matches()
                && !STOCK_REALTIME_QUERY_PATTERN.matcher(t).matches();
        if (multiPunctuation || MULTI_INTENT_CONNECTORS.matcher(t).matches() || isSmartQa) {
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

    public static boolean isNonMusicSearch(String t) {
        if (TextUtils.isEmpty(t)) return true;
        return t.contains("收音机") || t.contains("电台") || t.contains("广播")
                || t.contains("FM") || t.contains("fm") || t.contains("新闻")
                || t.contains("视频") || t.contains("电影") || t.contains("电视剧")
                || t.contains("导航") || t.contains("路况") || t.contains("加油站")
                || t.contains("停车场") || t.contains("美食") || t.contains("餐厅")
                || t.contains("天气");
    }

    public static boolean isMediaCommand(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String t = text.trim();
        if (MEDIA_FAVORITE_PLAY.matcher(t).matches()
                || MEDIA_RESUME_PLAY.matcher(t).matches()
                || MEDIA_PAUSE.matcher(t).matches()
                || MEDIA_NEXT.matcher(t).matches()
                || MEDIA_PREV.matcher(t).matches()
                || MEDIA_COLLECT.matcher(t).matches()
                || MEDIA_UNCOLLECT.matcher(t).matches()) {
            return true;
        }
        java.util.regex.Matcher m = MEDIA_SEARCH_PLAY.matcher(t);
        if (m.matches()) {
            String target = m.group(2).trim();
            return !isNonMusicSearch(target) && target.length() >= 1 && target.length() <= 15;
        }
        return false;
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
