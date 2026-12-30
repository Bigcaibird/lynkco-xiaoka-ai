package com.cardesk.xiaoka.ai;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency reflection bridge into stock XiaoKa internals (both 820A AIXiaokaGUI
 * and E03 GKAIServiceUI) and car broadcasts. Zero extra process overhead.
 */
public final class StockBridge {
    private static final String TAG = "XiaokaAI.Bridge";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Context sAppContext;
    private static volatile boolean sIsE03 = false;

    public static void init(Context ctx) {
        if (ctx != null) {
            sAppContext = ctx.getApplicationContext();
            sIsE03 = "com.ecarx.xiaokagui".equals(sAppContext.getPackageName());
        }
    }

    public static boolean isE03() {
        return sIsE03;
    }

    public static Context getAppContext() {
        return sAppContext;
    }

    public static boolean isNetworkAvailable() {
        Context ctx = sAppContext;
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Display AI reply text inside stock XiaoKa floating window bubble. */
    public static void showAiBubbleText(final String text) {
        if (TextUtils.isEmpty(text)) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (sIsE03) {
                        Context ctx = sAppContext;
                        if (ctx == null) return;
                        Class<?> evtCls = Class.forName("com.ecarx.xiaoka.eas.event.SystemEvent$BaseEvent");
                        Object evt = evtCls.newInstance();
                        evtCls.getMethod("setTtsText", String.class).invoke(evt, text);
                        evtCls.getMethod("setTtsType", int.class).invoke(evt, 0);
                        Class<?> mgrCls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                        Object mgr = mgrCls.getMethod("getInstance", Context.class).invoke(null, ctx);
                        mgrCls.getMethod("onEvent", evtCls, boolean.class).invoke(mgr, evt, true);
                        return;
                    }
                    Class<?> evtCls = Class.forName("com.ecarx.xiaoka.domain.system.event.XKSystemEvent");
                    Object evt = evtCls.newInstance();
                    evtCls.getMethod("setTtsText", String.class).invoke(evt, text);
                    evtCls.getMethod("setTtsType", int.class).invoke(evt, 2);
                    postStickyEvent(evt);
                } catch (Throwable t) {
                    Log.w(TAG, "showAiBubbleText failed: " + t.getMessage());
                }
            }
        });
    }

    /** Display user ASR text inside stock XiaoKa floating window. */
    public static void showAsrBubbleText(final String text) {
        if (TextUtils.isEmpty(text)) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (sIsE03) {
                        Context ctx = sAppContext;
                        if (ctx == null) return;
                        Class<?> evtCls = Class.forName("com.ecarx.xiaoka.eas.event.SystemEvent$AsrEvent");
                        Object evt = evtCls.newInstance();
                        evtCls.getMethod("setAsr", String.class).invoke(evt, text);
                        evtCls.getMethod("setAsrStatus", int.class).invoke(evt, 2);
                        Class<?> mgrCls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                        Object mgr = mgrCls.getMethod("getInstance", Context.class).invoke(null, ctx);
                        mgrCls.getMethod("onEvent", evtCls).invoke(mgr, evt);
                        return;
                    }
                    Class<?> evtCls = Class.forName("com.ecarx.xiaoka.domain.system.event.XKAsrEvent");
                    Object evt = evtCls.newInstance();
                    evtCls.getMethod("setAsr", String.class).invoke(evt, text);
                    evtCls.getMethod("setAsrStatus", int.class).invoke(evt, 2);
                    postEvent(evt);
                } catch (Throwable t) {
                    Log.w(TAG, "showAsrBubbleText failed: " + t.getMessage());
                }
            }
        });
    }

    public static void openFlowWindow() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Context ctx = sAppContext;
                    if (ctx == null) return;
                    Class<?> cls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                    Object mgr = cls.getMethod("getInstance", Context.class).invoke(null, ctx);
                    cls.getMethod(sIsE03 ? "startVrView" : "startVr").invoke(mgr);
                } catch (Throwable t) {
                    Log.w(TAG, "openFlowWindow failed: " + t.getMessage());
                }
            }
        });
    }

    public static void closeFlowWindow() {
        closeFlowWindowInternal(true);
    }

    /** Dismiss only the floating UI overlay without aborting the stock VR/NLU engine session. */
    public static void dismissFlowWindowOnly() {
        closeFlowWindowInternal(false);
    }

    private static void closeFlowWindowInternal(final boolean abortVrEngine) {
        AiBrainHub.resetAskFlowSeed();
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Context ctx = sAppContext;
                    if (ctx == null) return;
                    if (sIsE03) {
                        try {
                            Class<?> cls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                            Object mgr = cls.getMethod("getInstance", Context.class).invoke(null, ctx);
                            cls.getMethod("removeVrView", boolean.class, int.class).invoke(mgr, true, 2);
                            Log.i(TAG, "E03 closeFlowWindow(abort=" + abortVrEngine + "): removeVrView(true, 2) invoked");
                        } catch (Throwable t) {
                            Log.w(TAG, "E03 removeVrView failed: " + t.getMessage());
                        }
                        if (abortVrEngine) {
                            try {
                                Class<?> easCls = Class.forName("com.ecarx.xiaoka.EasServiceManager");
                                Object easMgr = easCls.getMethod("getInstance").invoke(null);
                                try {
                                    easCls.getMethod("abortVrEngine", boolean.class, int.class).invoke(easMgr, true, 2);
                                } catch (NoSuchMethodException e) {
                                    easCls.getMethod("abortVrEngine").invoke(easMgr);
                                }
                                Log.i(TAG, "E03 closeFlowWindow: abortVrEngine invoked");
                            } catch (Throwable t) {
                                Log.w(TAG, "E03 abortVrEngine failed: " + t.getMessage());
                            }
                        }
                        return;
                    }

                    // 820A: dismiss floating window, and optionally abort VR listening engine
                    Object exitReason = null;
                    try {
                        Class<?> reasonCls = Class.forName("com.ecarx.xiaoka.base.protobuf.System$ExitReason");
                        exitReason = reasonCls.getMethod("valueOf", String.class).invoke(null, "Exit_Reason_Initiative");
                    } catch (Throwable t) {
                        Log.w(TAG, "820A resolve Exit_Reason_Initiative failed: " + t.getMessage());
                    }

                    if (exitReason != null) {
                        try {
                            Class<?> mgrCls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                            Object mgr = mgrCls.getMethod("getInstance", Context.class).invoke(null, ctx);
                            mgrCls.getMethod("removeVrView", boolean.class, exitReason.getClass()).invoke(mgr, true, exitReason);
                            Log.i(TAG, "820A closeFlowWindow(abort=" + abortVrEngine + "): removeVrView(true, Exit_Reason_Initiative) invoked");
                        } catch (Throwable t) {
                            Log.w(TAG, "820A removeVrView failed: " + t.getMessage());
                        }

                        if (abortVrEngine) {
                            try {
                                Class<?> logicCls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
                                Object logic = logicCls.getMethod("getInstance").invoke(null);
                                logicCls.getMethod("sendAbortVrMsg", boolean.class, exitReason.getClass()).invoke(logic, true, exitReason);
                                Log.i(TAG, "820A closeFlowWindow: sendAbortVrMsg(true, Exit_Reason_Initiative) invoked");
                            } catch (Throwable t) {
                                Log.w(TAG, "820A sendAbortVrMsg failed: " + t.getMessage());
                            }
                        }
                    }

                    if (abortVrEngine) {
                        try {
                            Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
                            Object logic = cls.getMethod("getInstance").invoke(null);
                            cls.getMethod("handleIdelMsg").invoke(logic);
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "closeFlowWindow failed: " + t.getMessage());
                }
            }
        });
    }

    /** Start another VR listening round (for continuous dialogue without re-waking). */
    public static void startListening() {
        try {
            if (sIsE03) {
                Class<?> cls = Class.forName("com.ecarx.xiaoka.EasServiceManager");
                Object mgr = cls.getMethod("getInstance").invoke(null);
                cls.getMethod("startVrEngine").invoke(mgr);
                Log.i(TAG, "E03 startListening triggered via EasServiceManager");
                return;
            }
            Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
            Object logic = cls.getMethod("getInstance").invoke(null);
            cls.getMethod("sendStartVRMsg", int.class).invoke(logic, 1);
            Log.i(TAG, "startListening triggered for continuous dialogue");
        } catch (Throwable t) {
            Log.w(TAG, "startListening failed: " + t.getMessage());
        }
    }

    /** Forward a natural-language command into stock 25-domain NLU (+ third-party music bridge). */
    public static boolean sendTextToNlu(String text) {
        if (TextUtils.isEmpty(text)) return false;
        try {
            if (sIsE03) {
                Context ctx = sAppContext;
                if (ctx == null) return false;
                Intent intent = new Intent("ecarx.intent.action.ECARX_TEXT_TO_NLU");
                intent.setPackage("com.ecarx.xiaoka");
                intent.putExtra("msg", text);
                ctx.sendBroadcast(intent);
                Log.i(TAG, "E03 sendTextToNlu (ECARX_TEXT_TO_NLU -> XSFEASVRService): " + text);
                return true;
            }
            Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
            Object logic = cls.getMethod("getInstance").invoke(null);
            cls.getMethod("sendTextToNlu", String.class).invoke(logic, text);
            Log.i(TAG, "sendTextToNlu: " + text);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "sendTextToNlu failed: " + t.getMessage());
            return false;
        }
    }

    /** Apply a custom wake-up word into /sdcard/vr/wuw.cop and notify Nuance 19B. */
    public static void applyCustomWakeupWord(String word) {
        if (TextUtils.isEmpty(word)) return;
        String clean = word.trim();
        try {
            // Check if /sdcard/vr/wuw.cop already contains this exact word to avoid redundant cop re-compiles
            File wuwFile = new File("/sdcard/vr/wuw.cop");
            if (wuwFile.exists() && wuwFile.length() > 0) {
                try {
                    byte[] bytes = new byte[(int) Math.min(wuwFile.length(), 1024)];
                    java.io.FileInputStream fis = new java.io.FileInputStream(wuwFile);
                    int n = fis.read(bytes);
                    fis.close();
                    if (n > 0) {
                        String existing = new String(bytes, 0, n, StandardCharsets.UTF_8);
                        if (existing.contains(clean)) {
                            Log.i(TAG, "/sdcard/vr/wuw.cop already has '" + clean + "', skipping redundant cop re-compile");
                            return;
                        }
                    }
                } catch (Throwable ignored) {}
            }

            if (sIsE03) {
                File dir = new File("/sdcard/vr");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, "wuw.cop");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(clean.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                Log.i(TAG, "E03 applyCustomWakeupWord wrote /sdcard/vr/wuw.cop: " + clean);
                return;
            }
            Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
            Object logic = cls.getMethod("getInstance").invoke(null);
            cls.getMethod("handleAddWUWMsg", String.class).invoke(logic, clean);
            Log.i(TAG, "applyCustomWakeupWord: " + clean);
        } catch (Throwable t) {
            Log.w(TAG, "applyCustomWakeupWord failed: " + t.getMessage());
        }
    }

    /** Speak via stock XCTtsService (offline fallback). */
    public static void playStockTts(final String text, final Runnable onEnd) {
        if (TextUtils.isEmpty(text)) {
            if (onEnd != null) MAIN.post(onEnd);
            return;
        }
        // One-shot guard ensures onEnd is triggered at most ONCE, preventing infinite VR re-listening loops
        final AtomicBoolean endGuard = (onEnd != null) ? new AtomicBoolean(false) : null;
        final Runnable safeOnEnd = (onEnd != null) ? new Runnable() {
            @Override
            public void run() {
                if (endGuard.compareAndSet(false, true)) {
                    onEnd.run();
                }
            }
        } : null;

        try {
            Context ctx = sAppContext;
            if (ctx == null) return;
            if (sIsE03) {
                Class<?> playCls = Class.forName("com.ecarx.xiaoka.action.XKTtsPlay");
                Object playMgr = playCls.getMethod("getInstance", Context.class).invoke(null, ctx);
                if (safeOnEnd != null) {
                    Class<?> listenerCls = Class.forName("com.ecarx.xiaoka.action.XKTtsPlay$TtsEndListener");
                    Object proxy = Proxy.newProxyInstance(
                            listenerCls.getClassLoader(),
                            new Class<?>[]{listenerCls},
                            new InvocationHandler() {
                                @Override
                                public Object invoke(Object proxyObj, Method method, Object[] args) {
                                    if ("playEnd".equals(method.getName())) {
                                        MAIN.post(safeOnEnd);
                                    }
                                    return null;
                                }
                            });
                    playCls.getMethod("setListener", listenerCls, int.class).invoke(playMgr, proxy, 0);
                }
                Object ok = playCls.getMethod("play", String.class, int.class, String.class)
                        .invoke(playMgr, text, -1, "");
                Log.i(TAG, "E03 playStockTts invoked ok=" + ok + " text=" + text);
                if (!Boolean.TRUE.equals(ok) && safeOnEnd != null) {
                    MAIN.post(safeOnEnd);
                }
                return;
            }
            Class<?> ttsCls = Class.forName("com.ecarx.xiaoka.manager.XKTTSManager");
            Object ttsMgr = ttsCls.getMethod("getInstance", Context.class).invoke(null, ctx);
            Class<?> audioCls = Class.forName("com.ecarx.xiaoka.manager.XKAudioManager");
            Object audioMgr = audioCls.getMethod("getInstance", Context.class).invoke(null, ctx);
            int streamType = (Integer) audioCls.getMethod("getVrStreamType").invoke(audioMgr);

            ttsCls.getMethod("stopTTS").invoke(ttsMgr);
            ttsCls.getMethod("setTtsPlaying", boolean.class).invoke(ttsMgr, true);
            ttsCls.getMethod("playTTS", String.class, int.class).invoke(ttsMgr, text, streamType);

            if (safeOnEnd != null) {
                Class<?> listenerCls = Class.forName("com.ecarx.xiaoka.manager.XKTTSManager$TtsEndListener");
                Object proxy = Proxy.newProxyInstance(
                        listenerCls.getClassLoader(),
                        new Class<?>[]{listenerCls},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxyObj, Method method, Object[] args) {
                                if ("playEnd".equals(method.getName())) {
                                    MAIN.post(safeOnEnd);
                                }
                                return null;
                            }
                        });
                ttsCls.getMethod("setListener", listenerCls).invoke(ttsMgr, proxy);
            }
        } catch (Throwable t) {
            Log.w(TAG, "playStockTts failed: " + t.getMessage());
            if (safeOnEnd != null) MAIN.post(safeOnEnd);
        }
    }

    public static void stopStockTts() {
        try {
            Context ctx = sAppContext;
            if (ctx == null) return;
            if (sIsE03) {
                Class<?> hCls = Class.forName("com.ecarx.xiaoka.action.XKTtsHandler");
                Object h = hCls.getMethod("getInstance").invoke(null);
                hCls.getMethod("stopTTS").invoke(h);
                return;
            }
            Class<?> ttsCls = Class.forName("com.ecarx.xiaoka.manager.XKTTSManager");
            Object ttsMgr = ttsCls.getMethod("getInstance", Context.class).invoke(null, ctx);
            ttsCls.getMethod("stopTTS").invoke(ttsMgr);
        } catch (Throwable t) {
            Log.w(TAG, "stopStockTts failed: " + t.getMessage());
        }
    }

    /** Send standard AMap Auto navigation broadcast. */
    public static void sendAmapNavigate(String poiName, double lat, double lon) {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Intent intent = new Intent("AUTONAVI_STANDARD_BROADCAST_RECV");
            if (lat != 0.0 && lon != 0.0) {
                intent.putExtra("KEY_TYPE", 10038);
                intent.putExtra("POINAME", poiName != null ? poiName : "");
                intent.putExtra("LAT", lat);
                intent.putExtra("LON", lon);
                intent.putExtra("DEV", 0);
                intent.putExtra("STYLE", 0);
                intent.putExtra("SOURCE_APP", "XiaokaAI");
            } else {
                intent.putExtra("KEY_TYPE", 10036);
                intent.putExtra("KEYWORDS", poiName != null ? poiName : "");
                intent.putExtra("SOURCE_APP", "XiaokaAI");
            }
            ctx.sendBroadcast(intent);
            Log.i(TAG, "Sent AMap broadcast: poi=" + poiName + " lat=" + lat + " lon=" + lon);
        } catch (Throwable t) {
            Log.w(TAG, "sendAmapNavigate failed: " + t.getMessage());
        }
    }

    /** Get real-time car speed in km/h (0 if unavailable). */
    public static int getCarSpeedKmh() {
        try {
            Context ctx = sAppContext;
            if (ctx == null) return 0;
            Class<?> cls = Class.forName("com.ecarx.xiaoka.manager.VehicleV2Manager");
            Object mgr = cls.getMethod("getInstance", Context.class).invoke(null, ctx);
            Object val = cls.getMethod("getCarSpeed").invoke(mgr);
            if (val instanceof Number) {
                return ((Number) val).intValue();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** Build a compact (< 150 tokens) real-time vehicle context for LLM System Prompt. */
    public static String buildCarContextSummary(int micPosition) {
        StringBuilder sb = new StringBuilder();
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm (EEE)", Locale.CHINA).format(new Date());
        sb.append("当前时间: ").append(now);

        int speed = getCarSpeedKmh();
        sb.append("；车速: ").append(speed).append("km/h");
        if (speed > AiConfig.get().drivingBriefSpeedKmh) {
            sb.append("(行驶中，请简短回复<=40字)");
        } else {
            sb.append("(驻车)");
        }

        String seat = (micPosition == 2) ? "副驾" : "主驾";
        sb.append("；当前发话音区: ").append(seat);

        try {
            Class<?> autoCls = Class.forName("com.ecarx.xiaoka.manager.XKAutoManager");
            Object autoMgr = autoCls.getMethod("getInstance").invoke(null);
            Object geo = autoCls.getMethod("getGeoLocation").invoke(autoMgr);
            if (geo != null && !TextUtils.isEmpty(geo.toString())) {
                sb.append("；位置: ").append(geo.toString());
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /** Check whether a stock Speech$VRmsg carries a SYSTEM message (wakeup/ASR/ReadTTS/VRState). */
    public static boolean isSystemVrMsg(Object vrMsg) {
        if (vrMsg == null) return false;
        try {
            return Boolean.TRUE.equals(vrMsg.getClass().getMethod("hasSystem").invoke(vrMsg));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Check whether a stock Speech$VRmsg carries a concrete actionable domain (not just system/chat). */
    public static boolean isActionableStockDomain(Object vrMsg) {
        if (vrMsg == null) return false;
        String[] methods = {
            "hasAc", "hasAcV2", "hasVehicle", "hasVehicleV2", "hasCar", "hasNavi", "hasMedia",
            "hasPhone", "hasTuner", "hasNetradio", "hasSetting", "hasSmarthome",
            "hasReminder", "hasAgenda", "hasPageOpt", "hasGames"
        };
        Class<?> cls = vrMsg.getClass();
        for (String m : methods) {
            try {
                Object res = cls.getMethod(m).invoke(vrMsg);
                if (Boolean.TRUE.equals(res)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static void postEvent(Object evt) throws Exception {
        Class<?> ebCls = Class.forName("org.greenrobot.eventbus.EventBus");
        Object eb = ebCls.getMethod("a").invoke(null);
        ebCls.getMethod("d", Object.class).invoke(eb, evt);
    }

    private static void postStickyEvent(Object evt) throws Exception {
        Class<?> ebCls = Class.forName("org.greenrobot.eventbus.EventBus");
        Object eb = ebCls.getMethod("a").invoke(null);
        ebCls.getMethod("f", Object.class).invoke(eb, evt);
    }

    public static boolean handleMediaCommand(String text) {
        return handleMediaCommand(text, true, null);
    }

    public static boolean handleMediaCommand(String text, boolean speakFeedback) {
        return handleMediaCommand(text, speakFeedback, null);
    }

    public static boolean handleMediaCommand(String text, boolean speakFeedback, final Runnable onComplete) {
        if (TextUtils.isEmpty(text)) {
            if (onComplete != null) MAIN.post(onComplete);
            return false;
        }
        final String clean = text.trim();
        if (!AiIntentArbiter.isMediaCommand(clean)) {
            if (onComplete != null) MAIN.post(onComplete);
            return false;
        }

        String feedback = "";
        if (AiIntentArbiter.MEDIA_FAVORITE_PLAY.matcher(clean).find()) {
            feedback = "好的，为您播放收藏的音乐。";
            playFavoriteMusic(clean);
        } else if (AiIntentArbiter.MEDIA_RESUME_PLAY.matcher(clean).find()) {
            feedback = "好的，继续播放。";
            resumePlayMusic(clean);
        } else if (AiIntentArbiter.MEDIA_PAUSE.matcher(clean).find()) {
            feedback = "好的，已暂停播放。";
            pauseMusic(clean);
        } else if (AiIntentArbiter.MEDIA_NEXT.matcher(clean).find()) {
            feedback = "好的，为您播放下一首。";
            nextTrack(clean);
        } else if (AiIntentArbiter.MEDIA_PREV.matcher(clean).find()) {
            feedback = "好的，为您播放上一首。";
            prevTrack(clean);
        } else if (AiIntentArbiter.MEDIA_COLLECT.matcher(clean).find()) {
            feedback = "好的，已收藏这首歌。";
            collectMusic(true, clean);
        } else if (AiIntentArbiter.MEDIA_UNCOLLECT.matcher(clean).find()) {
            feedback = "好的，已取消收藏。";
            collectMusic(false, clean);
        } else {
            Matcher m = AiIntentArbiter.MEDIA_SEARCH_PLAY.matcher(clean);
            if (m.find()) {
                String kw = m.group(2);
                if (TextUtils.isEmpty(kw)) kw = clean;
                else kw = kw.trim();
                feedback = "好的，正在为您播放" + kw + "。";
                searchAndPlayMusic(kw, clean);
            } else {
                feedback = "好的，继续播放。";
                resumePlayMusic(clean);
            }
        }

        if (speakFeedback) {
            final String finalFb = feedback;
            showAiBubbleText(finalFb);
            StreamTtsPlayer.speak(finalFb, new Runnable() {
                @Override
                public void run() {
                    if (onComplete != null) {
                        MAIN.post(onComplete);
                    } else {
                        MAIN.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                dismissFlowWindowOnly();
                            }
                        }, 500L);
                    }
                }
            });
        } else if (onComplete != null) {
            MAIN.post(onComplete);
        }
        return true;
    }

    public static void playFavoriteMusic(final String text) {
        sendCarDeskMediaBroadcast("play_favorite", "", null, new Runnable() {
            @Override
            public void run() {
                if (!callMediaCenterPlay(1, "", "", text)) {
                    AiBrainHub.markInternalNluUsed();
                    sendTextToNlu(text);
                }
            }
        });
    }

    public static void resumePlayMusic(final String text) {
        sendCarDeskMediaBroadcast("play", "", null, new Runnable() {
            @Override
            public void run() {
                if (sIsE03) {
                    AiBrainHub.markInternalNluUsed();
                    if (!sendTextToNlu(text)) {
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                    }
                } else {
                    callMediaCenterPlayCtrl("playCtrlPlay");
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                }
            }
        });
    }

    public static void pauseMusic(final String text) {
        sendCarDeskMediaBroadcast("pause", "", null, new Runnable() {
            @Override
            public void run() {
                if (sIsE03) {
                    AiBrainHub.markInternalNluUsed();
                    if (!sendTextToNlu(text)) {
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                    }
                } else {
                    callMediaCenterPlayCtrl("playCtrlPause");
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                }
            }
        });
    }

    public static void nextTrack(final String text) {
        sendCarDeskMediaBroadcast("next", "", null, new Runnable() {
            @Override
            public void run() {
                if (sIsE03) {
                    AiBrainHub.markInternalNluUsed();
                    if (!sendTextToNlu(text)) {
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                    }
                } else {
                    callMediaCenterPlayCtrl("playCtrlNext");
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                }
            }
        });
    }

    public static void prevTrack(final String text) {
        sendCarDeskMediaBroadcast("previous", "", null, new Runnable() {
            @Override
            public void run() {
                if (sIsE03) {
                    AiBrainHub.markInternalNluUsed();
                    if (!sendTextToNlu(text)) {
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    }
                } else {
                    callMediaCenterPlayCtrl("playCtrlPrevious");
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                }
            }
        });
    }

    public static void collectMusic(final boolean favorited, final String text) {
        sendCarDeskMediaBroadcast(favorited ? "collect" : "uncollect", "", favorited, new Runnable() {
            @Override
            public void run() {
                if (!callMediaCenterPlayCtrlCollect(0, favorited)) {
                    AiBrainHub.markInternalNluUsed();
                    sendTextToNlu(text);
                }
            }
        });
    }

    public static void searchAndPlayMusic(final String kw, final String text) {
        sendCarDeskMediaBroadcast("search_play", kw, null, new Runnable() {
            @Override
            public void run() {
                if (!callMediaCenterPlay(-1, kw, "", text)) {
                    AiBrainHub.markInternalNluUsed();
                    sendTextToNlu(text);
                }
            }
        });
    }

    public static void dispatchMediaKey(int keyCode) {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                long now = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
                Log.i(TAG, "dispatchMediaKey keyCode=" + keyCode);
            }
        } catch (Throwable t) {
            Log.w(TAG, "dispatchMediaKey failed: " + t.getMessage());
        }
    }

    public static void sendCarDeskMediaBroadcast(String cmd, String keyword, Boolean favorited) {
        sendCarDeskMediaBroadcast(cmd, keyword, favorited, null);
    }

    /**
     * 通过有序广播把媒体语音指令交给增强桌面按用户设定的默认媒体源统一路由（Sonora/QQ/网易云/汽水/积木）。
     * 仅当增强桌面未接管（未返回 RESULT_OK）时才执行 fallback，避免重复下发或误唤起 QQ 音乐。
     */
    public static void sendCarDeskMediaBroadcast(
            final String cmd, final String keyword, final Boolean favorited, final Runnable fallback) {
        Context ctx = sAppContext;
        if (ctx == null) {
            if (fallback != null) MAIN.post(fallback);
            return;
        }
        try {
            Intent intent = new Intent("com.cardesk.media.VOICE_CMD");
            intent.putExtra("cmd", cmd);
            if (!TextUtils.isEmpty(keyword)) intent.putExtra("keyword", keyword);
            if (favorited != null) intent.putExtra("favorited", favorited.booleanValue());
            ctx.sendOrderedBroadcast(intent, null, new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent resultIntent) {
                    boolean handled = (getResultCode() == Activity.RESULT_OK);
                    Log.i(TAG, "sendCarDeskMediaBroadcast result cmd=" + cmd + " handled=" + handled);
                    if (!handled && fallback != null) {
                        fallback.run();
                    }
                }
            }, MAIN, Activity.RESULT_CANCELED, null, null);
            Log.i(TAG, "sendCarDeskMediaBroadcast(ordered) cmd=" + cmd + " kw=" + keyword + " fav=" + favorited);
        } catch (Throwable t) {
            Log.w(TAG, "sendCarDeskMediaBroadcast failed: " + t.getMessage());
            if (fallback != null) MAIN.post(fallback);
        }
    }

    public static boolean callMediaCenterPlay(int targetPlayType, String song, String artist, String rawText) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return false;
            Class<?> qmrCls = Class.forName("ecarx.xsf.mediacenter.vr.QMusicResult");
            Object qmr = qmrCls.newInstance();
            qmrCls.getField("operation").setInt(qmr, 1);
            qmrCls.getField("targetPlayType").setInt(qmr, targetPlayType);
            qmrCls.getField("sourceType").setInt(qmr, -2);
            qmrCls.getField("rawText").set(qmr, rawText != null ? rawText : "");
            qmrCls.getField("song").set(qmr, song != null ? song : "");
            qmrCls.getField("artist").set(qmr, artist != null ? artist : "");
            mcpCls.getMethod("handlePlayMusic", qmrCls).invoke(mcp, qmr);
            Log.i(TAG, "callMediaCenterPlay targetPlayType=" + targetPlayType + " song=" + song);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlay failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean callMediaCenterPlayCtrl(String method) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return false;
            mcpCls.getMethod(method).invoke(mcp);
            Log.i(TAG, "callMediaCenterPlayCtrl " + method);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlayCtrl " + method + " failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean callMediaCenterPlayCtrlCollect(int type, boolean favorited) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return false;
            mcpCls.getMethod("playCtrlCollect", int.class, boolean.class).invoke(mcp, type, favorited);
            Log.i(TAG, "callMediaCenterPlayCtrlCollect type=" + type + " fav=" + favorited);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlayCtrlCollect failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * Direct local hardware AC temperature control via 820A stock BaseACV2Control (0ms, zero cloud NLU timeout).
     * Returns true ONLY when the hardware API actually accepted the temperature write; returns false on E03
     * or when car status / HVAC API is unavailable so caller can cleanly fallback to stock NLU.
     */
    public static boolean handleAcTempCommand(
            String text, int micPosition, boolean speakFeedback, final Runnable onComplete) {
        if (TextUtils.isEmpty(text) || sIsE03) {
            return false;
        }
        String clean = AiIntentArbiter.cleanCommand(text);
        if (!AiIntentArbiter.isAcTempCommand(clean)) {
            return false;
        }

        // Parse zone: 0 = sync/all, 1 = left(driver), 2 = right(copilot)
        int zone = 0;
        String zoneLabel = "";
        if (clean.contains("主驾") || clean.contains("驾驶位") || clean.contains("左边") || clean.contains("左侧")) {
            zone = 1;
            zoneLabel = "主驾";
        } else if (clean.contains("副驾") || clean.contains("右边") || clean.contains("右侧")) {
            zone = 2;
            zoneLabel = "副驾";
        } else if (clean.contains("我这边") || clean.contains("这边")) {
            zone = (micPosition == 2) ? 2 : 1;
            zoneLabel = (zone == 2) ? "副驾" : "主驾";
        }

        // Parse intent mode: absolute, relative (+delta / -delta), or extreme (min / max)
        boolean isExtremeMin = clean.contains("最低") || clean.contains("最冷");
        boolean isExtremeMax = clean.contains("最高") || clean.contains("最热");
        Float absTemp = null;
        Float relDelta = null;

        if (!isExtremeMin && !isExtremeMax) {
            Matcher absM = Pattern.compile("([123][0-9](?:\\.[05])?|(?:十[五六七八九]|[一二三][十]?[一二三四五六七八九]?)(?:点[五5])?)\\s*度").matcher(clean);
            boolean isRelVerb = clean.contains("调高") || clean.contains("升高") || clean.contains("加高")
                    || clean.contains("提高") || clean.contains("调暖") || clean.contains("暖和") || clean.contains("调热")
                    || clean.contains("调低") || clean.contains("降低") || clean.contains("调冷")
                    || clean.contains("调凉") || clean.contains("凉快")
                    || Pattern.compile("(?:再|往)?(?:升|高|降|低)(?:一点|一些|一格|一下|点|[零一两二三四五半0-9]+(?:\\.[05]|点[五5])?度)").matcher(clean).find();
            if (!isRelVerb && absM.find()) {
                absTemp = parseChineseOrArabicNumber(absM.group(1));
            } else if (isRelVerb) {
                boolean isUp = clean.contains("调高") || clean.contains("升高") || clean.contains("加高")
                        || clean.contains("提高") || clean.contains("调暖") || clean.contains("暖和")
                        || clean.contains("调热") || Pattern.compile("(?:再|往)?(?:升|高)").matcher(clean).find();
                float mag = 2.0f;
                Matcher deltaM = Pattern.compile("([零一两二三四五半0-9]+(?:\\.[05]|点[五5])?)\\s*度").matcher(clean);
                if (deltaM.find()) {
                    Float parsed = parseChineseOrArabicNumber(deltaM.group(1));
                    if (parsed != null && parsed > 0f && parsed <= 10.0f) {
                        mag = parsed;
                    }
                } else if (clean.contains("一格")) {
                    mag = 0.5f;
                }
                relDelta = isUp ? mag : -mag;
            }
        }

        if (!isExtremeMin && !isExtremeMax && absTemp == null && relDelta == null) {
            return false;
        }

        try {
            Context ctx = sAppContext;
            if (ctx == null) return false;
            Class<?> ctrlCls = Class.forName("com.ecarx.xiaoka.domain.ac.manager.BaseACV2Control");
            Object ctrl = ctrlCls.getMethod("getInstance", Context.class).invoke(null, ctx);
            if (ctrl == null) return false;

            boolean supportDual = Boolean.TRUE.equals(ctrlCls.getMethod("isSupportDual").invoke(ctrl));
            float minT = invokeFloat(ctrlCls, ctrl, zone == 2 ? "getRightTemperatureMin" : "getLeftTemperatureMin", 15.5f);
            float maxT = invokeFloat(ctrlCls, ctrl, zone == 2 ? "getRightTemperatureMax" : "getLeftTemperatureMax", 28.5f);
            if (minT < 10.0f || minT > 22.0f) minT = 15.5f;
            if (maxT < 24.0f || maxT > 35.0f) maxT = 28.5f;
            float step = invokeFloat(ctrlCls, ctrl, "getTemperatureAdjustStepping", 0.5f);
            if (step <= 0.0f || step > 2.0f) step = 0.5f;

            float target;
            if (isExtremeMin) {
                target = minT;
            } else if (isExtremeMax) {
                target = maxT;
            } else if (absTemp != null) {
                target = absTemp;
            } else {
                float cur = invokeFloat(ctrlCls, ctrl, zone == 2 ? "getRightAreaTemperature" : "getLeftAreaTemperature", 23.0f);
                if (cur < 10.0f || cur > 35.0f) cur = 23.0f;
                target = cur + relDelta;
            }

            if (target < minT) target = minT;
            if (target > maxT) target = maxT;
            target = Math.round(target / step) * step;

            // Ensure HVAC is turned on before applying temperature if currently off
            try {
                boolean hvacOn = Boolean.TRUE.equals(ctrlCls.getMethod("isHvacOn").invoke(ctrl));
                if (!hvacOn) {
                    ctrlCls.getMethod("openHvac").invoke(ctrl);
                }
            } catch (Throwable ignored) {}

            boolean ok;
            if (!supportDual || zone == 0) {
                ok = Boolean.TRUE.equals(ctrlCls.getMethod("setTemp", float.class).invoke(ctrl, target));
            } else if (zone == 1) {
                ok = Boolean.TRUE.equals(ctrlCls.getMethod("setLeftTemp", float.class).invoke(ctrl, target));
            } else {
                ok = Boolean.TRUE.equals(ctrlCls.getMethod("setRightTemp", float.class).invoke(ctrl, target));
            }

            Log.i(TAG, "handleAcTempCommand text='" + clean + "' zone=" + zone
                    + " target=" + target + " range=[" + minT + "," + maxT + "] ok=" + ok);
            if (!ok) {
                return false;
            }

            if (speakFeedback) {
                String tempStr = (target == (int) target)
                        ? String.valueOf((int) target)
                        : String.format(Locale.US, "%.1f", target);
                final String fb = "好的，已将" + zoneLabel + "空调温度调至" + tempStr + "度。";
                showAiBubbleText(fb);
                StreamTtsPlayer.speak(fb, new Runnable() {
                    @Override
                    public void run() {
                        if (onComplete != null) {
                            MAIN.post(onComplete);
                        } else {
                            MAIN.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    dismissFlowWindowOnly();
                                }
                            }, 500L);
                        }
                    }
                });
            } else if (onComplete != null) {
                MAIN.post(onComplete);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "handleAcTempCommand failed, falling back to NLU: " + t.getMessage());
            return false;
        }
    }

    private static float invokeFloat(Class<?> cls, Object obj, String method, float fallback) {
        try {
            Object v = cls.getMethod(method).invoke(obj);
            if (v instanceof Number) {
                return ((Number) v).floatValue();
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static Float parseChineseOrArabicNumber(String raw) {
        if (TextUtils.isEmpty(raw)) return null;
        String s = raw.trim();
        if ("半".equals(s)) return 0.5f;
        try {
            return Float.parseFloat(s);
        } catch (Throwable ignored) {}

        float frac = 0.0f;
        int dotIdx = s.indexOf('点');
        String intPart = s;
        if (dotIdx >= 0) {
            intPart = s.substring(0, dotIdx);
            String dec = s.substring(dotIdx + 1);
            if ("五".equals(dec) || "5".equals(dec)) {
                frac = 0.5f;
            }
        }
        int val = 0;
        if (intPart.isEmpty()) {
            return frac > 0f ? frac : null;
        }
        if ("两".equals(intPart)) {
            return 2.0f + frac;
        }
        int tenIdx = intPart.indexOf('十');
        if (tenIdx >= 0) {
            String left = intPart.substring(0, tenIdx);
            String right = intPart.substring(tenIdx + 1);
            int tens = left.isEmpty() ? 1 : cnDigit(left);
            int ones = right.isEmpty() ? 0 : cnDigit(right);
            if (tens < 0 || ones < 0) return null;
            val = tens * 10 + ones;
        } else if (intPart.length() == 2) {
            int d1 = cnDigit(intPart.substring(0, 1));
            int d2 = cnDigit(intPart.substring(1, 2));
            if (d1 < 0 || d2 < 0) return null;
            val = d1 * 10 + d2;
        } else {
            int d = cnDigit(intPart);
            if (d < 0) return null;
            val = d;
        }
        return val + frac;
    }

    private static int cnDigit(String s) {
        if (s == null || s.length() != 1) return -1;
        switch (s.charAt(0)) {
            case '零': case '0': return 0;
            case '一': case '1': return 1;
            case '二': case '两': case '2': return 2;
            case '三': case '3': return 3;
            case '四': case '4': return 4;
            case '五': case '5': return 5;
            case '六': case '6': return 6;
            case '七': case '7': return 7;
            case '八': case '8': return 8;
            case '九': case '9': return 9;
            default: return -1;
        }
    }
}
