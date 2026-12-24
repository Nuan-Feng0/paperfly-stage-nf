package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

/**
 * 系统级屏幕策略：状态持久化、开机恢复与底层设置读写。
 * A 黑幕假息屏 / B 面板伪息屏（默认） / C 系统真息屏。
 */
final class NfScreenStrategy {
    static final String A = "A", B = "B", C = "C";
    static final int DEFAULT_OVERLAY_HEIGHT_DP = 26;
    static final int MIN_OVERLAY_HEIGHT_DP = 20;
    static final int MAX_OVERLAY_HEIGHT_DP = 48;

    private NfScreenStrategy() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(NfRoot.PREFS, 0);
    }

    static boolean enabled(Context c) {
        return sp(c).getBoolean("hang_on", false);
    }

    static String mode(Context c) {
        String m = sp(c).getString("hang_mode", B);
        if (!A.equals(m) && !B.equals(m) && !C.equals(m)) m = B;
        return m;
    }

    static void setMode(Context c, String mode) {
        if (!A.equals(mode) && !B.equals(mode) && !C.equals(mode)) mode = B;
        sp(c).edit().putString("hang_mode", mode).apply();
    }

    static String modeLabel(String mode) {
        if (A.equals(mode)) return "A 黑幕假息屏";
        if (C.equals(mode)) return "C 系统真息屏";
        return "B 面板伪息屏";
    }

    static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("hang_on", on).apply();
        if (on) NfHangService.start(c);
        else NfHangService.stop(c);
    }

    static void reapply(Context c) {
        if (enabled(c)) NfHangService.start(c);
        else NfHangService.stop(c);
    }

    static void setEnabledStateOnly(Context c, boolean on) {
        sp(c).edit().putBoolean("hang_on", on).apply();
    }

    // ---------- 自启动 / 悬浮球偏好 ----------

    private static boolean bootPref(Context c, String key) {
        SharedPreferences p = sp(c);
        if (p.contains(key)) return p.getBoolean(key, true);
        return p.getBoolean("auto_start", true);
    }

    static boolean bootFloating(Context c) {
        return bootPref(c, "boot_floating");
    }

    static boolean bootOrientation(Context c) {
        return bootPref(c, "boot_orientation");
    }

    static boolean bootHang(Context c) {
        return bootPref(c, "boot_hang");
    }

    static boolean allAutoStart(Context c) {
        return bootFloating(c) && bootOrientation(c) && bootHang(c);
    }

    static void setAllAutoStart(Context c, boolean on) {
        sp(c).edit()
                .putBoolean("auto_start", on)
                .putBoolean("boot_floating", on)
                .putBoolean("boot_orientation", on)
                .putBoolean("boot_hang", on)
                .apply();
    }

    static void setBootFloating(Context c, boolean on) {
        sp(c).edit().putBoolean("boot_floating", on).apply();
        syncAutoStartLegacy(c);
    }

    static void setBootOrientation(Context c, boolean on) {
        sp(c).edit().putBoolean("boot_orientation", on).apply();
        syncAutoStartLegacy(c);
    }

    static void setBootHang(Context c, boolean on) {
        sp(c).edit().putBoolean("boot_hang", on).apply();
        syncAutoStartLegacy(c);
    }

    private static void syncAutoStartLegacy(Context c) {
        boolean all = bootFloating(c) && bootOrientation(c) && bootHang(c);
        sp(c).edit().putBoolean("auto_start", all).apply();
    }

    static boolean autoStart(Context c) {
        return allAutoStart(c);
    }

    static void setAutoStart(Context c, boolean on) {
        setAllAutoStart(c, on);
    }

    static boolean powerOverlayOn(Context c) {
        return sp(c).getBoolean("power_overlay_on", false);
    }

    static void setPowerOverlayOn(Context c, boolean on) {
        sp(c).edit().putBoolean("power_overlay_on", on).apply();
        NfPowerOverlayService.sync(c);
    }

    static boolean overlayOutside(Context c) {
        return sp(c).getBoolean("overlay_outside", false);
    }

    static void setOverlayOutside(Context c, boolean on) {
        sp(c).edit().putBoolean("overlay_outside", on).apply();
        NfPowerOverlayService.sync(c);
    }

    static int overlayHeightDp(Context c) {
        int h = sp(c).getInt("overlay_height_dp", DEFAULT_OVERLAY_HEIGHT_DP);
        return Math.max(MIN_OVERLAY_HEIGHT_DP, Math.min(MAX_OVERLAY_HEIGHT_DP, h));
    }

    static void setOverlayHeightDp(Context c, int h) {
        h = Math.max(MIN_OVERLAY_HEIGHT_DP, Math.min(MAX_OVERLAY_HEIGHT_DP, h));
        sp(c).edit().putInt("overlay_height_dp", h).apply();
    }

    /** 应用内、应用外功耗悬浮球共用的归一化位置（在各自安全区里的 0~1 比例）。 */
    static float overlayNormX(Context c) {
        float v = sp(c).getFloat("overlay_pos_nx", 1f);
        return Math.max(0f, Math.min(1f, v));
    }

    static float overlayNormY(Context c) {
        float v = sp(c).getFloat("overlay_pos_ny", 0f);
        return Math.max(0f, Math.min(1f, v));
    }

    static void setOverlayNormPosition(Context c, float nx, float ny) {
        sp(c).edit()
                .putFloat("overlay_pos_nx", Math.max(0f, Math.min(1f, nx)))
                .putFloat("overlay_pos_ny", Math.max(0f, Math.min(1f, ny)))
                .apply();
    }

    // ---------- 方向锁定 ----------

    static int orientMode(Context c) {
        return sp(c).getInt("orient_mode", 0);
    }

    static boolean hasOrientMode(Context c) {
        return sp(c).contains("orient_mode");
    }

    static boolean a11yOrient(Context c) {
        return sp(c).getBoolean("orient_a11y", false);
    }

    private static void applySystemRotation(int mode) {
        if (mode == 1) NfRoot.lockRotation(1);
        else if (mode == 2) NfRoot.lockRotation(0);
        else NfRoot.autoRotation();
    }

    /** 0 系统自动；1 强制横屏；2 强制竖屏（与分辨率面板的选项下标一致）。 */
    static void applyOrientation(Context c, int mode) {
        sp(c).edit().putInt("orient_mode", mode).apply();
        if (mode == 0) {
            NfOrientService.updateAnchor(c);
            NfRoot.autoRotation();
            // 系统默认方向时不需要无障碍服务常驻，解除绑定减少常驻占用。
            NfOrientService.removeFromSettings(c);
            return;
        }
        if (a11yOrient(c)) {
            // 锚点模式不改系统旋转设置，避免与旧锁叠在一起；服务没连上时先尝试拉起。
            NfRoot.autoRotation();
            if (!NfOrientService.isConnected()) NfOrientService.ensureEnabled(c);
            NfOrientService.updateAnchor(c);
        } else {
            NfOrientService.updateAnchor(c);
            applySystemRotation(mode);
        }
    }

    /** NF设置里的「强制横竖屏无障碍优化」开关。 */
    static boolean setA11yOrient(Context c, boolean on) {
        sp(c).edit().putBoolean("orient_a11y", on).apply();
        int mode = orientMode(c);
        if (on) {
            if (mode != 0) {
                if (!NfOrientService.ensureEnabled(c)) {
                    sp(c).edit().putBoolean("orient_a11y", false).apply();
                    return false;
                }
                NfRoot.autoRotation();
                NfOrientService.updateAnchor(c);
            } else {
                // 当前是系统默认方向时只记住开关，等真正强制横/竖屏再挂载无障碍服务。
                NfOrientService.updateAnchor(c);
                NfOrientService.removeFromSettings(c);
            }
        } else {
            // 先撤锚点再移除无障碍服务，并把当前方向锁回系统设置通道。
            NfOrientService.updateAnchor(c);
            NfOrientService.removeFromSettings(c);
            if (mode != 0) applySystemRotation(mode);
        }
        return true;
    }

    static void rememberOrientationIfMissing(Context c, int mode) {
        SharedPreferences p = sp(c);
        if (!p.contains("orient_mode")) p.edit().putInt("orient_mode", mode).apply();
    }

    static void reapplyOrientation(Context c) {
        int mode = orientMode(c);
        if (mode == 0) {
            NfOrientService.updateAnchor(c);
            NfOrientService.removeFromSettings(c);
            return;
        }
        if (a11yOrient(c)) {
            NfRoot.autoRotation();
            NfOrientService.updateAnchor(c);
        } else {
            applySystemRotation(mode);
        }
    }

    // ---------- 挂机系统设置（批量 su，减少启动耗时） ----------

    static void applyHangSettings(Context c) {
        SharedPreferences p = sp(c);
        if (!p.getBoolean("hang_saved", false)) {
            String out = NfRoot.exec("settings get system screen_off_timeout; "
                    + "settings get system stay_on_while_plugged_in; "
                    + "settings get system screen_brightness; "
                    + "settings get system screen_brightness_mode");
            String[] lines = out == null ? new String[0] : out.split("\\r?\\n");
            p.edit()
                    .putString("orig_timeout", lines.length > 0 ? lines[0].trim() : "null")
                    .putString("orig_stayon", lines.length > 1 ? lines[1].trim() : "null")
                    .putString("orig_bright", lines.length > 2 ? lines[2].trim() : "null")
                    .putString("orig_brightmode", lines.length > 3 ? lines[3].trim() : "null")
                    .putBoolean("hang_saved", true).apply();
        }
        NfRoot.exec("settings put system screen_off_timeout 2147483647; "
                + "settings put system stay_on_while_plugged_in 7; "
                + "settings put system screen_brightness_mode 0; "
                + "settings put system screen_brightness 0");
    }

    static void restoreHangSettings(Context c) {
        SharedPreferences p = sp(c);
        String timeout = p.getString("orig_timeout", "null");
        String stay = p.getString("orig_stayon", "null");
        String bright = p.getString("orig_bright", "null");
        String bmode = p.getString("orig_brightmode", "null");
        if (p.getBoolean("hang_saved", false)) {
            StringBuilder cmd = new StringBuilder();
            cmd.append("settings put system screen_off_timeout ").append(isNum(timeout) ? timeout : "60000");
            cmd.append("; settings put system stay_on_while_plugged_in ").append(isNum(stay) ? stay : "0");
            if (isNum(bright)) cmd.append("; settings put system screen_brightness ").append(bright);
            if (isNum(bmode)) cmd.append("; settings put system screen_brightness_mode ").append(bmode);
            NfRoot.exec(cmd.toString());
        }
        p.edit().putBoolean("hang_on", false).putBoolean("hang_saved", false).apply();
        StageActivity.syncStrategySwitch();
    }

    private static boolean isNum(String value) {
        if (value == null) return false;
        try {
            Integer.parseInt(value.trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ---------- 开机一次性恢复 ----------

    static void reapplyBoot(Context c) {
        if (bootOrientation(c)) {
            NfResolution.reapplyBoot(c);
            reapplyOrientation(c);
        }
        if (bootHang(c) && enabled(c)) NfHangService.start(c);
        if (bootFloating(c) && overlayOutside(c) && powerOverlayOn(c) && Settings.canDrawOverlays(c)) {
            NfPowerOverlayService.sync(c);
        }
    }
}