package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local hardware vehicle controller for Lynk & Co 820A.
 * MUST be invoked on a background executor (CAR_EXEC), never on the main thread, because
 * stock BaseACV2Control / VehicleV2Manager methods contain internal Thread.sleep(500L) waits.
 *
 * All enum constants and safety checks are verified against decompiled stock AIXiaokaGUI:
 * - Blower level: converted via getBlowingLevelByFanSpeed / getFanSpeedByBlowingLevel
 * - Sunroof / Sunshade: enum 1 (open), 553844994 (half / 0x21030102), 0 (close)
 * - Windows: percentage 0 / 15 / 50 / 100
 * - Loop mode & front defrost: require isACOn() == true (ensureAcOn) + idempotent state check
 * - Trunk / rear door: strictly guarded by isSpeedZero()
 * - AirClean & Fragrance: delegated to stock NLU (stock BaseACV2Control.setAirClean(false) bug & stub fragrance)
 *
 * On E03 (or if any hardware API is unavailable / returns false), cleanly returns false
 * so callers fall back to stock NLU.
 */
public final class LocalCarController {
    private static final String TAG = "XiaokaAI.LocalCar";

    private static final int LOOP_MODE_IN = 0x10030101;
    private static final int LOOP_MODE_OUT = 0x10030102;
    private static final int SEAT_HEAT_L1 = 0x10050201;
    private static final int SEAT_HEAT_L2 = 0x10050202;
    private static final int SEAT_HEAT_L3 = 0x10050203;
    private static final int SEAT_VENT_L1 = 0x10050101;
    private static final int SEAT_VENT_L2 = 0x10050102;
    private static final int SEAT_VENT_L3 = 0x10050103;

    // Stock XKVehicleV2Logic enum values for controlDormer / controlDormerCurtains
    private static final int DORMER_CLOSE = 0;
    private static final int DORMER_OPEN = 1;
    private static final int DORMER_HALF = 553844994; // 0x21030102

    private static final Pattern CLOSE_VERB = Pattern.compile(
            "(关闭|关上|关掉|关了|停掉|停止|取消|^关|升起|升上|升起来)");
    private static final Pattern OPEN_VERB = Pattern.compile(
            "(打开|开启|启动|开一下|^开|降下|降下来|放下)");
    private static final Pattern NEGATION_PATTERN = Pattern.compile(
            ".*(?:不要|别|不想|不用|没必要|千万别).*");
    private static final Pattern AC_SUBFEATURE_EXCLUSION = Pattern.compile(
            ".*(?:香氛|净化|制热|暖风|吹脚|吹脸|扫风|后排|度).*");
    private static final Pattern BLOWER_LEVEL_PATTERN = Pattern.compile(
            "([1-9]|[一二三四五六七八九])\\s*档");

    /** Warm up stock Car.create() async bindings on 820A startup so first voice command never sees mCarFunction == null. */
    public static void warmup(Context ctx) {
        if (ctx == null || StockBridge.isE03()) return;
        try {
            getAcControl(ctx);
            getVehicleMgr(ctx);
            Log.i(TAG, "LocalCarController warmed up BaseACV2Control & VehicleV2Manager");
        } catch (Throwable t) {
            Log.w(TAG, "LocalCarController warmup failed: " + t.getMessage());
        }
    }

