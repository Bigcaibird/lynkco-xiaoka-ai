package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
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
                    if (sIsE03) {
                        Context ctx = sAppContext;
                        if (ctx == null) return;
                        Class<?> cls = Class.forName("com.ecarx.xiaoka.domain.flow.XKFlowWindowManager");
                        Object mgr = cls.getMethod("getInstance", Context.class).invoke(null, ctx);
                        cls.getMethod("removeVrView", boolean.class, int.class).invoke(mgr, true, 2);
                        return;
                    }
                    Class<?> cls = Class.forName("com.ecarx.xiaoka.base.logic.XKSystemLogic");
                    Object logic = cls.getMethod("getInstance").invoke(null);
                    cls.getMethod("handleIdelMsg").invoke(logic);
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
}
