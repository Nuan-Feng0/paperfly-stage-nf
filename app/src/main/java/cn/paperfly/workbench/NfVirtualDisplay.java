package cn.paperfly.workbench;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NF 版虚拟屏默认规格 / 单应用局部规格。
 *
 * 规格项与物理屏「分辨率与屏幕方向」对齐，并新增 90P / 72P / 54P / 1P 四档。
 * 1P 为实测可用的最小虚拟屏（1×1 @1dpi），按普通档位显示（画面为单像素放大），不再隐藏。
 * 键按 component + 用户空间保存，主空间与分身互不影响。
 */
final class NfVirtualDisplay {
    private static final String PREFS = "nf_virtual_display";
    static final String MODE_AUTO = "auto";
    static final String MODE_FIXED = "fixed";
    static final String PRESET_CUSTOM = "custom";

    static final String[] NAMES = {
            "2K", "1.5K", "1080P", "720P", "480P", "360P", "240P", "144P", "90P", "72P", "54P", "1P"
    };
    static final String[] IDS = {
            "2k", "1.5k", "1080p", "720p", "480p", "360p", "240p", "144p", "90p", "72p", "54p", "1p"
    };
    static final int[] SHORT_SIDE = {1620, 1440, 1080, 720, 480, 360, 240, 144, 90, 72, 54, 1};
    static final int[] LONG_SIDE = {2880, 2560, 1920, 1280, 854, 640, 426, 256, 160, 128, 96, 1};
    static final int COUNT = NAMES.length;
    static final int ZERO_INDEX = COUNT - 1;
    private static final String LEGACY_ZERO_ID = "0p";
    static final int MINIMAL_SIDE = 1;
    static final int MINIMAL_DPI = 1;
    static final float BASE_DP = 393f;
    static final int MAX_SIDE = 4096;
    static final int MIN_SIDE = 2;
    static final int MIN_DPI = 1;
    static final int MAX_DPI = 1000;

    static final class Config {
        boolean isAuto; // 单应用：跟随全局；全局：自动（恢复默认）
        String presetId;
        int w, h, dpi;
        boolean autoRatio, landRatio;
        boolean followOrientation = true; // 跟随工作台横竖屏方向：加载时按当前配置自动交换宽高

        Config(boolean isAuto, String presetId, int w, int h, int dpi, boolean autoRatio, boolean landRatio) {
            this.isAuto = isAuto;
            this.presetId = presetId == null ? PRESET_CUSTOM : presetId;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.autoRatio = autoRatio;
            this.landRatio = landRatio;
        }

        boolean zero() {
            return IDS[ZERO_INDEX].equalsIgnoreCase(presetId) || LEGACY_ZERO_ID.equalsIgnoreCase(presetId)
                    || w <= 0 || h <= 0 || dpi <= 0 || (w <= MINIMAL_SIDE && h <= MINIMAL_SIDE);
        }

        static boolean isMinimalId(String id) {
            return IDS[ZERO_INDEX].equalsIgnoreCase(id) || LEGACY_ZERO_ID.equalsIgnoreCase(id);
        }

        Config copy() {
            Config out = new Config(isAuto, presetId, w, h, dpi, autoRatio, landRatio);
            out.followOrientation = followOrientation;
            return out;
        }
    }