    /**
     * Fast (< 1ms) check whether a single unambiguous utterance is handled by 820A local hardware control.
     * Shares exact parsers with execute() to prevent canHandle==true / execute==false mismatches.
     */
    public static boolean canHandle(String rawCmd) {
        if (TextUtils.isEmpty(rawCmd) || StockBridge.isE03()) {
            return false;
        }
        String whole = rawCmd.trim();
        if (whole.length() < 2 || whole.length() > 20) return false;
        if (whole.contains("，") || whole.contains(",") || whole.contains("、")
                || whole.contains("和") || whole.contains("跟")) {
            return false;
        }
        if (NEGATION_PATTERN.matcher(whole).matches()) return false;
        if (AiIntentArbiter.isQuestionOrFuzzy(whole)) return false;

        String cmd = AiIntentArbiter.cleanCommand(whole);
        if (TextUtils.isEmpty(cmd)) return false;
        if (AiIntentArbiter.isAcTempCommand(cmd)) return true;

        boolean isClose = CLOSE_VERB.matcher(cmd).find();
        boolean isOpen = !isClose && OPEN_VERB.matcher(cmd).find();

        if (isSeatHeatingCmd(cmd)) {
            return resolveSeatLevelVal(cmd, true, isClose, isOpen) >= 0;
        }
        if (isSeatVentCmd(cmd)) {
            return resolveSeatLevelVal(cmd, false, isClose, isOpen) >= 0;
        }
        if (cmd.contains("方向盘加热") && (isOpen || isClose)) return true;
        if (isLoopModeActionCmd(cmd, isOpen, isClose)) return true;
        if ((cmd.contains("除霜") || cmd.contains("除雾")) && (isOpen || isClose)) return true;
        if ((cmd.contains("风量") || cmd.contains("风速")) && hasValidBlowerAction(cmd)) return true;
        if (isAcPowerCmd(cmd, isOpen, isClose)) return true;
        if (cmd.contains("遮阳帘") && resolveDormerEnum(cmd, isOpen, isClose) >= 0) return true;
        if (cmd.contains("天窗")) {
            if (cmd.contains("翘起") || cmd.contains("起翘")) return true;
            if (resolveDormerEnum(cmd, isOpen, isClose) >= 0) return true;
        }
        if ((cmd.contains("车窗") || cmd.contains("窗户") || cmd.contains("主驾窗") || cmd.contains("副驾窗"))
                && resolveWindowPercent(cmd, isOpen, isClose) >= 0) {
            return true;
        }
        if (cmd.contains("氛围灯") && (isOpen || isClose)) return true;
        if ((cmd.contains("HUD") || cmd.contains("hud") || cmd.contains("抬头显示")) && (isOpen || isClose)) return true;
        if (cmd.contains("雨刮") && (isOpen || isClose)) return true;
        if ((cmd.contains("后备箱") || cmd.contains("尾门")) && (isOpen || isClose)) return true;
        return false;
    }

    private static boolean isSeatHeatingCmd(String cmd) {
        return cmd.contains("座椅加热")
                || (cmd.contains("加热") && (cmd.contains("座椅") || cmd.contains("主驾") || cmd.contains("副驾"))
                    && !cmd.contains("方向盘"));
    }

    private static boolean isSeatVentCmd(String cmd) {
        return cmd.contains("座椅通风")
                || (cmd.contains("通风") && (cmd.contains("座椅") || cmd.contains("主驾") || cmd.contains("副驾")));
    }

    private static boolean isLoopModeActionCmd(String cmd, boolean isOpen, boolean isClose) {
        if (!cmd.contains("内循环") && !cmd.contains("外循环")) return false;
        return isOpen || isClose || cmd.contains("切换") || cmd.contains("切到") || cmd.contains("换成")
                || cmd.equals("内循环") || cmd.equals("外循环");
    }

    private static boolean isAcPowerCmd(String cmd, boolean isOpen, boolean isClose) {
        if (!isOpen && !isClose) return false;
        if (AC_SUBFEATURE_EXCLUSION.matcher(cmd).matches()) return false;
        return cmd.contains("空调") || cmd.contains("制冷")
                || cmd.equalsIgnoreCase("打开ac") || cmd.equalsIgnoreCase("关闭ac");
    }

