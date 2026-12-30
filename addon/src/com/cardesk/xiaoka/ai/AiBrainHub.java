package com.cardesk.xiaoka.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Central entry point invoked by the 5 minimal smali hooks inside AIXiaokaGUI.
 * Zero extra processes; runs inside com.ecarx.xiaoka.
 */
public final class AiBrainHub {
    private static final String TAG = "XiaokaAI.Hub";
    public static final String ACTION_AI_CMD = "com.cardesk.xiaoka.AI_CMD";

    private static final ExecutorService LLM_EXEC = Executors.newSingleThreadExecutor();
    private static final ExecutorService CAR_EXEC = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger sTurnSeq = new AtomicInteger(0);

    private static volatile boolean sInitialized = false;
    private static volatile int sLastMicPosition = 1; // 1=driver, 2=copilot
    private static volatile String sLastWuwWord = "";
    private static volatile boolean sForceLlmNextTurn = false;
    private static volatile boolean sContinuousChatMode = false;

    // Per-turn arbitration state
    private static volatile String sLastFinalAsr = "";
    private static volatile long sLastFinalAsrMs = 0L;
    private static volatile boolean sStockDomainHandled = false;
    private static volatile boolean sAiActiveForTurn = false;
    private static volatile boolean sHoldingVrIdle = false;
    private static volatile boolean sInternalNluDispatch = false;
    private static volatile long sInternalNluActiveUntilMs = 0L;
    private static volatile long sPendingNluFinishMs = 0L;
    private static volatile boolean sSuppressedStockInTurn = false;
    private static volatile long s820aAskFlowSeededAtMs = 0L;

    /** Called by StockBridge when floating window closes, so next debug op=ask can seed once if needed. */
    public static void resetAskFlowSeed() {
        s820aAskFlowSeededAtMs = 0L;
    }

