package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-latency local hardware vehicle controller for Lynk & Co 820A.
 * Directly invokes stock BaseACV2Control and VehicleV2Manager (ICarFunction CAN bus)
 * inside com.ecarx.xiaoka, bypassing slow/flaky cloud OneCloud NLU (SYS_TEXT_TO_NLU)
 * so compound multi-commands execute reliably in < 5ms without timeout or session collision.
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

    private static final Pattern CLOSE_VERB = Pattern.compile(
            "(关闭|关上|关掉|关了|停掉|停止|取消|^关|升起|升上|升起来)");
    private static final Pattern OPEN_VERB = Pattern.compile(
            "(打开|开启|启动|开一下|^开|降下|降下来|放下)");

    /**
     * Try to execute a single cleaned car-control command directly via 820A local hardware APIs.
     * @return true ONLY when the local hardware call succeeded; false to fall back to stock NLU.
     */
    public static boolean execute(Context ctx, String rawCmd, int micPosition) {
        if (ctx == null || TextUtils.isEmpty(rawCmd) || StockBridge.isE03()) {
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
        if (cmd.contains("座椅加热") || (cmd.contains("加热") && (cmd.contains("座椅") || cmd.contains("主驾") || cmd.contains("副驾")) && !cmd.contains("方向盘"))) {
            return handleSeatHeatOrVent(ctx, cmd, micPosition, true, isClose, isOpen);
        }

        // 3. Seat ventilation (座椅通风)
        if (cmd.contains("座椅通风") || (cmd.contains("通风") && (cmd.contains("座椅") || cmd.contains("主驾") || cmd.contains("副驾")))) {
            return handleSeatHeatOrVent(ctx, cmd, micPosition, false, isClose, isOpen);
        }

        // 4. Steering wheel heating (方向盘加热)
        if (cmd.contains("方向盘加热") && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "controlWheelHeatingOnOff", isOpen, cmd);
        }

        // 5. Loop mode (内循环 / 外循环)
        if (cmd.contains("内循环") || cmd.contains("外循环")) {
            boolean wantIn = cmd.contains("内循环");
            if (isClose) {
                wantIn = !wantIn;
            }
            return handleLoopMode(ctx, wantIn, cmd);
        }

        // 6. Front / Rear defrost (前除霜 / 后除霜 / 除雾)
        if (cmd.contains("除霜") || cmd.contains("除雾")) {
            if (isOpen || isClose) {
                boolean on = isOpen;
                if (cmd.contains("后")) {
                    return invokeAcBool(ctx, "switchRearDefrost", on, cmd);
                }
                return invokeAcBool(ctx, "switchFrontDefrost", on, cmd);
            }
        }

        // 7. Air clean (空气净化)
        if (cmd.contains("空气净化") && (isOpen || isClose)) {
            return invokeAcBool(ctx, "setAirClean", isOpen, cmd);
        }

        // 8. Blower / Fan speed (风量 / 风速)
        if (cmd.contains("风量") || cmd.contains("风速")) {
            return handleBlowerLevel(ctx, cmd);
        }

        // 9. AC / HVAC power & AUTO mode (打开空调 / 关闭空调 / 自动空调 / 压缩机)
        if (cmd.contains("空调") || cmd.contains("制冷") || cmd.equalsIgnoreCase("打开ac") || cmd.equalsIgnoreCase("关闭ac")) {
            if (cmd.contains("自动")) {
                if (isOpen) return invokeAcNoArg(ctx, "openAirConditionerAutoMode", cmd);
                if (isClose) return invokeAcNoArg(ctx, "closeAirConditionerAutoMode", cmd);
            } else if (cmd.contains("压缩机") || cmd.equalsIgnoreCase("打开ac") || cmd.equalsIgnoreCase("关闭ac")) {
                if (isOpen) return invokeAcNoArg(ctx, "openAc", cmd);
                if (isClose) return invokeAcNoArg(ctx, "closeAc", cmd);
            } else if (isOpen) {
                return invokeAcNoArg(ctx, "openHvac", cmd);
            } else if (isClose) {
                return invokeAcNoArg(ctx, "closeHvac", cmd);
            }
        }

        // 10. Sunshade curtain (遮阳帘) — must check before sunroof/window
        if (cmd.contains("遮阳帘")) {
            int pct = resolveOpeningPercent(cmd, isOpen, isClose);
            if (pct >= 0) {
                return invokeVehicleInt(ctx, "controlDormerCurtains", pct, cmd);
            }
        }

        // 11. Sunroof (天窗)
        if (cmd.contains("天窗")) {
            if (cmd.contains("翘起") || cmd.contains("起翘")) {
                return invokeVehicleBool(ctx, "controlTiltSunroofWindow", !isClose, cmd);
            }
            int pct = resolveOpeningPercent(cmd, isOpen, isClose);
            if (pct >= 0) {
                return invokeVehicleInt(ctx, "controlDormer", pct, cmd);
            }
        }

        // 12. Windows (车窗 / 窗户)
        if (cmd.contains("车窗") || cmd.contains("窗户") || cmd.contains("主驾窗") || cmd.contains("副驾窗")) {
            int pct = resolveOpeningPercent(cmd, isOpen, isClose);
            if (pct >= 0) {
                String method = resolveWindowMethod(cmd, micPosition);
                return invokeVehicleInt(ctx, method, pct, cmd);
            }
        }

        // 13. Atmosphere lamp / Fragrance / HUD / Wiper / Trunk
        if (cmd.contains("氛围灯") && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "setAtmosphereLampOn", isOpen, cmd);
        }
        if (cmd.contains("香氛") && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "setFragranceOn", isOpen, cmd);
        }
        if ((cmd.contains("HUD") || cmd.contains("hud") || cmd.contains("抬头显示")) && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "setHudOn", isOpen, cmd);
        }
        if (cmd.contains("雨刮") && (isOpen || isClose)) {
            String m = cmd.contains("后") ? "controlRearWiper" : "controlFrontWiper";
            return invokeVehicleBool(ctx, m, isOpen, cmd);
        }
        if ((cmd.contains("后备箱") || cmd.contains("尾门")) && (isOpen || isClose)) {
            return invokeVehicleBool(ctx, "controlCarRearDoor", isOpen, cmd);
        }

        return false;
    }

    private static boolean handleSeatHeatOrVent(
            Context ctx, String cmd, int micPosition, boolean isHeat, boolean isClose, boolean isOpen) {
        int levelVal;
        if (isClose) {
            levelVal = 0;
        } else {
            int level = 1;
            if (cmd.contains("三档") || cmd.contains("3档") || cmd.contains("最高") || cmd.contains("最大")) {
                level = 3;
            } else if (cmd.contains("二档") || cmd.contains("两档") || cmd.contains("2档") || cmd.contains("中档")) {
                level = 2;
            } else if (cmd.contains("一档") || cmd.contains("1档") || cmd.contains("最低") || cmd.contains("最小")) {
                level = 1;
            } else if (!isOpen) {
                return false;
            }
            if (isHeat) {
                levelVal = (level == 3) ? SEAT_HEAT_L3 : (level == 2 ? SEAT_HEAT_L2 : SEAT_HEAT_L1);
            } else {
                levelVal = (level == 3) ? SEAT_VENT_L3 : (level == 2 ? SEAT_VENT_L2 : SEAT_VENT_L1);
            }
        }

        String method;
        if (cmd.contains("所有") || cmd.contains("全部") || cmd.contains("全车") || cmd.contains("主副驾")) {
            method = isHeat ? "setAllSeatHeating" : "setAllSeatVentilation";
        } else if (cmd.contains("副驾") || cmd.contains("右边")) {
            method = isHeat ? "setPasSeatHeating" : "setPasSeatVentilation";
        } else if (cmd.contains("主驾") || cmd.contains("左边") || cmd.contains("驾驶位")) {
            method = isHeat ? "setDrvSeatHeating" : "setDrvSeatVentilation";
        } else {
            // Default to speaker's seat (driver=1, copilot=2)
            boolean isPas = (micPosition == 2);
            method = isHeat
                    ? (isPas ? "setPasSeatHeating" : "setDrvSeatHeating")
                    : (isPas ? "setPasSeatVentilation" : "setDrvSeatVentilation");
        }
        return invokeAcInt(ctx, method, levelVal, cmd);
    }

    private static boolean handleLoopMode(Context ctx, boolean wantIn, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();
            try {
                boolean acOn = Boolean.TRUE.equals(cls.getMethod("isHvacOn").invoke(ctrl));
                if (!acOn) {
                    cls.getMethod("openHvac").invoke(ctrl);
                }
            } catch (Throwable ignored) {}
            int mode = wantIn ? LOOP_MODE_IN : LOOP_MODE_OUT;
            boolean ok = Boolean.TRUE.equals(cls.getMethod("setLoopMode", int.class).invoke(ctrl, mode));
            Log.i(TAG, "LocalCar setLoopMode(" + (wantIn ? "IN" : "OUT") + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleLoopMode failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean handleBlowerLevel(Context ctx, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            Class<?> cls = ctrl.getClass();
            int minL = invokeInt(cls, ctrl, "getMinBlowingLevel", 1);
            int maxL = invokeInt(cls, ctrl, "getMaxBlowingLevel", 7);
            if (minL <= 0) minL = 1;
            if (maxL < minL) maxL = 7;

            int target = -1;
            if (cmd.contains("最大") || cmd.contains("最高")) {
                target = maxL;
            } else if (cmd.contains("最小") || cmd.contains("最低")) {
                target = minL;
            } else {
                Matcher m = Pattern.compile("([1-9]|[一二三四五六七八九])\\s*档").matcher(cmd);
                if (m.find()) {
                    target = parseSmallDigit(m.group(1));
                } else if (cmd.contains("调大") || cmd.contains("增大") || cmd.contains("加大")
                        || cmd.contains("调高") || cmd.contains("大一点") || cmd.contains("高一点")) {
                    int cur = invokeInt(cls, ctrl, "getBlowingLevel", 3);
                    target = Math.min(maxL, Math.max(minL, cur + 2));
                } else if (cmd.contains("调小") || cmd.contains("减小") || cmd.contains("调低")
                        || cmd.contains("小一点") || cmd.contains("低一点")) {
                    int cur = invokeInt(cls, ctrl, "getBlowingLevel", 3);
                    target = Math.max(minL, cur - 2);
                }
            }
            if (target < 0) return false;
            if (target < minL) target = minL;
            if (target > maxL) target = maxL;

            try {
                boolean hvacOn = Boolean.TRUE.equals(cls.getMethod("isHvacOn").invoke(ctrl));
                if (!hvacOn) cls.getMethod("openHvac").invoke(ctrl);
            } catch (Throwable ignored) {}

            boolean ok = Boolean.TRUE.equals(cls.getMethod("setBlowerLevel", int.class).invoke(ctrl, target));
            Log.i(TAG, "LocalCar setBlowerLevel(" + target + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar handleBlowerLevel failed: " + t.getMessage());
            return false;
        }
    }

    private static int resolveOpeningPercent(String cmd, boolean isOpen, boolean isClose) {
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
        // Generic "打开车窗" / "关闭车窗": default to speaker's window for open, all windows for close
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

    private static boolean invokeAcNoArg(Context ctx, String method, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            boolean ok = Boolean.TRUE.equals(ctrl.getClass().getMethod(method).invoke(ctrl));
            Log.i(TAG, "LocalCar AC." + method + "() cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar AC." + method + " failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean invokeAcBool(Context ctx, String method, boolean val, String cmd) {
        try {
            Object ctrl = getAcControl(ctx);
            if (ctrl == null) return false;
            boolean ok = Boolean.TRUE.equals(ctrl.getClass().getMethod(method, boolean.class).invoke(ctrl, val));
            Log.i(TAG, "LocalCar AC." + method + "(" + val + ") cmd='" + cmd + "' ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LocalCar AC." + method + " failed: " + t.getMessage());
            return false;
        }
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