    private static boolean hasValidBlowerAction(String cmd) {
        return cmd.contains("最大") || cmd.contains("最高") || cmd.contains("最小") || cmd.contains("最低")
                || BLOWER_LEVEL_PATTERN.matcher(cmd).find()
                || cmd.contains("调大") || cmd.contains("增大") || cmd.contains("加大")
                || cmd.contains("调高") || cmd.contains("大一点") || cmd.contains("高一点")
                || cmd.contains("调小") || cmd.contains("减小") || cmd.contains("调低")
                || cmd.contains("小一点") || cmd.contains("低一点");
    }

    /** Returns -1 when invalid/unrecognized, 0 for OFF, or SEAT_HEAT_L1..L3 / SEAT_VENT_L1..L3. */
    private static int resolveSeatLevelVal(String cmd, boolean isHeat, boolean isClose, boolean isOpen) {
        if (isClose) return 0;
        int level;
        if (cmd.contains("三档") || cmd.contains("3档") || cmd.contains("最高") || cmd.contains("最大")) {
            level = 3;
        } else if (cmd.contains("二档") || cmd.contains("两档") || cmd.contains("2档") || cmd.contains("中档")) {
            level = 2;
        } else if (cmd.contains("一档") || cmd.contains("1档") || cmd.contains("最低") || cmd.contains("最小")) {
            level = 1;
        } else if (isOpen && !cmd.contains("档")) {
            level = 1;
        } else {
            return -1;
        }
        if (isHeat) {
            return (level == 3) ? SEAT_HEAT_L3 : (level == 2 ? SEAT_HEAT_L2 : SEAT_HEAT_L1);
        }
        return (level == 3) ? SEAT_VENT_L3 : (level == 2 ? SEAT_VENT_L2 : SEAT_VENT_L1);
    }

    /**
     * Try to execute a single cleaned car-control command directly via 820A local hardware APIs.
     * Must be called on a background thread.
     * @return true ONLY when the local hardware call succeeded (or state already matched target); false to fall back to stock NLU.
     */
    public static boolean execute(Context ctx, String rawCmd, int micPosition) {
        if (ctx == null || TextUtils.isEmpty(rawCmd) || StockBridge.isE03()) {
            return false;
        }
        if (NEGATION_PATTERN.matcher(rawCmd).matches()) {
            return false;
        }
        String cmd = AiIntentArbiter.cleanCommand(rawCmd);
        if (TextUtils.isEmpty(cmd)) {
            return false;
        }

        // 1. AC temperature control (delegate to verified StockBridge.handleAcTempCommand)
        if (AiIntentArbiter.isAcTempCommand(cmd)) {
            return StockBridge.handleAcTempCommand(cmd, micPosition, false, null);
        }

        boolean isClose = CLOSE_VERB.matcher(cmd).find();
        boolean isOpen = !isClose && OPEN_VERB.matcher(cmd).find();

        // 2. Seat heating (座椅加热)
        if (isSeatHeatingCmd(cmd)) {
            return handleSeatHeatOrVent(ctx, cmd, micPosition, true, isClose, isOpen);
        }

        // 3. Seat ventilation (座椅通风)
        if (isSeatVentCmd(cmd)) {
            return handleSeatHeatOrVent(ctx, cmd, micPosition, false, isClose, isOpen);
        }

        // 4. Steering wheel heating (方向盘加热)
        if (cmd.contains("方向盘加热") && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "controlWheelHeatingOnOff", isOpen, cmd);
        }

        // 5. Loop mode (内循环 / 外循环)
        if (isLoopModeActionCmd(cmd, isOpen, isClose)) {
            boolean wantIn = cmd.contains("内循环");
            if (isClose) {
                wantIn = !wantIn;
            }
            return handleLoopMode(ctx, wantIn, cmd);
        }

        // 6. Front / Rear defrost (前除霜 / 后除霜 / 除雾)
        if (cmd.contains("除霜") || cmd.contains("除雾")) {
            if (isOpen || isClose) {
                return handleDefrost(ctx, cmd.contains("后"), isOpen, cmd);
            }
        }