    /** Hook 0: called at the end of XKApplication.onCreate(). */
    public static void init(Context ctx) {
        if (sInitialized || ctx == null) return;
        sInitialized = true;
        StockBridge.init(ctx);
        AiConfig cfg = AiConfig.reload();
        registerControlReceiver(ctx.getApplicationContext());
        // Warm up 820A BaseACV2Control & VehicleV2Manager async Car.create() bindings on background thread
        if (!StockBridge.isE03()) {
            final Context appCtx = ctx.getApplicationContext();
            CAR_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    LocalCarController.warmup(appCtx);
                }
            });
        }
        if (!TextUtils.isEmpty(cfg.customWakeupWord)) {
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    StockBridge.applyCustomWakeupWord(AiConfig.get().customWakeupWord);
                }
            }, 5000L);
        }
        Log.i(TAG, "AiBrainHub initialized (v1.1, target=" + (StockBridge.isE03() ? "e03" : "820a")
                + ", zero-extra-process, ready=" + cfg.isLlmReady() + ")");
    }

    /** Hook 7: inject native AI config entry into SettingHomeFragment. */
    public static void injectSettingsEntry(android.view.View root) {
        AiConfigPanel.injectSettingsEntry(root);
    }

    /** Hook 1: relaxed custom wake-up word check for SettingWakeupWordEditPresenter. */
    public static boolean checkWakeupWord(Context ctx, boolean hasChange, String word) {
        if (ctx == null) return false;
        if (!hasChange) {
            Toast.makeText(ctx, "请先修改唤醒词", Toast.LENGTH_SHORT).show();
            return false;
        }
        String trimmed = word == null ? "" : word.trim();
        if (trimmed.length() < 2 || trimmed.length() > 8) {
            Toast.makeText(ctx, "唤醒词长度需在 2~8 个字符之间", Toast.LENGTH_SHORT).show();
            return false;
        }
        Toast.makeText(ctx, "已保存自定义唤醒词：" + trimmed, Toast.LENGTH_SHORT).show();
        Log.i(TAG, "Custom wakeup word accepted (unlocked): " + trimmed);
        return true;
    }

    /** Hook 11: called at top of XKSystemLogic.handleVRwakeupMsg(VRwakeup). */
    public static void onVrWakeupStarted() {
        sTurnSeq.incrementAndGet();
        sHoldingVrIdle = false;
        sAiActiveForTurn = false;
        sStockDomainHandled = false;
        sForceLlmNextTurn = false;
        sPendingNluFinishMs = 0L;
        sInternalNluDispatch = false;
        sInternalNluActiveUntilMs = 0L;
        sSuppressedStockInTurn = false;
        sLastFinalAsr = "";
        sLastFinalAsrMs = 0L;
        StreamTtsPlayer.stop();
        CloudAsrClient.startCaptureIfEnabled();
    }

    /** Hook 13: called from XKSystemLogic.sendStartVRMsg(int) on steering-wheel voice button (PTT) wakeup. */
    public static void onButtonWakeup(int action) {
        sTurnSeq.incrementAndGet();
        sLastWuwWord = "";
        sForceLlmNextTurn = false;
        sHoldingVrIdle = false;
        sAiActiveForTurn = false;
        sStockDomainHandled = false;
        sPendingNluFinishMs = 0L;
        sInternalNluDispatch = false;
        sInternalNluActiveUntilMs = 0L;
        sSuppressedStockInTurn = false;
        sLastFinalAsr = "";
        sLastFinalAsrMs = 0L;
        StreamTtsPlayer.stop();
        CloudAsrClient.startCaptureIfEnabled();
        Log.i(TAG, "Button/PTT wakeup (action=" + action + ") -> reset turn state");
    }

    /** E03 Hook 1: called from EasServiceManager$3.startVrView(). */
    public static void onE03Wakeup() {
        onWakeup("", 1);
    }

    /**
     * E03 Hook 4: called at top of EasViewHandler.distributeEvent(EventParcelable, boolean).
     * @return true to suppress stock UI handling for this event.
     */
    public static boolean onE03EasEvent(Object eventParcelable) {
        if (eventParcelable == null) return false;
        try {
            Object value = eventParcelable.getClass().getMethod("getValue").invoke(eventParcelable);
            if (value == null) return false;
            String clsName = value.getClass().getName();
            if ("com.ecarx.xiaoka.eas.event.SystemEvent$AsrEvent".equals(clsName)) {
                String asr = (String) value.getClass().getMethod("getAsr").invoke(value);
                int status = (Integer) value.getClass().getMethod("getAsrStatus").invoke(value);
                onAsrText(asr, status);
                return false;
            }
            if ("com.ecarx.xiaoka.eas.event.SystemEvent$BaseEvent".equals(clsName)) {
                boolean cancelView = Boolean.TRUE.equals(
                        value.getClass().getMethod("isCancelView").invoke(value));
                if (cancelView && shouldHoldVrIdle(0)) {
                    return true;
                }
                String ttsText = (String) value.getClass().getMethod("getTtsText").invoke(value);
                int ttsType = (Integer) value.getClass().getMethod("getTtsType").invoke(value);
                if (!TextUtils.isEmpty(ttsText) && shouldInterceptStockTts(ttsText, ttsText, ttsType)) {
                    return true;
                }
                return false;
            }
            if (clsName.endsWith("NaviEvent") || clsName.endsWith("SettingEvent")
                    || clsName.endsWith("PhoneListEvent") || clsName.endsWith("WeatherEvent")
                    || clsName.endsWith("SmartHomeEvent") || clsName.endsWith("StockEvent")
                    || clsName.endsWith("AgendaEvent") || clsName.endsWith("FlightEvent")
                    || clsName.endsWith("HotelEvent") || clsName.endsWith("RestaurantEvent")
                    || clsName.endsWith("TrainEvent") || clsName.endsWith("GamesEvent")
                    || clsName.endsWith("SystemEvent$MagicEvent")) {
                sStockDomainHandled = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "onE03EasEvent failed: " + t.getMessage());
        }
        return false;
    }

    /** E03 Hook 3: called from EasServiceManager$3.playTts(read, isPlayBeep, ...). */
    public static boolean shouldInterceptE03Tts(String read, boolean isPlayBeep) {
        return shouldInterceptStockTts(read, read, isPlayBeep ? 1 : 2);
    }

    /** Hook 2: called from XKSystemLogic.handleWuwOut(WuwEventMsg). */
    public static void onWakeup(String wuwWord, int micPosition) {
        onWakeup(wuwWord, micPosition, 0);
    }

    /** Overloaded Hook 2: receives wuwType from WuwEventMsg.getWuwType().getNumber(). */
    public static void onWakeup(String wuwWord, int micPosition, int wuwType) {
        sTurnSeq.incrementAndGet();
        sLastWuwWord = wuwWord == null ? "" : wuwWord.trim();
        sLastMicPosition = micPosition;
        sStockDomainHandled = false;
        sAiActiveForTurn = false;
        sHoldingVrIdle = false;
        sPendingNluFinishMs = 0L;
        sInternalNluDispatch = false;
        sInternalNluActiveUntilMs = 0L;
        sSuppressedStockInTurn = false;
        sLastFinalAsr = "";
        sLastFinalAsrMs = 0L;
        StreamTtsPlayer.stop();
        CloudAsrClient.startCaptureIfEnabled();

        AiConfig cfg = AiConfig.get();
        // In Nuance 19B, stock wakeup words are "你好领克" / "嗨领克".
        // Only treat non-empty non-stock words (or explicit wuwType == 2) as custom WUW;
        // empty wuwWord (e.g. E03 startVrView / steering-wheel button PTT) must NOT trigger custom WUW greeting.
        boolean isStockWuw = sLastWuwWord.contains("领克") || sLastWuwWord.contains("lynkco");
        boolean isCustomWuw = (wuwType == 2)
                || (!TextUtils.isEmpty(cfg.customWakeupWord)
                    && !TextUtils.isEmpty(sLastWuwWord)
                    && (!isStockWuw || sLastWuwWord.contains(cfg.customWakeupWord)));

        if (cfg.enabled && isCustomWuw) {
            if (cfg.customWakeupDirectLlm) {
                sForceLlmNextTurn = true;
                Log.i(TAG, "Wakeup matched custom WUW (word='" + sLastWuwWord + "') -> direct LLM mode, seat=" + micPosition);
            }
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    StockBridge.showAiBubbleText("我在呢");
                    StreamTtsPlayer.speak("我在呢", null);
                }
            }, 100L);
        } else {
            sForceLlmNextTurn = false;
            Log.i(TAG, "Wakeup word='" + sLastWuwWord + "' seat=" + micPosition);
        }
    }

    /** Hook 3: called from XKSystemLogic.handleRecogResult(RecordResult). status: 1=mid, 2=final. */
    public static void onAsrText(String text, int status) {
        if (status != 2 || TextUtils.isEmpty(text)) {
            return;
        }
        AiConfig cfg = AiConfig.get();
        if (!cfg.enabled) {
            return;
        }

        final String clean = text.trim();
        long nowMs = System.currentTimeMillis();
        // Deduplicate rapid identical final ASR callbacks from stock engine (< 800ms)
        if (clean.equals(sLastFinalAsr) && (nowMs - sLastFinalAsrMs) < 800L) {
            Log.i(TAG, "Ignoring duplicate final ASR within 800ms: '" + clean + "'");
            return;
        }
        final int turnId = sTurnSeq.incrementAndGet();
        sLastFinalAsr = clean;
        sLastFinalAsrMs = nowMs;
        sStockDomainHandled = false;
        sAiActiveForTurn = false;
        sPendingNluFinishMs = 0L;
        sInternalNluDispatch = false;
        sInternalNluActiveUntilMs = 0L;
        sSuppressedStockInTurn = false;

        // If Cloud ASR takeover is enabled, skip upload when stock ASR already clearly matched a local fast command
        // (saves 0.8~1.5s round-trip on simple commands like "打开车窗" / "关闭空调" / "下一首").
        if (cfg.isCloudAsrReady() && StockBridge.isNetworkAvailable()) {
            if (AiIntentArbiter.shouldBypassCloudAsr(clean)) {
                CloudAsrClient.cancelCapture();
                Log.i(TAG, "Bypassing Cloud ASR for clear local command: '" + clean + "'");
                handleResolvedAsr(clean, false, turnId);
                return;
            }
            sAiActiveForTurn = true;
            sHoldingVrIdle = true;
            CloudAsrClient.stopAndTranscribe(clean, new CloudAsrClient.Callback() {
                @Override
                public void onResult(final String transcript, final boolean fromCloud) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (turnId != sTurnSeq.get()) return;
                            String resolved = TextUtils.isEmpty(transcript) ? clean : transcript.trim();
                            if (fromCloud) {
                                StockBridge.showAsrBubbleText(resolved);
                            }
                            sAiActiveForTurn = false;
                            sHoldingVrIdle = false;
                            handleResolvedAsr(resolved, fromCloud, turnId);
                        }
                    });
                }
            });
            return;
        }

        handleResolvedAsr(clean, false, turnId);
    }

    private static void handleResolvedAsr(final String clean, final boolean fromCloudAsr, final int turnId) {
        if (turnId != sTurnSeq.get()) return;
        AiConfig cfg = AiConfig.get();
        sLastFinalAsr = clean;
        sLastFinalAsrMs = System.currentTimeMillis();

        boolean forceLlm = sForceLlmNextTurn;
        sForceLlmNextTurn = false;

        AiIntentArbiter.Decision decision = AiIntentArbiter.evaluate(clean, forceLlm, sContinuousChatMode);
        Log.i(TAG, "ASR final='" + clean + "' fromCloud=" + fromCloudAsr + " decision=" + decision
                + " seat=" + sLastMicPosition + " continuous=" + sContinuousChatMode + " turn=" + turnId);

        switch (decision) {
            case DIRECT_MEDIA_ACTION:
                sAiActiveForTurn = true;
                sHoldingVrIdle = true;
                // Do NOT open sInternalNluActiveUntilMs unconditionally here — prevents stock NLU for the raw
                // utterance from executing a duplicate action. StockBridge will only open NLU if E03 falls back.
                final java.util.concurrent.atomic.AtomicBoolean mediaResetGuard =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable resetMediaTurn = new Runnable() {
                    @Override
                    public void run() {
                        if (mediaResetGuard.compareAndSet(false, true)) {
                            if (turnId == sTurnSeq.get()) {
                                sAiActiveForTurn = false;
                                sHoldingVrIdle = false;
                                MAIN.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (turnId == sTurnSeq.get() && !sAiActiveForTurn) {
                                            if (sInternalNluDispatch || System.currentTimeMillis() < sPendingNluFinishMs) {
                                                StockBridge.dismissFlowWindowOnly();
                                            } else {
                                                StockBridge.closeFlowWindow();
                                            }
                                        }
                                    }
                                }, 500L);
                            }
                        }
                    }
                };
                // Fail-safe reset so a media command never leaves sAiActiveForTurn stuck true
                MAIN.postDelayed(resetMediaTurn, 3000L);
                StockBridge.handleMediaCommand(clean, true, resetMediaTurn);
                break;

            case DIRECT_AC_TEMP_ACTION:
                sAiActiveForTurn = true;
                sHoldingVrIdle = true;
                final java.util.concurrent.atomic.AtomicBoolean acResetGuard =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable resetAcTurn = new Runnable() {
                    @Override
                    public void run() {
                        if (acResetGuard.compareAndSet(false, true)) {
                            if (turnId == sTurnSeq.get()) {
                                sAiActiveForTurn = false;
                                sHoldingVrIdle = false;
                                MAIN.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (turnId == sTurnSeq.get() && !sAiActiveForTurn) {
                                            // Full local hardware execution: abort stock VR session cleanly to prevent "操作超时"
                                            StockBridge.closeFlowWindow();
                                        }
                                    }
                                }, 500L);
                            }
                        }
                    }
                };
                final int acSeat = sLastMicPosition;
                CAR_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (turnId != sTurnSeq.get()) return;
                        boolean ok = StockBridge.handleAcTempCommand(clean, acSeat, true, resetAcTurn);
                        if (ok) {
                            MAIN.postDelayed(resetAcTurn, 3500L);
                        } else {
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (turnId != sTurnSeq.get()) return;
                                    // Direct hardware AC control unavailable (e.g. E03 or engine off): cleanly fallback to stock NLU
                                    boolean suppressedStock = sSuppressedStockInTurn;
                                    sAiActiveForTurn = false;
                                    sHoldingVrIdle = false;
                                    if (fromCloudAsr || suppressedStock) {
                                        // Permit stock NLU VRmsg & stock TTS/VR_IDLE directly without re-running local control
                                        sInternalNluActiveUntilMs = Math.max(sInternalNluActiveUntilMs, System.currentTimeMillis() + 4500L);
                                        StockBridge.sendTextToNlu(clean);
                                    }
                                }
                            });
                        }
                    }
                });
                break;

            case DIRECT_LOCAL_CAR_ACTION:
                sAiActiveForTurn = true;
                sHoldingVrIdle = true;
                final int carSeat = sLastMicPosition;
                final boolean carContChat = sContinuousChatMode;
                final String carClean = AiIntentArbiter.cleanCommand(clean);
                CAR_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (turnId != sTurnSeq.get()) return;
                        long t0 = System.currentTimeMillis();
                        boolean ok = LocalCarController.execute(StockBridge.getAppContext(), carClean, carSeat);
                        long costMs = System.currentTimeMillis() - t0;
                        Log.i(TAG, "DIRECT_LOCAL_CAR_ACTION '" + carClean + "' ok=" + ok + " cost=" + costMs + "ms");
                        if (ok) {
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (turnId != sTurnSeq.get()) return;
                                    // Full local execution succeeded: speak brief confirmation and abort stock VR session cleanly
                                    speakAndContinue("好的，已为您" + carClean + "。", carContChat, false, turnId);
                                }
                            });
                        } else {
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (turnId != sTurnSeq.get()) return;
                                    // Hardware unavailable or safety-blocked (e.g. moving trunk): cleanly fall back to stock NLU
                                    // without re-running LocalCarController and without blocking stock safety TTS or VR_IDLE.
                                    boolean suppressedStock = sSuppressedStockInTurn;
                                    sAiActiveForTurn = false;
                                    sHoldingVrIdle = false;
                                    if (fromCloudAsr || suppressedStock) {
                                        sInternalNluActiveUntilMs = Math.max(sInternalNluActiveUntilMs, System.currentTimeMillis() + 4500L);
                                        StockBridge.sendTextToNlu(clean);
                                    }
                                }
                            });
                        }
                    }
                });
                break;

            case DIRECT_MULTI_CAR_ACTION:
                final List<String> multiCmds = AiIntentArbiter.extractPureMultiCommands(clean);
                if (!multiCmds.isEmpty()) {
                    sAiActiveForTurn = true;
                    sHoldingVrIdle = true;
                    final String[] cmdsArr = multiCmds.toArray(new String[0]);
                    final StringBuilder joined = new StringBuilder();
                    for (String c : cmdsArr) {
                        if (joined.length() > 0) joined.append("、");
                        joined.append(c);
                    }
                    final boolean contChat = sContinuousChatMode;
                    dispatchSequentialNluCommands(cmdsArr, turnId, new DispatchCallback() {
                        @Override
                        public void onFinished(boolean usedStockNlu, int successCount) {
                            if (turnId != sTurnSeq.get()) return;
                            String spoken = (successCount > 0 || usedStockNlu)
                                    ? ("好的，已为您执行：" + joined + "。")
                                    : "抱歉，当前车辆状态暂不支持执行这些指令。";
                            speakAndContinue(spoken, contChat, usedStockNlu, turnId);
                        }
                    });
                }
                break;

            case OPEN_AI_CONFIG:
                sAiActiveForTurn = true;
                sHoldingVrIdle = false;
                AiConfigPanel.show(StockBridge.getAppContext());
                speakAndContinue("已为您打开小咔AI配置页，可以用手机扫码配置模型和唤醒词。", false, false, turnId);
                break;

            case ENTER_CONTINUOUS_CHAT:
                sContinuousChatMode = true;
                sAiActiveForTurn = true;
                sHoldingVrIdle = true;
                LlmClient.clearHistory();
                speakAndContinue("已进入智能连续对话模式，请说，想结束直接说退下。", true, false, turnId);
                break;

            case EXIT_CONTINUOUS_CHAT:
                sContinuousChatMode = false;
                sAiActiveForTurn = false;
                sHoldingVrIdle = false;
                sPendingNluFinishMs = 0L;
                sInternalNluDispatch = false;
                sInternalNluActiveUntilMs = 0L;
                LlmClient.clearHistory();
                StreamTtsPlayer.stop();
                StockBridge.showAiBubbleText("好的，有需要随时叫我。");
                final java.util.concurrent.atomic.AtomicBoolean closeGuard =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable doClose = new Runnable() {
                    @Override
                    public void run() {
                        if (closeGuard.compareAndSet(false, true) && turnId == sTurnSeq.get()) {
                            StockBridge.closeFlowWindow();
                        }
                    }
                };
                // Fail-safe close after 1200ms in case TTS is silent or slow
                MAIN.postDelayed(doClose, 1200L);
                StreamTtsPlayer.speak("好的，有需要随时叫我。", new Runnable() {
                    @Override
                    public void run() {
                        MAIN.postDelayed(doClose, 300L);
                    }
                });
                break;

            case LOCAL_SCENE_MACRO:
                String macro = AiIntentArbiter.findMatchingMacro(clean);
                if (macro != null) {
                    sAiActiveForTurn = true;
                    executeSceneMacro(macro, turnId);
                }
                break;

            case EAGER_LLM:
                if (cfg.isLlmReady() && StockBridge.isNetworkAvailable()) {
                    sAiActiveForTurn = true;
                    sHoldingVrIdle = true;
                    launchLlmTurn(clean, turnId);
                } else if (fromCloudAsr) {
                    dispatchSequentialNluCommands(new String[]{clean}, turnId);
                } else {
                    List<String> offlineCmds = AiIntentArbiter.extractActionableCommands(clean);
                    if (offlineCmds.size() >= 2) {
                        Log.i(TAG, "LLM offline/unready, but compound car commands detected -> offline dispatch " + offlineCmds.size() + " cmds");
                        dispatchSequentialNluCommands(offlineCmds.toArray(new String[0]), turnId);
                    } else {
                        Log.i(TAG, "LLM not ready/offline, allowing stock NLU fallback");
                    }
                }
                break;

            case ALLOW_STOCK_WITH_FALLBACK:
            default:
                if (fromCloudAsr) {
                    // Stock turn was held while Cloud ASR ran; now inject the corrected text into stock NLU!
                    dispatchSequentialNluCommands(new String[]{clean}, turnId);
                }
                break;
        }
    }

    /** Hook 4: called at top of XKPresenterManager.getSpeechMsg(Speech$VRmsg). */
    public static void onVrMsg(Object vrMsg) {
        if (StockBridge.isActionableStockDomain(vrMsg)) {
            sStockDomainHandled = true;
        }
    }

    /**
     * Hook 5: called from XKSystemLogic.handleReadTTSMsg(System$ReadTTS).
     * @param ttsType 0=NONE, 1=WAKEUP ("我在呢"), 2=COMMON
     * @return true to suppress stock TTS/bubble because AI Brain owns this turn.
     */
    public static boolean shouldInterceptStockTts(String display, String read, int ttsType) {
        // Never intercept wakeup greeting ("我在", "我在呢", "请说", etc.)
        if (isWakeupGreeting(display, read, ttsType)) {
            Log.i(TAG, "Allowing wakeup greeting ReadTTS: display='" + display + "', read='" + read + "', type=" + ttsType);
            return false;
        }
        if (sAiActiveForTurn || sInternalNluDispatch || System.currentTimeMillis() < sPendingNluFinishMs) {
            sSuppressedStockInTurn = true;
            Log.i(TAG, "Suppressing stock ReadTTS (AI/internal NLU owns turn): " + display);
            return true;
        }
        AiConfig cfg = AiConfig.get();
        if (!cfg.enabled || !cfg.isLlmReady() || !StockBridge.isNetworkAvailable()) {
            return false;
        }
        long ageMs = System.currentTimeMillis() - sLastFinalAsrMs;
        boolean recentAsr = !TextUtils.isEmpty(sLastFinalAsr) && ageMs < 6000L;
        if (!recentAsr) {
            return false;
        }
        boolean refusal = AiIntentArbiter.isStockRefusalPhrase(display)
                || AiIntentArbiter.isStockRefusalPhrase(read);
        if (!sStockDomainHandled || refusal) {
            Log.i(TAG, "Intercepting stock fallback ReadTTS ('" + display
                    + "') -> escalating ASR '" + sLastFinalAsr + "' to LLM");
            sAiActiveForTurn = true;
            sHoldingVrIdle = true;
            launchLlmTurn(sLastFinalAsr, sTurnSeq.incrementAndGet());
            return true;
        }
        return false;
    }

    public static boolean isWakeupGreeting(String display, String read, int ttsType) {
        if (ttsType == 1) return true;
        if (!TextUtils.isEmpty(display)) {
            String d = display.trim();
            if (d.equals("我在") || d.equals("我在呢") || d.equals("在呢") || d.equals("请说")
                    || d.equals("来了") || d.equals("我在听") || d.equals("嗯哼")
                    || d.equals("您好") || d.equals("你好") || d.equals("请吩咐") || d.equals("您请说")
                    || d.startsWith("我在") || d.startsWith("在呢") || d.contains("我在，请说")) {
                return true;
            }
        }
        if (!TextUtils.isEmpty(read)) {
            String r = read.trim();
            if (r.equals("我在") || r.equals("我在呢") || r.equals("在呢") || r.equals("请说")
                    || r.equals("来了") || r.equals("我在听") || r.equals("嗯哼")
                    || r.equals("您好") || r.equals("你好") || r.equals("请吩咐") || r.equals("您请说")
                    || r.startsWith("我在") || r.startsWith("在呢") || r.contains("我在，请说")) {
                return true;
            }
        }
        return false;
    }

    /** Called by StockBridge when a media fallback actually dispatches sendTextToNlu(). */
    public static void markInternalNluUsed() {
        long now = System.currentTimeMillis();
        sInternalNluDispatch = true;
        sInternalNluActiveUntilMs = Math.max(sInternalNluActiveUntilMs, now + 4500L);
        sPendingNluFinishMs = Math.max(sPendingNluFinishMs, now + 2600L);
    }

    /** Hook 4 helper: check if stock PresenterManager should suppress speech dispatch during AI turns. */
    public static boolean shouldSuppressStockSpeechMsg(Object vrMsg) {
        // CRITICAL: On 820A, ALL SYSTEM messages (wakeup, ASR, ReadTTS, VRState) flow through
        // XKPresenterManager.getSpeechMsg(). Never suppress hasSystem() here — Hooks 2/3/5/6/11 handle them.
        if (StockBridge.isSystemVrMsg(vrMsg)) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now < sInternalNluActiveUntilMs) {
            Log.i(TAG, "Permitting stock XKPresenterManager.getSpeechMsg during active internal NLU window (remaining "
                    + (sInternalNluActiveUntilMs - now) + "ms)");
            onVrMsg(vrMsg);
            return false;
        }
        if (sAiActiveForTurn && !sInternalNluDispatch) {
            sSuppressedStockInTurn = true;
            Log.i(TAG, "Suppressing stock XKPresenterManager.getSpeechMsg dispatch during active AI turn");
            return true;
        }
        // AI turn is not active -> this is a stock domain turn, record domain handled!
        onVrMsg(vrMsg);
        return false;
    }

    /** Hook 6: called from XKSystemLogic.handleVrStateChange(InfoVRstate). state 0 = VR_IDLE. */
    public static boolean shouldHoldVrIdle(int state) {
        if (state == 0 && sHoldingVrIdle) {
            sSuppressedStockInTurn = true;
            Log.d(TAG, "Holding VR_IDLE while AI Brain is active");
            return true;
        }
        return false;
    }

    private static void launchLlmTurn(final String userText, final int turnId) {
        final int seat = sLastMicPosition;
        StockBridge.stopStockTts();
        StockBridge.showAiBubbleText("思考中...");

        LLM_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                if (turnId != sTurnSeq.get()) return;
                LlmClient.chatStream(userText, seat, new LlmClient.CancelCheck() {
                    @Override
                    public boolean isCancelled() {
                        return turnId != sTurnSeq.get();
                    }
                }, new LlmClient.Callback() {
                    @Override
                    public void onPartialText(String fullSoFar) {
                        if (turnId != sTurnSeq.get()) return;
                        // Both 820A and E03 XKFlowWindowManager append a new RecyclerView item per BaseEvent;
                        // avoid duplicate streaming bubbles by rendering "思考中..." once and final reply in onComplete.
                    }

                    @Override
                    public void onComplete(String finalReply, List<LlmClient.ToolCall> toolCalls) {
                        if (turnId != sTurnSeq.get()) return;
                        if (toolCalls == null) {
                            toolCalls = new ArrayList<>();
                        }
                        // 1. Extract embedded tool calls from text response if any
                        List<LlmClient.ToolCall> embedded = extractEmbeddedToolCalls(finalReply);
                        if (!embedded.isEmpty()) {
                            toolCalls.addAll(embedded);
                        }

                        // 2. Parse tool calls into immediate actions (amap_navigate) + batched car/media commands
                        final List<String> batchedCmds = new ArrayList<>();
                        String toolSummary = collectToolCalls(toolCalls, batchedCmds);

                        // 3. Fallback: If no tool call executed, extract concrete actionable car/media/navi commands
                        if (TextUtils.isEmpty(toolSummary) && batchedCmds.isEmpty()) {
                            List<String> actionableCmds = AiIntentArbiter.extractActionableCommands(userText);
                            if (!actionableCmds.isEmpty()) {
                                Log.i(TAG, "LLM returned no valid tool call, fallback extractor found "
                                        + actionableCmds.size() + " actionable command(s) -> dispatching!");
                                batchedCmds.addAll(actionableCmds);
                                StringBuilder joined = new StringBuilder();
                                for (String c : actionableCmds) {
                                    if (joined.length() > 0) joined.append("、");
                                    joined.append(AiIntentArbiter.cleanCommand(c));
                                }
                                toolSummary = "好的，已为您执行：" + joined + "。";
                            }
                        }

                        // 4. Sanitize and resolve spoken response
                        final String cleanReply = sanitizeLlmReply(finalReply);
                        final String finalToolSummary = toolSummary;
                        final boolean shouldContinue = sContinuousChatMode;

                        if (!batchedCmds.isEmpty()) {
                            dispatchSequentialNluCommands(batchedCmds.toArray(new String[0]), turnId, new DispatchCallback() {
                                @Override
                                public void onFinished(boolean usedStockNlu, int successCount) {
                                    if (turnId != sTurnSeq.get()) return;
                                    String spoken;
                                    if (successCount > 0 || usedStockNlu) {
                                        if (TextUtils.isEmpty(cleanReply) || isRefusalOrStrayReply(cleanReply)
                                                || hasLeakedToolArtifacts(cleanReply)) {
                                            spoken = !TextUtils.isEmpty(finalToolSummary) ? finalToolSummary : "好的，已为您执行。";
                                        } else {
                                            spoken = cleanReply;
                                        }
                                    } else {
                                        spoken = "抱歉，当前车辆状态暂不支持执行这些指令。";
                                    }
                                    speakAndContinue(spoken, shouldContinue, usedStockNlu, turnId);
                                }
                            });
                            return;
                        }

                        String spoken;
                        boolean executedAction = !TextUtils.isEmpty(finalToolSummary);
                        if (executedAction) {
                            if (TextUtils.isEmpty(cleanReply) || isRefusalOrStrayReply(cleanReply)
                                    || hasLeakedToolArtifacts(cleanReply)) {
                                spoken = finalToolSummary;
                            } else {
                                spoken = cleanReply;
                            }
                        } else if (!TextUtils.isEmpty(cleanReply)) {
                            spoken = cleanReply;
                        } else {
                            // Never falsely claim "已为您处理完成" when neither tool nor text succeeded
                            spoken = "抱歉，刚刚没有成功执行指令，请再说一次。";
                        }
                        speakAndContinue(spoken, shouldContinue, false, turnId);
                    }

                    @Override
                    public void onError(String reason) {
                        if (turnId != sTurnSeq.get()) return;
                        Log.w(TAG, "LLM error: " + reason);
                        sHoldingVrIdle = false;
                        sAiActiveForTurn = false;
                        String msg = "网络开小差了，请稍后再试。";
                        StockBridge.showAiBubbleText(msg);
                        StreamTtsPlayer.speak(msg, new Runnable() {
                            @Override
                            public void run() {
                                if (turnId == sTurnSeq.get()) {
                                    StockBridge.closeFlowWindow();
                                }
                            }
                        });
                    }
                });
            }
        });
    }

    private static boolean isRefusalOrStrayReply(String text) {
        if (TextUtils.isEmpty(text)) return true;
        String t = text.trim();
        return t.contains("抱歉") || t.contains("无法控制") || t.contains("我是一个语言模型")
                || t.contains("无法直接操作") || t.contains("不能操作") || t.contains("没有权限")
                || t.contains("作为一个人工智能") || t.contains("作为一个AI") || t.length() < 3;
    }

    private static List<LlmClient.ToolCall> extractEmbeddedToolCalls(String text) {
        List<LlmClient.ToolCall> list = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return list;
        Matcher m1 = Pattern.compile("(?s)<tool_call>(.*?)</tool_call>").matcher(text);
        while (m1.find()) {
            tryParseToolCall(m1.group(1).trim(), list);
        }
        Matcher m2 = Pattern.compile("(?s)```(?:json)?\\s*(\\{.*?\\})\\s*```").matcher(text);
        while (m2.find()) {
            tryParseToolCall(m2.group(1).trim(), list);
        }
        if (list.isEmpty() && text.contains("exec_car_commands")) {
            Matcher m3 = Pattern.compile("(?s)(\\{\\s*\"name\"\\s*:\\s*\"exec_car_commands\"\\s*,.*?\\})").matcher(text);
            while (m3.find()) {
                tryParseToolCall(m3.group(1).trim(), list);
            }
        }
        return list;
    }

    private static void tryParseToolCall(String jsonStr, List<LlmClient.ToolCall> out) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            String name = obj.optString("name", "");
            if (TextUtils.isEmpty(name)) {
                JSONObject fn = obj.optJSONObject("function");
                if (fn != null) {
                    name = fn.optString("name", "");
                    obj = fn;
                }
            }
            if (!TextUtils.isEmpty(name)) {
                LlmClient.ToolCall tc = new LlmClient.ToolCall();
                tc.name = name;
                Object args = obj.opt("arguments");
                if (args instanceof JSONObject) {
                    tc.argumentsJson = args.toString();
                } else if (args instanceof String) {
                    tc.argumentsJson = (String) args;
                } else {
                    tc.argumentsJson = obj.toString();
                }
                out.add(tc);
            }
        } catch (Throwable ignored) {}
    }

    private static String safeOptString(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        String val = obj.optString(key, "");
        return "null".equals(val) ? "" : val;
    }

    private static String collectToolCalls(List<LlmClient.ToolCall> calls, List<String> batchedNluCmds) {
        if (calls == null || calls.isEmpty()) return "";
        StringBuilder summary = new StringBuilder();
        for (LlmClient.ToolCall tc : calls) {
            if (tc == null || TextUtils.isEmpty(tc.name)) continue;
            try {
                String rawArgs = tc.argumentsJson == null ? "" : tc.argumentsJson.trim();
                JSONObject args = null;
                JSONArray directArr = null;
                if (rawArgs.startsWith("[")) {
                    try {
                        directArr = new JSONArray(rawArgs);
                    } catch (Throwable ignored) {}
                } else if (!rawArgs.isEmpty()) {
                    try {
                        args = new JSONObject(rawArgs);
                    } catch (Throwable ignored) {}
                }
                if (args == null) args = new JSONObject();

                if ("exec_car_commands".equals(tc.name)) {
                    List<String> cmdList = new ArrayList<>();
                    if (directArr != null) {
                        for (int i = 0; i < directArr.length(); i++) {
                            if (directArr.isNull(i)) continue;
                            String c = directArr.optString(i, "").trim();
                            if (!TextUtils.isEmpty(c) && !"null".equals(c)) cmdList.add(c);
                        }
                    } else {
                        JSONArray arr = args.optJSONArray("commands");
                        if (arr == null) arr = args.optJSONArray("actions");
                        if (arr == null) arr = args.optJSONArray("cmds");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                if (arr.isNull(i)) continue;
                                String c = arr.optString(i, "").trim();
                                if (!TextUtils.isEmpty(c) && !"null".equals(c)) cmdList.add(c);
                            }
                        } else {
                            String single = safeOptString(args, "commands");
                            if (TextUtils.isEmpty(single)) single = safeOptString(args, "command");
                            if (TextUtils.isEmpty(single)) single = safeOptString(args, "action");
                            if (!TextUtils.isEmpty(single)) {
                                List<String> extracted = AiIntentArbiter.extractSequentialCommands(single);
                                if (!extracted.isEmpty()) {
                                    cmdList.addAll(extracted);
                                } else {
                                    cmdList.add(single);
                                }
                            }
                        }
                    }

                    if (!cmdList.isEmpty()) {
                        batchedNluCmds.addAll(cmdList);
                        StringBuilder joined = new StringBuilder();
                        for (String c : cmdList) {
                            String cl = AiIntentArbiter.cleanCommand(c);
                            if (TextUtils.isEmpty(cl)) continue;
                            if (joined.length() > 0) joined.append("、");
                            joined.append(cl);
                        }
                        if (joined.length() > 0) {
                            summary.append("好的，已为您执行：").append(joined).append("。");
                        } else {
                            summary.append("好的，已为您执行。");
                        }
                    }
                } else if ("amap_navigate".equals(tc.name)) {
                    String poi = safeOptString(args, "poi");
                    if (TextUtils.isEmpty(poi)) poi = safeOptString(args, "poi_name");
                    if (!TextUtils.isEmpty(poi)) {
                        StockBridge.sendAmapNavigate(poi, 0.0, 0.0);
                        summary.append("正在为您导航到").append(poi).append("。");
                    }
                } else if ("run_scene_macro".equals(tc.name)) {
                    String scene = safeOptString(args, "scene_name");
                    String[] cmds = AiConfig.get().sceneMacros.get(scene);
                    if (cmds != null && cmds.length > 0) {
                        for (String c : cmds) {
                            if (!TextUtils.isEmpty(c)) batchedNluCmds.add(c);
                        }
                        summary.append("已为您开启").append(scene).append("。");
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Tool execution failed for " + tc.name + ": " + t.getMessage());
            }
        }
        return summary.toString();
    }

    private static boolean hasLeakedToolArtifacts(String text) {
        if (TextUtils.isEmpty(text)) return false;
        return text.contains("{") || text.contains("}") || text.contains("[") || text.contains("]")
                || text.contains("tool_call") || text.contains("exec_car_commands")
                || text.contains("amap_navigate") || text.contains("run_scene_macro");
    }

    /** Strip leaked tool_call / think XML tags and stray JSON punctuation from models like Qwen2.5. */
    private static String sanitizeLlmReply(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String s = raw;
        s = s.replaceAll("(?s)<tool_call>.*?</tool_call>", "");
        s = s.replaceAll("(?s)<think>.*?</think>", "");
        s = s.replaceAll("(?s)```(?:json)?.*?```", "");
        s = s.replaceAll("</?tool_call>", "");
        s = s.replaceAll("</?think>", "");
        // Strip dangling braces/brackets/quotes leaked on line boundaries by Qwen2.5-7B
        s = s.replaceAll("(?m)^\\s*[\\{\\}\\[\\],]+\\s*$", "");
        s = s.replaceAll("[\\{\\}\\[\\]]+$", "");
        s = s.trim();
        // If only stray JSON brackets/punctuation remain (e.g. "}" or "}]"), treat as empty
        if (s.replaceAll("[\\s\\{\\}\\[\\],:;\"']+", "").isEmpty()) {
            return "";
        }
        return s;
    }

    private interface DispatchCallback {
        void onFinished(boolean usedStockNlu, int successCount);
    }

    private static void executeSceneMacro(final String macroName, final int turnId) {
        String[] cmds = AiConfig.get().sceneMacros.get(macroName);
        if (cmds == null || cmds.length == 0) return;
        sHoldingVrIdle = true;
        dispatchSequentialNluCommands(cmds, turnId, new DispatchCallback() {
            @Override
            public void onFinished(boolean usedStockNlu, int successCount) {
                if (turnId != sTurnSeq.get()) return;
                speakAndContinue("已为您开启" + macroName + "。", false, usedStockNlu, turnId);
            }
        });
    }

    private static void dispatchSequentialNluCommands(final String[] cmds, final int turnId) {
        dispatchSequentialNluCommands(cmds, turnId, null);
    }

    private static void dispatchSequentialNluCommands(final String[] cmds, final int turnId, final DispatchCallback cb) {
        if (cmds == null || cmds.length == 0) {
            if (cb != null) MAIN.post(new Runnable() { @Override public void run() { cb.onFinished(false, 0); } });
            return;
        }
        java.util.LinkedHashSet<String> dedup = new java.util.LinkedHashSet<>();
        for (String rawCmd : cmds) {
            if (TextUtils.isEmpty(rawCmd)) continue;
            String c = AiIntentArbiter.cleanCommand(rawCmd);
            if (!TextUtils.isEmpty(c)) dedup.add(c);
        }
        if (dedup.isEmpty()) {
            if (cb != null) MAIN.post(new Runnable() { @Override public void run() { cb.onFinished(false, 0); } });
            return;
        }
        final List<String> cleaned = new ArrayList<>(dedup);
        final int seat = sLastMicPosition;
        Log.i(TAG, "Starting sequential dispatch for " + cleaned.size()
                + " deduplicated command(s), turn=" + turnId);

        // Execute on CAR_EXEC so internal Thread.sleep(500L) in BaseACV2Control / VehicleV2Manager never blocks UI.
        // Only open sInternalNluActiveUntilMs / sInternalNluDispatch when a command ACTUALLY falls back to sendTextToNlu,
        // preventing stock OneCloud NLU for the original utterance from executing a duplicate command!
        CAR_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                boolean usedStockNlu = false;
                int successCount = 0;
                for (int i = 0; i < cleaned.size(); i++) {
                    if (turnId != sTurnSeq.get()) {
                        Log.i(TAG, "Stopping stale sequential dispatch at idx=" + i + " from turn=" + turnId);
                        return;
                    }
                    final String cmd = cleaned.get(i);
                    Log.i(TAG, "Dispatching sequential command [" + cmd + "] (" + (i + 1) + "/" + cleaned.size() + ")");

                    boolean handledLocally = StockBridge.handleMediaCommand(cmd, false)
                            || LocalCarController.execute(StockBridge.getAppContext(), cmd, seat);
                    if (handledLocally) {
                        successCount++;
                        if (i + 1 < cleaned.size()) {
                            try { Thread.sleep(180L); } catch (InterruptedException ignored) { return; }
                        }
                    } else {
                        usedStockNlu = true;
                        long now = System.currentTimeMillis();
                        sInternalNluDispatch = true;
                        sInternalNluActiveUntilMs = Math.max(sInternalNluActiveUntilMs, now + 4500L);
                        sPendingNluFinishMs = Math.max(sPendingNluFinishMs, now + 2600L);
                        if (StockBridge.sendTextToNlu(cmd)) {
                            successCount++;
                        }
                        if (i + 1 < cleaned.size()) {
                            try { Thread.sleep(2200L); } catch (InterruptedException ignored) { return; }
                        }
                    }
                }

                final boolean finalUsedNlu = usedStockNlu;
                final int finalSuccess = successCount;
                if (finalUsedNlu) {
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (turnId == sTurnSeq.get()) {
                                sInternalNluDispatch = false;
                                Log.i(TAG, "Sequential NLU dispatch completed (turn=" + turnId + ")");
                            }
                        }
                    }, 2200L);
                } else {
                    Log.i(TAG, "Sequential local dispatch completed (turn=" + turnId + ", count=" + finalSuccess + ")");
                }

                if (cb != null) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (turnId == sTurnSeq.get()) {
                                cb.onFinished(finalUsedNlu, finalSuccess);
                            }
                        }
                    });
                }
            }
        });
    }

    private static void speakAndContinue(
            final String text, final boolean continueListening, final boolean preserveNluSession, final int myTurn) {
        StockBridge.showAiBubbleText(text);
        final java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable onTtsFinished = new Runnable() {
            @Override
            public void run() {
                if (!finished.compareAndSet(false, true)) return;
                if (myTurn != sTurnSeq.get()) return;
                if (continueListening && AiConfig.get().continuousDialogSec > 0) {
                    long waitNluMs = Math.max(300L, sPendingNluFinishMs - System.currentTimeMillis());
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (myTurn != sTurnSeq.get()) return;
                            long stillNeed = sPendingNluFinishMs - System.currentTimeMillis();
                            if (stillNeed > 100L) {
                                MAIN.postDelayed(this, stillNeed);
                                return;
                            }
                            sAiActiveForTurn = false;
                            sHoldingVrIdle = false;
                            StockBridge.startListening();
                        }
                    }, waitNluMs);
                } else {
                    long remainNluMs = sPendingNluFinishMs - System.currentTimeMillis();
                    long closeDelayMs = Math.max(800L, remainNluMs);
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (myTurn != sTurnSeq.get()) return;
                            long stillNeed = sPendingNluFinishMs - System.currentTimeMillis();
                            if (stillNeed > 100L) {
                                MAIN.postDelayed(this, stillNeed);
                                return;
                            }
                            boolean keepNlu = preserveNluSession || sInternalNluDispatch;
                            sAiActiveForTurn = false;
                            sHoldingVrIdle = false;
                            if (keepNlu) {
                                // Only dismiss the floating UI without calling sendAbortVrMsg / abortVrEngine,
                                // so stock NLU commands dispatched in this turn are never cancelled mid-flight.
                                StockBridge.dismissFlowWindowOnly();
                            } else {
                                // Cleanly abort stock VR session so Native vrService never hangs and emits "操作超时"
                                StockBridge.closeFlowWindow();
                            }
                        }
                    }, closeDelayMs);
                }
            }
        };

        // Fail-safe for non-continuous dialogs: wait for both estimated TTS duration and sequential NLU dispatch
        if (!continueListening) {
            long estTtsMs = Math.max(4000L, (text == null ? 0 : text.length()) * 260L + 2000L);
            long minWaitMs = Math.max(estTtsMs, (sPendingNluFinishMs - System.currentTimeMillis()) + 1500L);
            MAIN.postDelayed(onTtsFinished, minWaitMs);
        }

        StreamTtsPlayer.speak(text, onTtsFinished);
    }

    /**
     * Broadcast control interface for testing, hot-reloading, and desktop integration:
     *   adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op reload
     *   adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op wuw --es word 贾维斯
     *   adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op ask --es text "有点冷帮我调暖顺便开座椅加热"
     *   adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op status
     */
    private static void registerControlReceiver(Context ctx) {
        try {
            IntentFilter filter = new IntentFilter(ACTION_AI_CMD);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String op = intent.getStringExtra("op");
                    if ("reload".equals(op)) {
                        AiConfig.reload();
                    } else if ("ui".equals(op)) {
                        AiConfigPanel.show(StockBridge.getAppContext(), intent.getStringExtra("theme"));
                    } else if ("ui_close".equals(op)) {
                        AiConfigPanel.dismiss();
                    } else if ("wuw".equals(op)) {
                        String word = intent.getStringExtra("word");
                        if (!TextUtils.isEmpty(word)) {
                            StockBridge.applyCustomWakeupWord(word);
                        }
                    } else if ("wakeup".equals(op)) {
                        String word = intent.getStringExtra("word");
                        int seat = intent.getIntExtra("seat", 1);
                        if (TextUtils.isEmpty(word)) word = "你好领克";
                        sLastMicPosition = seat;
                        onVrWakeupStarted();
                        onWakeup(word, seat);
                        StockBridge.openFlowWindow();
                        StockBridge.showAiBubbleText("我在呢");
                        StreamTtsPlayer.speak("我在呢", null);
                    } else if ("ask".equals(op)) {
                        final String text = intent.getStringExtra("text");
                        int seat = intent.getIntExtra("seat", 1);
                        if (!TextUtils.isEmpty(text)) {
                            sLastMicPosition = seat;
                            StockBridge.openFlowWindow();
                            if (!StockBridge.isE03()) {
                                // 820A XKFlowWindowManager requires at least 1 TTS item in adapter before ASR item.
                                // Only seed "我在呢" once per open session (or after 15s idle) so back-to-back op=ask
                                // tests don't spam "我在呢" bubbles underneath every command in flow-db.
                                long now = android.os.SystemClock.elapsedRealtime();
                                boolean needSeed = (s820aAskFlowSeededAtMs == 0L) || (now - s820aAskFlowSeededAtMs) > 15000L;
                                s820aAskFlowSeededAtMs = now;
                                if (needSeed) {
                                    MAIN.postDelayed(new Runnable() {
                                        @Override
                                        public void run() {
                                            StockBridge.showAiBubbleText("我在呢");
                                        }
                                    }, 120L);
                                }
                                MAIN.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        StockBridge.showAsrBubbleText(text);
                                        onAsrText(text, 2);
                                    }
                                }, needSeed ? 260L : 80L);
                            } else {
                                StockBridge.showAsrBubbleText(text);
                                onAsrText(text, 2);
                            }
                        }
                    } else if ("asr_test".equals(op)) {
                        // Synthetic 0.5s 16kHz PCM upload test for Cloud ASR end-to-end verification
                        byte[] pcm = new byte[16000];
                        for (int i = 0; i < pcm.length; i += 2) {
                            short sample = (short) (Math.sin(i * 0.05) * 4000);
                            pcm[i] = (byte) (sample & 0xFF);
                            pcm[i + 1] = (byte) ((sample >>> 8) & 0xFF);
                        }
                        CloudAsrClient.transcribePcmAsync(pcm, "原厂兜底文本", new CloudAsrClient.Callback() {
                            @Override
                            public void onResult(final String transcript, final boolean fromCloud) {
                                MAIN.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        Log.i(TAG, "ASR_TEST result='" + transcript + "' fromCloud=" + fromCloud);
                                        if (!TextUtils.isEmpty(transcript)) {
                                            handleResolvedAsr(transcript, fromCloud, sTurnSeq.incrementAndGet());
                                        }
                                    }
                                });
                            }
                        });
                    } else if ("status".equals(op)) {
                        AiConfig c = AiConfig.get();
                        Log.i(TAG, "STATUS enabled=" + c.enabled
                                + " llmReady=" + c.isLlmReady()
                                + " asrReady=" + c.isCloudAsrReady()
                                + " model=" + c.model
                                + " asrMode=" + c.asrMode
                                + " ttsMode=" + c.ttsMode
                                + " continuous=" + sContinuousChatMode
                                + " lastWuw=" + sLastWuwWord
                                + " lastAsr=" + sLastFinalAsr);
                    }
                }
            }, filter);
            Log.i(TAG, "Registered control receiver: " + ACTION_AI_CMD);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register control receiver: " + t.getMessage());
        }
    }
}
