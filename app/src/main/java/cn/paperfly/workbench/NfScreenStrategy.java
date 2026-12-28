package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

/**
 * 系统级屏幕策略：状态持久化、开机恢复与底层设置读写。
 * A 黑幕假息屏 / B 面板伪息屏（默认） / C 只保持 CPU（按系统时间息屏） / D 系统默认（停止策略）。
 */
final class NfScreenStrategy {
    static final String A = "A", B = "B", C = "C", D = "D";
    static final int DEFAULT_OVERLAY_HEIGHT_DP = 26;
    static final int MIN_OVERLAY_HEIGHT_DP = 20;
    static final int MAX_OVERLAY_HEIGHT_DP = 48;
    /** 挂机期间写入的超时哨兵值；读到它不能再当成系统原值保存。 */
    static final int HANG_TIMEOUT_MS = 2147483647;
    /** 原值缺失或被污染的兜底息屏时间：15 秒。 */
    static final String DEFAULT_HANG_TIMEOUT = "15000";
    private static final int HANG_SAVE_VERSION = 2;
    private static final long A11Y_RETRY_MS = 5 * 60_000L;
    private static long lastA11yTry;

    private NfScreenStrategy() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(NfRoot.PREFS, 0);
    }

    static boolean enabled(Context c) {
        return sp(c).getBoolean("hang_on", false);
    }

    static String mode(Context c) {
        String m = sp(c).getString("hang_mode", B);
        if (!A.equals(m) && !B.equals(m) && !C.equals(m) && !D.equals(m)) m = B;
        return m;
    }

    static void setMode(Context c, String mode) {
        if (!A.equals(mode) && !B.equals(mode) && !C.equals(mode) && !D.equals(mode)) mode = B;
        sp(c).edit().putString("hang_mode", mode).apply();
    }

    static String modeLabel(String mode) {
        if (A.equals(mode)) return "A 黑幕假息屏";
        if (C.equals(mode)) return "C 系统真息屏";
        if (D.equals(mode)) return "D 系统默认";
        return "B 面板伪息屏";
    }

    /** 面板四档选择：A/B/C 立即启用策略，D 完全停止策略并恢复系统默认设置。 */
    static void selectMode(Context c, String mode) {
        if (!A.equals(mode) && !B.equals(mode) && !C.equals(mode) && !D.equals(mode)) return;
        if (D.equals(mode)) {
            sp(c).edit().putString("hang_mode", D).putBoolean("hang_on", false).apply();
            if (NfHangService.isRunning()) {
                NfHangService.stop(c);
            } else {
                restoreScreenSettings(c);
                StageActivity.syncStrategySwitch();
                NfKeepService.sync(c);
            }
            return;
        }
        sp(c).edit().putString("hang_mode", mode).putBoolean("hang_on", true).apply();
        NfHangService.start(c);
        NfKeepService.sync(c);
    }

    // ---------- 帧数限制（全局 / 前台 / 智能限制） ----------

    static boolean fpsLimitEnabled(Context c) {
        return sp(c).getBoolean("fps_enabled", false);
    }

    private static int sanitizeFps(int v) {
        return (v >= 1 && v <= 1200) ? v : 0;
    }

    /** 全局帧数限制：0 表示留空（不限）。旧版本 fps_value 迁移为全局值。 */
    static int fpsGlobal(Context c) {
        SharedPreferences p = sp(c);
        if (p.contains("fps_global")) return sanitizeFps(p.getInt("fps_global", 0));
        return sanitizeFps(p.getInt("fps_value", 0));
    }

    static void setFpsGlobal(Context c, int value) {
        sp(c).edit().putInt("fps_global", sanitizeFps(value)).apply();
    }

    /** 前台帧数限制：0 表示留空（跟随全局）。 */
    static int fpsForeground(Context c) {
        return sanitizeFps(sp(c).getInt("fps_foreground", 0));
    }

    static void setFpsForeground(Context c, int value) {
        sp(c).edit().putInt("fps_foreground", sanitizeFps(value)).apply();
    }

    /** 智能限制：应用启动/切前台宽限期内暂不限帧。默认开启。 */
    static boolean fpsSmartEnabled(Context c) {
        return sp(c).getBoolean("fps_smart", true);
    }

    static void setFpsSmartEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("fps_smart", on).apply();
        NfFpsLimit.applyAsync(c);
    }

    /** 系统默认帧率：与全局限帧读取的屏幕峰值口径一致（置空时取屏幕最高档，不再硬编码 60）。 */
    static int systemDefaultFps(Context c) {
        try { return NfFpsLimit.screenInfo(c).peakHz; } catch (Throwable ignored) { return 60; }
    }

    /** 前台实际生效的有效目标（前台留空跟随全局）。 */
    static int effectiveFps(Context c) {
        return NfFpsPolicy.effectiveForeground(fpsForeground(c), fpsGlobal(c));
    }

    static void setFpsLimitEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("fps_enabled", on).apply();
        NfFpsLimit.applyAsync(c);
        NfKeepService.sync(c);
        StageActivity.syncStrategySwitch();
    }

    static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("hang_on", on).apply();
        if (on) NfHangService.start(c);
        else NfHangService.stop(c);
        NfKeepService.sync(c);
    }

    static void reapply(Context c) {
        if (enabled(c)) NfHangService.start(c);
        else NfHangService.stop(c);
        NfKeepService.sync(c);
    }

    static void setEnabledStateOnly(Context c, boolean on) {
        sp(c).edit().putBoolean("hang_on", on).apply();
        NfKeepService.sync(c);
    }

    // ---------- 自动保持 / 悬浮球偏好 ----------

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

    static boolean bootFps(Context c) {
        return bootPref(c, "boot_fps");
    }

    static boolean bootPower(Context c) {
        return bootPref(c, "boot_power");
    }

    static boolean allAutoStart(Context c) {
        return bootFloating(c) && bootOrientation(c) && bootHang(c) && bootFps(c) && bootPower(c);
    }

    static void setAllAutoStart(Context c, boolean on) {
        sp(c).edit()
                .putBoolean("auto_start", on)
                .putBoolean("boot_floating", on)
                .putBoolean("boot_orientation", on)
                .putBoolean("boot_hang", on)
                .putBoolean("boot_fps", on)
                .putBoolean("boot_power", on)
                .apply();
        NfKeepService.sync(c);
    }

    static void setBootFloating(Context c, boolean on) {
        setBootFlag(c, "boot_floating", on);
    }

    static void setBootOrientation(Context c, boolean on) {
        setBootFlag(c, "boot_orientation", on);
    }

    static void setBootHang(Context c, boolean on) {
        setBootFlag(c, "boot_hang", on);
    }

    static void setBootFps(Context c, boolean on) {
        setBootFlag(c, "boot_fps", on);
    }

    static void setBootPower(Context c, boolean on) {
        setBootFlag(c, "boot_power", on);
    }

    /**
     * 单开关修改前先把五项当前值全部落盘，避免其它项还依赖旧 auto_start 默认值：
     * 否则只关某一项会把 auto_start 写成 false，导致另外几项下次读取也一起变成 false。
     */
    private static void setBootFlag(Context c, String key, boolean on) {
        boolean floating = bootFloating(c);
        boolean orientation = bootOrientation(c);
        boolean hang = bootHang(c);
        boolean fps = bootFps(c);
        boolean power = bootPower(c);
        if ("boot_floating".equals(key)) floating = on;
        else if ("boot_orientation".equals(key)) orientation = on;
        else if ("boot_hang".equals(key)) hang = on;
        else if ("boot_fps".equals(key)) fps = on;
        else if ("boot_power".equals(key)) power = on;
        sp(c).edit()
                .putBoolean("boot_floating", floating)
                .putBoolean("boot_orientation", orientation)
                .putBoolean("boot_hang", hang)
                .putBoolean("boot_fps", fps)
                .putBoolean("boot_power", power)
                .putBoolean("auto_start", floating && orientation && hang && fps && power)
                .apply();
        NfKeepService.sync(c);
    }

    private static void syncAutoStartLegacy(Context c) {
        boolean all = bootFloating(c) && bootOrientation(c) && bootHang(c) && bootFps(c) && bootPower(c);
        sp(c).edit().putBoolean("auto_start", all).apply();
    }

    // ---------- 省电模式偏好 ----------

    static boolean powerSaveOn(Context c) {
        return sp(c).getBoolean("power_save_on", false);
    }

    static int powerSaveLevel(Context c) {
        int v = sp(c).getInt("power_save_level", NfPowerSave.BALANCED);
        if (v < NfPowerSave.LIGHT || v > NfPowerSave.EXTREME) v = NfPowerSave.BALANCED;
        return v;
    }

    static boolean powerSaveCpu(Context c) {
        return sp(c).getBoolean("power_save_cpu", true);
    }

    static boolean powerSaveGpu(Context c) {
        return sp(c).getBoolean("power_save_gpu", true);
    }

    static boolean powerSaveBus(Context c) {
        return sp(c).getBoolean("power_save_bus", true);
    }

    static boolean powerSaveBoost(Context c) {
        return sp(c).getBoolean("power_save_boost", true);
    }

    static boolean powerSaveScenePause(Context c) {
        return sp(c).getBoolean("power_save_scene_pause", true);
    }

    static void setPowerSaveOn(Context c, boolean on) {
        sp(c).edit().putBoolean("power_save_on", on).apply();
        NfPowerSave.applyAsync(c);
        NfKeepService.sync(c);
    }

    static void setPowerSaveLevel(Context c, int level) {
        if (level < NfPowerSave.LIGHT || level > NfPowerSave.EXTREME) {
            sp(c).edit().putBoolean("power_save_on", false).apply();
            NfPowerSave.applyAsync(c);
            NfKeepService.sync(c);
            return;
        }
        sp(c).edit().putInt("power_save_level", level).putBoolean("power_save_on", true).apply();
        NfPowerSave.applyAsync(c);
        NfKeepService.sync(c);
    }

    static void setPowerSaveFlag(Context c, String key, boolean on) {
        if (key == null) return;
        switch (key) {
            case "power_save_cpu":
            case "power_save_gpu":
            case "power_save_bus":
            case "power_save_boost":
            case "power_save_scene_pause":
                sp(c).edit().putBoolean(key, on).apply();
                if (powerSaveOn(c)) NfPowerSave.applyAsync(c);
                break;
            default:
                break;
        }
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
        NfKeepService.sync(c);
    }

    static boolean overlayOutside(Context c) {
        return sp(c).getBoolean("overlay_outside", false);
    }

    static void setOverlayOutside(Context c, boolean on) {
        sp(c).edit().putBoolean("overlay_outside", on).apply();
        NfPowerOverlayService.sync(c);
        NfKeepService.sync(c);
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
            NfKeepService.sync(c);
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
        NfKeepService.sync(c);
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
        NfKeepService.sync(c);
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

    /** 分辨率/方向两项里是否有需要自动保持的目标（有保存的分辨率/DPI 或非默认方向）。 */
    static boolean hasOrientationTarget(Context c) {
        SharedPreferences p = sp(c);
        return !p.getString("res_size", "").isEmpty()
                || !p.getString("res_dpi", "").isEmpty()
                || orientMode(c) != 0;
    }

    /** 运行期守护：方向被系统或其它应用改回时重新锁定（未启用无障碍时直接检查系统旋转设置）。 */
    static void enforceOrientation(Context c) {
        int mode = orientMode(c);
        if (mode == 0) return;
        if (a11yOrient(c)) {
            if (NfOrientService.isConnected()) {
                NfOrientService.updateAnchor(c);
            } else if (SystemClock.elapsedRealtime() - lastA11yTry > A11Y_RETRY_MS) {
                lastA11yTry = SystemClock.elapsedRealtime();
                if (NfOrientService.ensureEnabled(c)) NfOrientService.updateAnchor(c);
            }
            return;
        }
        String out = NfRoot.exec("settings get system accelerometer_rotation; "
                + "settings get system user_rotation");
        if (out == null || out.startsWith("ERR")) return;
        String[] lines = out.split("\\r?\\n");
        if (lines.length < 2) return;
        int want = mode == 1 ? 1 : 0;
        if ("0".equals(lines[0].trim()) && String.valueOf(want).equals(lines[1].trim())) return;
        applySystemRotation(mode);
    }

    // ---------- 挂机系统设置（批量 su，减少启动耗时） ----------

    static void applyHangSettings(Context c) {
        String mode = mode(c);
        if (C.equals(mode) || D.equals(mode)) {
            // C 只保持 CPU，不改系统超时/亮度/stay_on；从 A/B 切到 C 时把旧挂机设置还原。
            restoreScreenSettings(c);
            return;
        }
        SharedPreferences p = sp(c);
        if (!p.getBoolean("hang_saved", false)) {
            String out = NfRoot.exec("settings get system screen_off_timeout; "
                    + "settings get global stay_on_while_plugged_in; "
                    + "settings get system screen_brightness; "
                    + "settings get system screen_brightness_mode");
            String[] lines = out == null ? new String[0] : out.split("\\r?\\n");
            p.edit()
                    .putString("orig_timeout", safeTimeout(lines.length > 0 ? lines[0] : null))
                    .putString("orig_stayon", safeStayOn(lines.length > 1 ? lines[1] : null))
                    .putString("orig_bright", lines.length > 2 ? lines[2].trim() : "null")
                    .putString("orig_brightmode", lines.length > 3 ? lines[3].trim() : "null")
                    .putInt("hang_save_ver", HANG_SAVE_VERSION)
                    .putBoolean("hang_saved", true).apply();
        } else if (p.getInt("hang_save_ver", 1) < HANG_SAVE_VERSION) {
            migrateLegacySaved(c, p);
        }
        NfRoot.exec("settings put system screen_off_timeout " + HANG_TIMEOUT_MS + "; "
                + "settings put global stay_on_while_plugged_in 7; "
                + "settings delete system stay_on_while_plugged_in; "
                + "settings put system screen_brightness_mode 0; "
                + "settings put system screen_brightness 0");
    }

    /** 旧版本把挂机哨兵值/旧命名空间的值当成了原值，升级后先修正已保存的备份。 */
    private static void migrateLegacySaved(Context c, SharedPreferences p) {
        String timeout = safeTimeout(p.getString("orig_timeout", null));
        String stay = safeStayOn(p.getString("orig_stayon", null));
        String out = NfRoot.exec("settings get global stay_on_while_plugged_in");
        if (out != null && !out.startsWith("ERR") && validStayOn(out.trim())) stay = out.trim();
        p.edit().putString("orig_timeout", timeout).putString("orig_stayon", stay)
                .putInt("hang_save_ver", HANG_SAVE_VERSION).apply();
    }

    /** 仅还原挂机期间改过的系统超时/stay_on/亮度，不改变 hang_on 与当前档位。 */
    static boolean restoreScreenSettings(Context c) {
        SharedPreferences p = sp(c);
        boolean saved = p.getBoolean("hang_saved", false);
        String timeout = safeTimeout(p.getString("orig_timeout", null));
        String stay = safeStayOn(p.getString("orig_stayon", null));
        String bright = p.getString("orig_bright", "null");
        String bmode = p.getString("orig_brightmode", "null");
        p.edit().putString("orig_timeout", timeout).putString("orig_stayon", stay).apply();
        boolean ok = true;
        if (saved) {
            StringBuilder cmd = new StringBuilder();
            cmd.append("settings put system screen_off_timeout ").append(timeout);
            cmd.append("; settings put global stay_on_while_plugged_in ").append(stay);
            cmd.append("; settings delete system stay_on_while_plugged_in");
            if (isNum(bright)) cmd.append("; settings put system screen_brightness ").append(bright.trim());
            if (isNum(bmode)) cmd.append("; settings put system screen_brightness_mode ").append(bmode.trim());
            cmd.append("; echo NF_RESTORE_DONE; settings get system screen_off_timeout; "
                    + "settings get global stay_on_while_plugged_in");
            ok = readback(NfRoot.exec(cmd.toString()), "NF_RESTORE_DONE", timeout, stay);
            if (ok) p.edit().putBoolean("hang_saved", false).putInt("hang_save_ver", HANG_SAVE_VERSION).apply();
        }
        return ok;
    }

    // ---------- A 档黑幕：隐藏导航栏（三键 / Taskbar） ----------

    /**
     * 部分 Android 16/17 / LineageOS 机型默认开启 secure nav_bar_force_visible=1（导航栏始终显示），
     * 此时即使 Activity 请求隐藏 systemBars，Taskbar 三键导航栏也会被系统强制留在黑幕上。
     * 进入 A 档时记录原值并临时改为 0，退出 A 档时精确还原。
     */
    static void prepareBlackNav(Context c) {
        SharedPreferences p = sp(c);
        if (!p.contains("a_nav_force_orig")) {
            String cur = NfRoot.exec("settings get secure nav_bar_force_visible");
            String orig = cur == null ? "" : cur.trim();
            if (orig.startsWith("ERR") || orig.contains("Exception")) return;
            if (orig.isEmpty()) orig = "null";
            p.edit().putString("a_nav_force_orig", orig).apply();
        }
        NfRoot.exec("settings put secure nav_bar_force_visible 0");
    }

    static void restoreBlackNav(Context c) {
        SharedPreferences p = sp(c);
        if (!p.contains("a_nav_force_orig")) return;
        String orig = p.getString("a_nav_force_orig", "null");
        String cmd;
        if (orig == null || orig.isEmpty() || "null".equals(orig)) {
            cmd = "settings delete secure nav_bar_force_visible";
        } else if ("0".equals(orig) || "1".equals(orig)) {
            cmd = "settings put secure nav_bar_force_visible " + orig;
        } else {
            p.edit().remove("a_nav_force_orig").apply();
            return;
        }
        NfRoot.exec(cmd);
        String after = NfRoot.exec("settings get secure nav_bar_force_visible");
        String read = after == null ? "" : after.trim();
        boolean ok = (orig == null || orig.isEmpty() || "null".equals(orig))
                ? ("null".equals(read) || read.isEmpty()) : orig.equals(read);
        if (ok) p.edit().remove("a_nav_force_orig").apply();
    }

    static boolean restoreHangSettings(Context c) {
        SharedPreferences p = sp(c);
        String timeout = safeTimeout(p.getString("orig_timeout", null));
        String stay = safeStayOn(p.getString("orig_stayon", null));
        p.edit().putBoolean("hang_on", false)
                .putString("orig_timeout", timeout).putString("orig_stayon", stay).apply();
        restoreBlackNav(c);
        boolean ok = restoreScreenSettings(c);
        StageActivity.syncStrategySwitch();
        NfKeepService.sync(c);
        return ok;
    }

    static boolean hasPendingRestore(Context c) {
        SharedPreferences p = sp(c);
        return !p.getBoolean("hang_on", false) && p.getBoolean("hang_saved", false);
    }

    /** 修复旧版本退出挂机后遗留的 2147483647 超时与 system 表里的无效 stay_on 键；无污染时不改任何设置。 */
    static void repairHangState(Context c) {
        SharedPreferences p = sp(c);
        if (p.getBoolean("hang_on", false)) {
            if (p.getBoolean("hang_saved", false) && p.getInt("hang_save_ver", 1) < HANG_SAVE_VERSION) {
                migrateLegacySaved(c, p);
            }
            if (C.equals(mode(c))) restoreScreenSettings(c);
            if (!A.equals(mode(c))) restoreBlackNav(c);
            return;
        }
        restoreBlackNav(c);
        if (p.getBoolean("hang_saved", false)) {
            restoreHangSettings(c);
            return;
        }
        String out = NfRoot.exec("settings get system screen_off_timeout; "
                + "settings get global stay_on_while_plugged_in; "
                + "settings get system stay_on_while_plugged_in; "
                + "settings get system screen_brightness; "
                + "settings get system screen_brightness_mode");
        if (out == null || out.startsWith("ERR")) return;
        String[] lines = out.split("\\r?\\n");
        if (lines.length < 3) return;
        String curTimeout = lines[0].trim();
        String curStay = lines[1].trim();
        String legacyStay = lines[2].trim();
        String stored = p.getString("orig_timeout", "");
        boolean badTimeout = String.valueOf(HANG_TIMEOUT_MS).equals(curTimeout)
                || String.valueOf(HANG_TIMEOUT_MS).equals(stored == null ? "" : stored.trim());
        boolean badStayKey = "7".equals(legacyStay);
        if (!badTimeout && !badStayKey) return;
        String timeout = safeTimeout(curTimeout);
        String stay = safeStayOn(curStay);
        StringBuilder cmd = new StringBuilder();
        if (badTimeout) cmd.append("settings put system screen_off_timeout ").append(timeout);
        if (badStayKey) {
            if (cmd.length() > 0) cmd.append("; ");
            cmd.append("settings delete system stay_on_while_plugged_in");
        }
        cmd.append("; echo NF_REPAIR_DONE; settings get system screen_off_timeout; "
                + "settings get global stay_on_while_plugged_in; settings get system stay_on_while_plugged_in");
        String res = NfRoot.exec(cmd.toString());
        if (res == null) return;
        int idx = res.indexOf("NF_REPAIR_DONE");
        if (idx < 0) return;
        String[] rl = res.substring(idx + "NF_REPAIR_DONE".length()).trim().split("\\r?\\n");
        if (rl.length < 3) return;
        boolean okTimeout = timeout.equals(rl[0].trim());
        String sysAfter = rl[2].trim();
        boolean okStayKey = !badStayKey || !isNum(sysAfter);
        if (!okTimeout || !okStayKey) return;
        p.edit().putString("orig_timeout", timeout).putString("orig_stayon", stay)
                .putString("orig_bright", lines.length > 3 ? lines[3].trim() : "null")
                .putString("orig_brightmode", lines.length > 4 ? lines[4].trim() : "null")
                .putInt("hang_save_ver", HANG_SAVE_VERSION).putBoolean("hang_saved", false).apply();
    }

    private static boolean readback(String out, String marker, String timeout, String stay) {
        if (out == null) return false;
        int idx = out.indexOf(marker);
        if (idx < 0) return false;
        String rest = out.substring(idx + marker.length()).trim();
        String[] lines = rest.isEmpty() ? new String[0] : rest.split("\\r?\\n");
        return lines.length >= 2 && timeout.equals(lines[0].trim()) && stay.equals(lines[1].trim());
    }

    private static String safeTimeout(String value) {
        String s = value == null ? "" : value.trim();
        if (isNum(s)) {
            try {
                int v = Integer.parseInt(s);
                if (v > 0 && v < HANG_TIMEOUT_MS) return String.valueOf(v);
            } catch (NumberFormatException ignored) {}
        }
        return DEFAULT_HANG_TIMEOUT;
    }

    private static boolean validStayOn(String value) {
        if (value == null || !isNum(value.trim())) return false;
        try {
            int v = Integer.parseInt(value.trim());
            return v >= 0 && v <= 7;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String safeStayOn(String value) {
        String s = value == null ? "" : value.trim();
        return validStayOn(s) ? String.valueOf(Integer.parseInt(s)) : "0";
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

    // ---------- 开机恢复并拉起自动保持守护 ----------

    static void reapplyBoot(Context c) {
        repairHangState(c);
        if (bootOrientation(c)) {
            NfResolution.reapplyBoot(c);
            reapplyOrientation(c);
        }
        if (bootHang(c) && enabled(c)) NfHangService.start(c);
        if (bootFloating(c) && NfPowerOverlayService.wanted(c)) NfPowerOverlayService.sync(c);
        if (bootFps(c) && fpsLimitEnabled(c)) NfFpsLimit.applyAsync(c);
        if (bootPower(c) && powerSaveOn(c)) NfPowerSave.applyAsync(c);
        NfKeepService.sync(c);
    }
}