        // 7. Blower / Fan speed (风量 / 风速)
        if (cmd.contains("风量") || cmd.contains("风速")) {
            return handleBlowerLevel(ctx, cmd);
        }

        // 8. AC / HVAC power & AUTO mode (打开空调 / 关闭空调 / 自动空调 / 压缩机)
        if (isAcPowerCmd(cmd, isOpen, isClose)) {
            return handleAcPower(ctx, cmd, isOpen);
        }

        // 9. Sunshade curtain (遮阳帘) — uses stock enum (0=close, 1=open, 553844994=half)
        if (cmd.contains("遮阳帘")) {
            int enumVal = resolveDormerEnum(cmd, isOpen, isClose);
            if (enumVal >= 0) {
                return invokeVehicleInt(ctx, "controlDormerCurtains", enumVal, cmd);
            }
        }

        // 10. Sunroof (天窗) — uses stock enum (0=close, 1=open, 553844994=half)
        if (cmd.contains("天窗")) {
            if (cmd.contains("翘起") || cmd.contains("起翘")) {
                return invokeVehicleBool(ctx, "controlTiltSunroofWindow", !isClose, cmd);
            }
            int enumVal = resolveDormerEnum(cmd, isOpen, isClose);
            if (enumVal >= 0) {
                return invokeVehicleInt(ctx, "controlDormer", enumVal, cmd);
            }
        }

        // 11. Windows (车窗 / 窗户) — uses percentage 0 / 15 / 50 / 100
        if (cmd.contains("车窗") || cmd.contains("窗户") || cmd.contains("主驾窗") || cmd.contains("副驾窗")) {
            int pct = resolveWindowPercent(cmd, isOpen, isClose);
            if (pct >= 0) {
                String method = resolveWindowMethod(cmd, micPosition);
                return invokeVehicleInt(ctx, method, pct, cmd);
            }
        }