    private NfVirtualDisplay() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 当前工作台窗口是否横屏（虚拟屏方向自动跟随的兜底依据）。 */
    static boolean workspaceLandscape(Context c) {
        if (c == null) return false;
        Configuration cfg = c.getResources().getConfiguration();
        if (cfg.screenWidthDp > 0 && cfg.screenHeightDp > 0) return cfg.screenWidthDp > cfg.screenHeightDp;
        return cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /** 屏幕方向常量归类：true=明确横屏，false=明确竖屏，null=未指定/锁定。 */
    private static Boolean orientationIsLandscape(int orientation) {
        switch (orientation) {
            case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
                return true;
            case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
                return false;
            default:
                return null;
        }
    }

    private static String learnedKey(String component) {
        return "learn:" + (component == null ? "" : component.replace('/', '@'));
    }

    /** 记住应用运行期通过 setRequestedOrientation 声明的方向，二次进入虚拟屏时可提前用对规格。 */
    static void learnAppOrientation(Context c, String component, int orientation) {
        if (c == null || component == null || component.isEmpty()) return;
        Boolean land = orientationIsLandscape(orientation);
        if (land == null) return;
        try {
            SharedPreferences p = prefs(c);
            String key = learnedKey(component);
            if (p.contains(key) && p.getBoolean(key, false) == land) return;
            p.edit().putBoolean(key, land).apply();
        } catch (Throwable ignored) {}
    }

    /** 应用在清单里声明的方向（或上次运行期学到的方向）：true=横屏，false=竖屏，null=未知。 */
    private static Boolean appDeclaredLandscape(Context c, String component) {
        if (c == null || component == null || component.isEmpty()) return null;
        try {
            ComponentName cn = ComponentName.unflattenFromString(component);
            if (cn == null) return null;
            ActivityInfo info = c.getPackageManager().getActivityInfo(cn, PackageManager.MATCH_DISABLED_COMPONENTS);
            Boolean declared = orientationIsLandscape(info.screenOrientation);
            if (declared != null) return declared;
        } catch (Throwable ignored) {}
        try {
            SharedPreferences p = prefs(c);
            String key = learnedKey(component);
            if (p.contains(key)) return p.getBoolean(key, false);
        } catch (Throwable ignored) {}
        return null;
    }

    /** 自动方向：运行期请求 > 清单/已学习方向 > 当前工作台横竖屏。 */
    static boolean autoLandscape(Context c, String component, int requestedOrientation) {
        Boolean request = orientationIsLandscape(requestedOrientation);
        if (request != null) return request;
        Boolean app = appDeclaredLandscape(c, component);
        if (app != null) return app;
        return workspaceLandscape(c);
    }

    static boolean autoLandscape(Context c, String component) {
        return autoLandscape(c, component, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    private static Config applyFollow(Context c, Config cfg, String component, int requestedOrientation) {
        if (cfg == null || cfg.isAuto || !cfg.followOrientation) return cfg;
        boolean land = autoLandscape(c, component, requestedOrientation);
        if (cfg.w > 0 && cfg.h > 0 && cfg.w != cfg.h) {
            boolean isLand = cfg.w > cfg.h;
            if (isLand != land) {
                int t = cfg.w;
                cfg.w = cfg.h;
                cfg.h = t;
            }
        }
        cfg.landRatio = cfg.w > cfg.h;
        return cfg;
    }

    static int dpiFor(int shortSide) {
        int d = Math.round(shortSide * 160f / BASE_DP);
        return Math.max(MIN_DPI, Math.min(MAX_DPI, d));
    }

    static int indexOfId(String id) {
        if (id == null) return -1;
        String low = id.toLowerCase(Locale.ROOT);
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(low)) return i;
        return -1;
    }

    static boolean valid(int w, int h, int dpi) {
        return w >= MIN_SIDE && h >= MIN_SIDE && w <= MAX_SIDE && h <= MAX_SIDE
                && dpi >= MIN_DPI && dpi <= MAX_DPI;
    }

    /** 按档位生成规格；landRatio 为 true 时横屏宽>高。 */
    static Config preset(int index, boolean autoRatio, boolean landRatio) {
        if (index < 0 || index >= COUNT) index = 3;
        int s = SHORT_SIDE[index], l = LONG_SIDE[index];
        return new Config(false, IDS[index], landRatio ? l : s, landRatio ? s : l,
                dpiFor(s), autoRatio, landRatio);
    }

    static Config defaultPortrait(int index, boolean autoRatio) {
        return preset(index, autoRatio, false);
    }

    static Config global(Context c) {
        return globalFor(c, null);
    }

    /** 读取全局规格并按目标应用/工作台自动解析方向（component=null 时只看工作台方向）。 */
    static Config globalFor(Context c, String component) {
        return globalFor(c, component, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    static Config globalFor(Context c, String component, int requestedOrientation) {
        SharedPreferences p = prefs(c);
        String mode = p.getString("g_mode", MODE_AUTO);
        boolean auto = MODE_AUTO.equals(mode);
        String id = p.getString("g_preset", IDS[3]);
        int w = p.getInt("g_w", 720), h = p.getInt("g_h", 1280), dpi = p.getInt("g_dpi", dpiFor(720));
        boolean autoRatio = p.getBoolean("g_auto_ratio", true);
        boolean land = p.getBoolean("g_land_ratio", false);
        if (auto) {
            // 全局自动时仍返回一套草稿值（默认 720P 竖屏），isAuto=true 表示恢复默认。
            Config def = defaultPortrait(3, autoRatio);
            def.isAuto = true;
            def.landRatio = land;
            return def;
        }
        boolean follow = p.contains("g_follow") ? p.getBoolean("g_follow", true) : !land;
        Config cfg;
        if (Config.isMinimalId(id) || w <= 0 || h <= 0 || dpi <= 0 || (w <= MINIMAL_SIDE && h <= MINIMAL_SIDE)) {
            // 含旧版 0P 偏好迁移：真实生效规格为 1×1 @1dpi。
            cfg = new Config(false, IDS[ZERO_INDEX], MINIMAL_SIDE, MINIMAL_SIDE, MINIMAL_DPI, autoRatio, land);
        } else {
            cfg = new Config(false, id, w, h, dpi, autoRatio, land);
        }
        cfg.followOrientation = follow;
        return applyFollow(c, cfg, component, requestedOrientation);
    }

    static void saveGlobal(Context c, Config cfg) {
        if (cfg == null) return;
        if (cfg.isAuto) {
            setGlobalAuto(c);
            return;
        }
        SharedPreferences.Editor e = prefs(c).edit();
        e.putString("g_mode", MODE_FIXED);
        e.putString("g_preset", cfg.presetId == null ? PRESET_CUSTOM : cfg.presetId);
        boolean minimal = cfg.zero();
        e.putInt("g_w", minimal ? MINIMAL_SIDE : cfg.w);
        e.putInt("g_h", minimal ? MINIMAL_SIDE : cfg.h);
        e.putInt("g_dpi", minimal ? MINIMAL_DPI : cfg.dpi);
        e.putBoolean("g_auto_ratio", cfg.autoRatio);
        e.putBoolean("g_land_ratio", cfg.landRatio);
        e.putBoolean("g_follow", cfg.followOrientation);
        e.apply();
    }

    static void setGlobalAuto(Context c) {
        SharedPreferences.Editor e = prefs(c).edit();
        e.putString("g_mode", MODE_AUTO);
        e.remove("g_preset");
        e.remove("g_w");
        e.remove("g_h");
        e.remove("g_dpi");
        e.putBoolean("g_auto_ratio", true);
        e.remove("g_land_ratio");
        e.remove("g_follow");
        e.apply();
    }

    private static String key(String component, int userId) {
        String base = component == null ? "" : component.replace(':', '@');
        return userId == 0 ? base : base + "#user" + userId;
    }

    /** 没有保存过局部覆盖时返回 null；保存过「自动（跟随全局）」时 isAuto=true。 */
    static Config override(Context c, String component, int userId) {
        return override(c, component, userId, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    static Config override(Context c, String component, int userId, int requestedOrientation) {
        if (c == null || component == null || component.isEmpty()) return null;
        SharedPreferences p = prefs(c);
        String k = key(component, userId);
        if (!p.contains("o:" + k + ":mode")) return null;
        boolean auto = MODE_AUTO.equals(p.getString("o:" + k + ":mode", MODE_AUTO));
        if (auto) return new Config(true, null, 0, 0, 0, true, false);
        String id = p.getString("o:" + k + ":preset", PRESET_CUSTOM);
        int w = p.getInt("o:" + k + ":w", 720);
        int h = p.getInt("o:" + k + ":h", 1280);
        int dpi = p.getInt("o:" + k + ":dpi", dpiFor(720));
        boolean autoRatio = p.getBoolean("o:" + k + ":auto_ratio", true);
        boolean land = p.getBoolean("o:" + k + ":land_ratio", false);
        String followKey = "o:" + k + ":follow";
        boolean follow = p.contains(followKey) ? p.getBoolean(followKey, true) : !land;
        Config cfg;
        if (Config.isMinimalId(id) || w <= 0 || h <= 0 || dpi <= 0 || (w <= MINIMAL_SIDE && h <= MINIMAL_SIDE)) {
            cfg = new Config(false, IDS[ZERO_INDEX], MINIMAL_SIDE, MINIMAL_SIDE, MINIMAL_DPI, autoRatio, land);
        } else {
            cfg = new Config(false, id, w, h, dpi, autoRatio, land);
        }
        cfg.followOrientation = follow;
        return applyFollow(c, cfg, component, requestedOrientation);
    }

    static boolean hasOverride(Context c, String component, int userId) {
        Config ov = override(c, component, userId);
        return ov != null && !ov.isAuto;
    }

    static void saveOverride(Context c, String component, int userId, Config cfg) {
        if (c == null || component == null || cfg == null) return;
        String k = key(component, userId);
        SharedPreferences.Editor e = prefs(c).edit();
        e.putString("o:" + k + ":mode", cfg.isAuto ? MODE_AUTO : MODE_FIXED);
        e.putString("o:" + k + ":preset", cfg.presetId == null ? PRESET_CUSTOM : cfg.presetId);
        boolean minimal = cfg.zero();
        e.putInt("o:" + k + ":w", minimal ? MINIMAL_SIDE : cfg.w);
        e.putInt("o:" + k + ":h", minimal ? MINIMAL_SIDE : cfg.h);
        e.putInt("o:" + k + ":dpi", minimal ? MINIMAL_DPI : cfg.dpi);
        e.putBoolean("o:" + k + ":auto_ratio", cfg.autoRatio);
        e.putBoolean("o:" + k + ":land_ratio", cfg.landRatio);
        e.putBoolean("o:" + k + ":follow", cfg.followOrientation);
        e.apply();
    }

    static void clearOverride(Context c, String component, int userId) {
        if (c == null || component == null) return;
        String k = key(component, userId);
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit();
        for (String name : new ArrayList<>(p.getAll().keySet())) {
            if (name.startsWith("o:" + k + ":")) e.remove(name);
        }
        e.apply();
    }

    static void forgetUser(Context c, int userId) {
        if (c == null || userId <= 0) return;
        SharedPreferences p = prefs(c);
        String suffix = "#user" + userId + ":";
        SharedPreferences.Editor e = p.edit();
        for (String name : new ArrayList<>(p.getAll().keySet())) {
            if (name.startsWith("o:") && name.contains(suffix)) e.remove(name);
        }
        e.apply();
    }

    /** 生效规格：局部固定覆盖 > 全局固定 > null（自动）。 */
    static Config effective(Context c, String component, int userId) {
        return effective(c, component, userId, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    static Config effective(Context c, String component, int userId, int requestedOrientation) {
        Config ov = override(c, component, userId, requestedOrientation);
        if (ov != null && !ov.isAuto) return ov;
        Config g = globalFor(c, component, requestedOrientation);
        return g.isAuto ? null : g;
    }

    /** 打开局部面板时的草稿：有局部覆盖用局部，否则套用全局当前生效值并标记「跟随全局」。 */
    static Config draftForApp(Context c, String component, int userId) {
        Config ov = override(c, component, userId);
        if (ov != null) {
            if (!ov.isAuto) return ov.copy();
            Config g = globalFor(c, component);
            if (!g.isAuto) {
                Config d = g.copy();
                d.isAuto = true;
                return d;
            }
            Config d = defaultPortrait(3, true);
            d.isAuto = true;
            return d;
        }
        Config g = globalFor(c, component);
        if (!g.isAuto) {
            Config d = g.copy();
            d.isAuto = true;
            return d;
        }
        Config d = defaultPortrait(3, true);
        d.isAuto = true;
        return d;
    }

    static int detectPreset(int w, int h, boolean landRatio) {
        for (int i = 0; i < COUNT; i++) {
            if (i == ZERO_INDEX) continue;
            int a = SHORT_SIDE[i], b = LONG_SIDE[i];
            int pw = landRatio ? b : a, ph = landRatio ? a : b;
            if (pw == w && ph == h) return i;
        }
        // 兼容相反方向命中同一档位
        for (int i = 0; i < COUNT; i++) {
            if (i == ZERO_INDEX) continue;
            int a = SHORT_SIDE[i], b = LONG_SIDE[i];
            if ((w == a && h == b) || (w == b && h == a)) return i;
        }
        return -1;
    }

    static String specSummary(Config cfg) {
        if (cfg == null) return "自动（恢复默认）";
        if (cfg.isAuto) return "自动（跟随全局）";
        int idx = indexOfId(cfg.presetId);
        String name = idx >= 0 ? NAMES[idx] : "自定义";
        if (idx < 0 && cfg.presetId != null && !PRESET_CUSTOM.equals(cfg.presetId)) name = cfg.presetId;
        return name + " · " + cfg.w + "×" + cfg.h + " · " + cfg.dpi + " dpi";
    }

    static String summaryShort(Config cfg) {
        if (cfg == null) return "自动";
        if (cfg.isAuto) return "自动";
        int idx = indexOfId(cfg.presetId);
        if (idx >= 0) return NAMES[idx] + " · " + cfg.w + "×" + cfg.h + " · " + cfg.dpi + "dpi";
        return "自定义 · " + cfg.w + "×" + cfg.h + " · " + cfg.dpi + "dpi";
    }

    static String statusShort(Context c, String component, int userId) {
        Config ov = override(c, component, userId);
        if (ov != null && !ov.isAuto) return summaryShort(ov);
        Config g = globalFor(c, component);
        if (g.isAuto) return "自动";
        return "跟随全局 · " + summaryShort(g);
    }
}