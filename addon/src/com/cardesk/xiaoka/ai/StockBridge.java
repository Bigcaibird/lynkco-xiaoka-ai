package com.cardesk.xiaoka.ai;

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
                            Log.i(TAG, "E03 closeFlowWindow: removeVrView(true, 2) invoked");
                        } catch (Throwable t) {
                            Log.w(TAG, "E03 removeVrView failed: " + t.getMessage());
                        }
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
                        return;
                    }

                    // 820A: dismiss floating window and abort VR listening engine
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
                            Log.i(TAG, "820A closeFlowWindow: removeVrView(true, Exit_Reason_Initiative) invoked");
                        } catch (Throwable t) {
                            Log.w(TAG, "820A removeVrView failed: " + t.getMessage());
                        }

                        try {
                            Class<?> logicCls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
                            Object logic = logicCls.getMethod("getInstance").invoke(null);
                            logicCls.getMethod("sendAbortVrMsg", boolean.class, exitReason.getClass()).invoke(logic, true, exitReason);
                            Log.i(TAG, "820A closeFlowWindow: sendAbortVrMsg(true, Exit_Reason_Initiative) invoked");
                        } catch (Throwable t) {
                            Log.w(TAG, "820A sendAbortVrMsg failed: " + t.getMessage());
                        }
                    }

                    try {
                        Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
                        Object logic = cls.getMethod("getInstance").invoke(null);
                        cls.getMethod("handleIdelMsg").invoke(logic);
                    } catch (Throwable ignored) {}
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
    public static void sendTextToNlu(String text) {
        if (TextUtils.isEmpty(text)) return;
        try {
            if (sIsE03) {
                Context ctx = sAppContext;
                if (ctx == null) return;
                Intent intent = new Intent("ecarx.intent.action.ECARX_TEXT_TO_NLU");
                intent.setPackage("com.ecarx.xiaoka");
                intent.putExtra("msg", text);
                ctx.sendBroadcast(intent);
                Log.i(TAG, "E03 sendTextToNlu (ECARX_TEXT_TO_NLU -> XSFEASVRService): " + text);
                return;
            }
            Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
            Object logic = cls.getMethod("getInstance").invoke(null);
            cls.getMethod("sendTextToNlu", String.class).invoke(logic, text);
            Log.i(TAG, "sendTextToNlu: " + text);
        } catch (Throwable t) {
            Log.w(TAG, "sendTextToNlu failed: " + t.getMessage());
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

    /** Check whether a stock Speech$VRmsg carries a concrete actionable domain (not just system/chat). */
    public static boolean isActionableStockDomain(Object vrMsg) {
        if (vrMsg == null) return false;
        String[] methods = {
            "hasAcV2", "hasVehicleV2", "hasCar", "hasNavi", "hasMedia",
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
                    if (onComplete != null) MAIN.post(onComplete);
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            closeFlowWindow();
                        }
                    }, 500L);
                }
            });
        } else if (onComplete != null) {
            MAIN.post(onComplete);
        }
        return true;
    }

    public static void playFavoriteMusic(final String text) {
        sendCarDeskMediaBroadcast("play_favorite", "", null);
        callMediaCenterPlay(1, "", "", text);
        sendQqFavoriteAction();
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void resumePlayMusic(final String text) {
        sendCarDeskMediaBroadcast("play", "", null);
        callMediaCenterPlayCtrl("playCtrlPlay");
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        sendQqControlUri(0);
        sendQqControlBroadcast(0);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void pauseMusic(final String text) {
        sendCarDeskMediaBroadcast("pause", "", null);
        callMediaCenterPlayCtrl("playCtrlPause");
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        sendQqControlUri(1);
        sendQqControlBroadcast(1);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void nextTrack(final String text) {
        sendCarDeskMediaBroadcast("next", "", null);
        callMediaCenterPlayCtrl("playCtrlNext");
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
        sendQqControlUri(3);
        sendQqControlBroadcast(3);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void prevTrack(final String text) {
        sendCarDeskMediaBroadcast("previous", "", null);
        callMediaCenterPlayCtrl("playCtrlPrevious");
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        sendQqControlUri(2);
        sendQqControlBroadcast(2);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void collectMusic(final boolean favorited, final String text) {
        sendCarDeskMediaBroadcast(favorited ? "collect" : "uncollect", "", favorited);
        callMediaCenterPlayCtrlCollect(0, favorited);
        sendQqControlUri(favorited ? 5 : 6);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
    }

    public static void searchAndPlayMusic(final String kw, final String text) {
        sendCarDeskMediaBroadcast("search_play", kw, null);
        callMediaCenterPlay(-1, kw, "", text);
        sendQqSearchAction(kw);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                sendTextToNlu(text);
            }
        }, 300L);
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
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Intent intent = new Intent("com.cardesk.media.VOICE_CMD");
            intent.putExtra("cmd", cmd);
            if (!TextUtils.isEmpty(keyword)) intent.putExtra("keyword", keyword);
            if (favorited != null) intent.putExtra("favorited", favorited.booleanValue());
            ctx.sendBroadcast(intent);
            Log.i(TAG, "sendCarDeskMediaBroadcast cmd=" + cmd + " kw=" + keyword + " fav=" + favorited);
        } catch (Throwable t) {
            Log.w(TAG, "sendCarDeskMediaBroadcast failed: " + t.getMessage());
        }
    }

    public static void callMediaCenterPlay(int targetPlayType, String song, String artist, String rawText) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return;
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
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlay failed: " + t.getMessage());
        }
    }

    public static void callMediaCenterPlayCtrl(String method) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return;
            mcpCls.getMethod(method).invoke(mcp);
            Log.i(TAG, "callMediaCenterPlayCtrl " + method);
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlayCtrl " + method + " failed: " + t.getMessage());
        }
    }

    public static void callMediaCenterPlayCtrlCollect(int type, boolean favorited) {
        try {
            Class<?> mcpCls = Class.forName("com.ecarx.xiaoka.manager.MediaCenterProcess");
            Object mcp = mcpCls.getMethod("getInstance").invoke(null);
            if (mcp == null) return;
            mcpCls.getMethod("playCtrlCollect", int.class, boolean.class).invoke(mcp, type, favorited);
            Log.i(TAG, "callMediaCenterPlayCtrlCollect type=" + type + " fav=" + favorited);
        } catch (Throwable t) {
            Log.w(TAG, "callMediaCenterPlayCtrlCollect failed: " + t.getMessage());
        }
    }

    public static void sendQqControlUri(int m0) {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Uri uri = Uri.parse("qqmusiccar://?action=20&m0=" + m0);
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.setPackage("com.tencent.qqmusiccar");
            ctx.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

    public static void sendQqControlBroadcast(int action) {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Intent intent = new Intent("com.tencent.qqmusiccar.action");
            intent.setPackage("com.tencent.qqmusiccar");
            intent.putExtra("action", action);
            intent.putExtra("pull_from", 45124L);
            ctx.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

    public static void sendQqFavoriteAction() {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Intent intent = new Intent("com.tencent.qqmusiccar.action");
            intent.setComponent(new ComponentName("com.tencent.qqmusiccar", "com.tencent.qqmusiccar.app.activity.DispacherActivityForThird"));
            intent.putExtra("action", 4);
            intent.putExtra("pull_from", 45124L);
            intent.putExtra("m1", true);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable ignored) {
            try {
                Intent bIntent = new Intent("com.tencent.qqmusiccar.action");
                bIntent.setPackage("com.tencent.qqmusiccar");
                bIntent.putExtra("action", 4);
                bIntent.putExtra("m1", true);
                ctx.sendBroadcast(bIntent);
            } catch (Throwable ignored2) {}
        }
    }

    public static void sendQqSearchAction(String keyword) {
        Context ctx = sAppContext;
        if (ctx == null || TextUtils.isEmpty(keyword)) return;
        try {
            String base64Key = Base64.encodeToString(keyword.trim().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            Intent intent = new Intent("com.tencent.qqmusiccar.action");
            intent.setComponent(new ComponentName("com.tencent.qqmusiccar", "com.tencent.qqmusiccar.app.activity.DispacherActivityForThird"));
            intent.putExtra("action", 8);
            intent.putExtra("pull_from", 45124L);
            intent.putExtra("search_key", base64Key);
            intent.putExtra("m1", true);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable ignored) {}
    }
}