        // 12. Atmosphere lamp / HUD / Wiper / Trunk (with speed==0 safety guard)
        if (cmd.contains("氛围灯") && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "setAtmosphereLampOn", isOpen, cmd);
        }
        if ((cmd.contains("HUD") || cmd.contains("hud") || cmd.contains("抬头显示")) && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "setHudOn", isOpen, cmd);
        }
        if (cmd.contains("雨刮") && (isOpen || isClose)) {
            String m = cmd.contains("后") ? "controlRearWiper" : "controlFrontWiper";
            return invokeVehicleBool(ctx, m, isOpen, cmd);
        }
        if ((cmd.contains("后备箱") || cmd.contains("尾门")) && (isOpen || isClose)) {
            return handleTrunkSafe(ctx, isOpen, cmd);
        }

        return false;
    }

    /** Ensure both HVAC and AC compressor are turned on (required by stock setLoopMode / switchFrontDefrost). */
    private static void ensureAcOn(Class<?> cls, Object ctrl) {
        try {
            if (!Boolean.TRUE.equals(cls.getMethod("isHvacOn").invoke(ctrl))) {
                cls.getMethod("openHvac").invoke(ctrl);
            }
        } catch (Throwable ignored) {}
        try {
            if (!Boolean.TRUE.equals(cls.getMethod("isACOn").invoke(ctrl))) {
                cls.getMethod("openAc").invoke(ctrl);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean handleAcPower(Context ctx, String cmd, boolean isOpen) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();

            if (cmd.contains("自动")) {
                boolean curAuto = Boolean.TRUE.equals(cls.getMethod("isAirConditionerAutoModeOn").invoke(ctrl));
                if (isOpen) {
                    if (curAuto) {
                        Log.i(TAG, "LocalCar AUTO AC already ON (idempotent)");
                        return true;
                    }
                    ensureAcOn(cls, ctrl);
                    boolean ok = Boolean.TRUE.equals(cls.getMethod("openAirConditionerAutoMode").invoke(ctrl));
                    Log.i(TAG, "LocalCar AC.openAirConditionerAutoMode() ok=" + ok);
                    return ok;
                } else {
                    if (!curAuto) {
                        Log.i(TAG, "LocalCar AUTO AC already OFF (idempotent)");
                        return true;
                    }
                    boolean ok = Boolean.TRUE.equals(cls.getMethod("closeAirConditionerAutoMode").invoke(ctrl));
                    Log.i(TAG, "LocalCar AC.closeAirConditionerAutoMode() ok=" + ok);
                    return ok;
                }
            }

            if (cmd.contains("压缩机") || cmd.equalsIgnoreCase("打开ac") || cmd.equalsIgnoreCase("关闭ac")) {
                boolean curAc = Boolean.TRUE.equals(cls.getMethod("isACOn").invoke(ctrl));
                if (isOpen == curAc) {
                    Log.i(TAG, "LocalCar AC compressor already " + (isOpen ? "ON" : "OFF") + " (idempotent)");
                    return true;
                }
                if (isOpen && !Boolean.TRUE.equals(cls.getMethod("isHvacOn").invoke(ctrl))) {
                    cls.getMethod("openHvac").invoke(ctrl);
                }
                boolean ok = Boolean.TRUE.equals(cls.getMethod(isOpen ? "openAc" : "closeAc").invoke(ctrl));
                Log.i(TAG, "LocalCar AC." + (isOpen ? "openAc" : "closeAc") + "() ok=" + ok);
                return ok;
            }

            // General "打开空调" / "关闭空调" — mirrors stock XKACV2Logic with idempotent check
            boolean curHvac = Boolean.TRUE.equals(cls.getMethod("isHvacOn").invoke(ctrl));
            if (isOpen) {
                boolean hvacOk = curHvac || Boolean.TRUE.equals(cls.getMethod("openHvac").invoke(ctrl));
                boolean acOk = true;
                try {
                    if (!Boolean.TRUE.equals(cls.getMethod("isACOn").invoke(ctrl))) {
                        acOk = Boolean.TRUE.equals(cls.getMethod("openAc").invoke(ctrl));
                    }
                } catch (Throwable ignored) {}
                boolean ok = hvacOk || acOk;
                Log.i(TAG, "LocalCar AC open (curHvac=" + curHvac + ", hvacOk=" + hvacOk + ", acOk=" + acOk + ")");
                return ok;
            } else {
                if (!curHvac) {
                    Log.i(TAG, "LocalCar HVAC already OFF (idempotent)");
                    return true;
                }
                // Only invoke closeAuto/closeAc when actually ON to avoid redundant 500ms stock sleeps
                try {
                    if (Boolean.TRUE.equals(cls.getMethod("isAirConditionerAutoModeOn").invoke(ctrl))) {
                        cls.getMethod("closeAirConditionerAutoMode").invoke(ctrl);
                    }
                } catch (Throwable ignored) {}
                try {
                    if (Boolean.TRUE.equals(cls.getMethod("isACOn").invoke(ctrl))) {
                        cls.getMethod("closeAc").invoke(ctrl);
                    }
                } catch (Throwable ignored) {}
                boolean ok = Boolean.TRUE.equals(cls.getMethod("closeHvac").invoke(ctrl));
                Log.i(TAG, "LocalCar AC.closeHvac() ok=" + ok);
                return ok;
            }
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleAcPower failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean handleLoopMode(Context ctx, boolean wantIn, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();

            boolean already = Boolean.TRUE.equals(
                    cls.getMethod(wantIn ? "isLoopInModeOn" : "isLoopOutModeOn").invoke(ctrl));
            if (already) {
                Log.i(TAG, "LocalCar loopMode already " + (wantIn ? "IN" : "OUT") + " (idempotent)");
                return true;
            }
            // Stock BaseACV2Control.setLoopMode requires isACOn() == true
            ensureAcOn(cls, ctrl);
            int mode = wantIn ? LOOP_MODE_IN : LOOP_MODE_OUT;
            boolean ok = Boolean.TRUE.equals(cls.getMethod("setLoopMode", int.class).invoke(ctrl, mode));
            Log.i(TAG, "LocalCar setLoopMode(" + (wantIn ? "IN" : "OUT") + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleLoopMode failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean handleDefrost(Context ctx, boolean isRear, boolean on, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();

            boolean cur = Boolean.TRUE.equals(
                    cls.getMethod(isRear ? "isRearDefrosting" : "isFrontDefrosting").invoke(ctrl));
            if (cur == on) {
                Log.i(TAG, "LocalCar " + (isRear ? "rear" : "front") + " defrost already " + on + " (idempotent)");
                return true;
            }
            if (!isRear && on) {
                // Stock BaseACV2Control.switchFrontDefrost(true) requires isACOn() == true
                ensureAcOn(cls, ctrl);
            }
            String method = isRear ? "switchRearDefrost" : "switchFrontDefrost";
            boolean ok = Boolean.TRUE.equals(cls.getMethod(method, boolean.class).invoke(ctrl, on));
            Log.i(TAG, "LocalCar AC." + method + "(" + on + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleDefrost failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean handleSeatHeatOrVent(
            Context ctx, String cmd, int micPosition, boolean isHeat, boolean isClose, boolean isOpen) {
        int levelVal = resolveSeatLevelVal(cmd, isHeat, isClose, isOpen);
        if (levelVal < 0) {
            return false;
        }

        String method;
        if (cmd.contains("所有") || cmd.contains("全部") || cmd.contains("全车") || cmd.contains("主副驾")) {
            method = isHeat ? "setAllSeatHeating" : "setAllSeatVentilation";
        } else if (cmd.contains("副驾") || cmd.contains("右边")) {
            method = isHeat ? "setPasSeatHeating" : "setPasSeatVentilation";
        } else if (cmd.contains("主驾") || cmd.contains("左边") || cmd.contains("驾驶位")) {
            method = isHeat ? "setDrvSeatHeating" : "setDrvSeatVentilation";
        } else {
            boolean isPas = (micPosition == 2);
            method = isHeat
                    ? (isPas ? "setPasSeatHeating" : "setDrvSeatHeating")
                    : (isPas ? "setPasSeatVentilation" : "setDrvSeatVentilation");
        }
        return invokeAcInt(ctx, method, levelVal, cmd);
    }

    /**
     * Stock BaseACV2Control.setBlowerLevel takes enum values (0x10020101..0x10020107), NOT 1..7.
     * Convert raw enum <-> 1..7 via getBlowingLevelByFanSpeed / getFanSpeedByBlowingLevel.
     */
    private static boolean handleBlowerLevel(Context ctx, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();

            int minEnum = invokeInt(cls, ctrl, "getMinBlowingLevel", 0x10020101);
            int maxEnum = invokeInt(cls, ctrl, "getMaxBlowingLevel", 0x10020107);
            int minLvl = invokeIntWithArg(cls, ctrl, "getBlowingLevelByFanSpeed", minEnum, 1);
            int maxLvl = invokeIntWithArg(cls, ctrl, "getBlowingLevelByFanSpeed", maxEnum, 7);
            if (minLvl <= 0 || minLvl > 10) minLvl = 1;
            if (maxLvl < minLvl || maxLvl > 12) maxLvl = 7;

            int targetLvl = -1;
            if (cmd.contains("最大") || cmd.contains("最高")) {
                targetLvl = maxLvl;
            } else if (cmd.contains("最小") || cmd.contains("最低")) {
                targetLvl = minLvl;
            } else {
                Matcher m = BLOWER_LEVEL_PATTERN.matcher(cmd);
                if (m.find()) {
                    targetLvl = parseSmallDigit(m.group(1));
                } else if (cmd.contains("调大") || cmd.contains("增大") || cmd.contains("加大")
                        || cmd.contains("调高") || cmd.contains("大一点") || cmd.contains("高一点")) {
                    int curEnum = invokeInt(cls, ctrl, "getBlowingLevel", minEnum);
                    int curLvl = invokeIntWithArg(cls, ctrl, "getBlowingLevelByFanSpeed", curEnum, 3);
                    if (curLvl < minLvl || curLvl > maxLvl) curLvl = 3;
                    targetLvl = Math.min(maxLvl, curLvl + 2);
                } else if (cmd.contains("调小") || cmd.contains("减小") || cmd.contains("调低")
                        || cmd.contains("小一点") || cmd.contains("低一点")) {
                    int curEnum = invokeInt(cls, ctrl, "getBlowingLevel", minEnum);
                    int curLvl = invokeIntWithArg(cls, ctrl, "getBlowingLevelByFanSpeed", curEnum, 3);
                    if (curLvl < minLvl || curLvl > maxLvl) curLvl = 3;
                    targetLvl = Math.max(minLvl, curLvl - 2);
                }
            }
            if (targetLvl < 0) return false;
            if (targetLvl < minLvl) targetLvl = minLvl;
            if (targetLvl > maxLvl) targetLvl = maxLvl;

            int targetEnum = invokeIntWithArg(cls, ctrl, "getFanSpeedByBlowingLevel", targetLvl, -1);
            if (targetEnum <= 0) {
                Log.w(TAG, "LocalCar getFanSpeedByBlowingLevel(" + targetLvl + ") returned invalid enum");
                return false;
            }

            ensureAcOn(cls, ctrl);
            boolean ok = Boolean.TRUE.equals(cls.getMethod("setBlowerLevel", int.class).invoke(ctrl, targetEnum));
            Log.i(TAG, "LocalCar setBlowerLevel(lvl=" + targetLvl + ", enum=0x"
                    + Integer.toHexString(targetEnum) + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleBlowerLevel failed: " + t.getMessage());
            return false;
        }
    }

    /** Strictly guard rear door / trunk control with isSpeedZero() to match stock XKVehicleV2Logic safety policy. */
    private static boolean handleTrunkSafe(Context ctx, boolean isOpen, String cmd) {
        try {
            Object mgr = getVehicleMgr(ctx);
            if (mgr == null) return false;
            boolean speedZero = Boolean.TRUE.equals(mgr.getClass().getMethod("isSpeedZero").invoke(mgr));
            if (!speedZero) {
                Log.w(TAG, "LocalCar trunk control blocked: vehicle is moving (isSpeedZero=false)");
                return false;
            }
            boolean ok = Boolean.TRUE.equals(
                    mgr.getClass().getMethod("controlCarRearDoor", boolean.class).invoke(mgr, isOpen));
            Log.i(TAG, "LocalCar Vehicle.controlCarRearDoor(" + isOpen + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleTrunkSafe failed: " + t.getMessage());
            return false;
        }
    }

    private static int resolveDormerEnum(String cmd, boolean isOpen, boolean isClose) {
        if (isClose) return DORMER_CLOSE;
        if (cmd.contains("一半") || cmd.contains("二分之一") || cmd.contains("50%")) return DORMER_HALF;
        if (cmd.contains("透气") || cmd.contains("一条缝") || cmd.contains("一点")) {
            // Stock dormer API has no "vent percentage"; fall back to stock NLU
            return -1;
        }
        if (isOpen) return DORMER_OPEN;
        return -1;
    }

    private static int resolveWindowPercent(String cmd, boolean isOpen, boolean isClose) {
        if (isClose) return 0;
        if (cmd.contains("一半") || cmd.contains("二分之一") || cmd.contains("50%")) return 50;
        if (cmd.contains("透气") || cmd.contains("一条缝") || cmd.contains("一点")) return 15;
        if (isOpen) return 100;
        return -1;
    }

    private static String resolveWindowMethod(String cmd, int micPosition) {
        if (cmd.contains("所有") || cmd.contains("全部") || cmd.contains("全车") || cmd.contains("四个")) {
            return "controlCarAllWindows";
        }
        if (cmd.contains("前排")) return "controlCarFrontWindows";
        if (cmd.contains("后排")) return "controlCarBackWindows";
        if (cmd.contains("主驾") || cmd.contains("驾驶位")) return "controlCarDrvWindows";
        if (cmd.contains("副驾")) return "controlCarPasWindows";
        if (cmd.contains("左后")) return "controlCarRldWindows";
        if (cmd.contains("右后")) return "controlCarRrdWindows";
        if (cmd.contains("左边") || cmd.contains("左侧")) return "controlCarLeftWindows";
        if (cmd.contains("右边") || cmd.contains("右侧")) return "controlCarRightWindows";
        if (CLOSE_VERB.matcher(cmd).find()) {
            return "controlCarAllWindows";
        }
        return (micPosition == 2) ? "controlCarPasWindows" : "controlCarDrvWindows";
    }

    private static Object getAcControl(Context ctx) throws Exception {
        Class<?> cls = Class.forName("com.ecarx.xiaoka.domain.ac.manager.BaseACV2Control");
        return cls.getMethod("getInstance", Context.class).invoke(null, ctx);
    }

    private static Object getVehicleMgr(Context ctx) throws Exception {
        Class<?> cls = Class.forName("com.ecarx.xiaoka.manager.VehicleV2Manager");
        return cls.getMethod("getInstance", Context.class).invoke(null, ctx);
    }

    private static boolean invokeAcInt(Context ctx, String method, int val, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            boolean ok = Boolean.TRUE.equals(ctrl.getClass().getMethod(method, int.class).invoke(ctrl, val));
            Log.i(TAG, "LocalCar AC." + method + "(0x" + Integer.toHexString(val) + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar AC." + method + " failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean invokeVehicleBool(Context ctx, String method, boolean val, String cmd) {
        try {
            Object mgr = getVehicleMgr(ctx);
            if (mgr == null) return false;
            boolean ok = Boolean.TRUE.equals(mgr.getClass().getMethod(method, boolean.class).invoke(mgr, val));
            Log.i(TAG, "LocalCar Vehicle." + method + "(" + val + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar Vehicle." + method + " failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean invokeVehicleInt(Context ctx, String method, int val, String cmd) {
        try {
            Object mgr = getVehicleMgr(ctx);
            if (mgr == null) return false;
            boolean ok = Boolean.TRUE.equals(mgr.getClass().getMethod(method, int.class).invoke(mgr, val));
            Log.i(TAG, "LocalCar Vehicle." + method + "(" + val + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar Vehicle." + method + " failed: " + t.getMessage());
            return false;
        }
    }

    private static int invokeInt(Class<?> cls, Object obj, String method, int fallback) {
        try {
            Object v = cls.getMethod(method).invoke(obj);
            if (v instanceof Number) return ((Number) v).intValue();
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int invokeIntWithArg(Class<?> cls, Object obj, String method, int arg, int fallback) {
        try {
            Object v = cls.getMethod(method, int.class).invoke(obj, arg);
            if (v instanceof Number) return ((Number) v).intValue();
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int parseSmallDigit(String s) {
        if (TextUtils.isEmpty(s)) return -1;
        switch (s.trim()) {
            case "1": case "一": return 1;
            case "2": case "二": case "两": return 2;
            case "3": case "三": return 3;
            case "4": case "四": return 4;
            case "5": case "五": return 5;
            case "6": case "六": return 6;
            case "7": case "七": return 7;
            case "8": case "八": return 8;
            case "9": case "九": return 9;
            default: return -1;
        }
    }
}
