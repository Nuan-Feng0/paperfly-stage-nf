package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;

/** 侧边栏虚拟屏应用卡片的外框与左上角文本样式，按 component + 用户空间持久化（主空间与分身独立）。 */
final class NfRailStyle {
    private static final String PREFS = "nf_rail_style";
    private static final int DEFAULT_STROKE_DP = 0;
    private static final int DEFAULT_STROKE_COLOR = 0xffffffff;
    private static final int DEFAULT_TEXT_COLOR = 0xffffffff;
    private static final int DEFAULT_TEXT_SIZE_SP = 12;
    static final int MAX_STROKE_DP = 20;
    static final int MAX_TEXT_SIZE_SP = 40;

    static final class Style {
        int strokeDp;
        int strokeColor;
        String text;
        int textColor;
        int textSizeSp;

        Style(int strokeDp, int strokeColor, String text, int textColor, int textSizeSp) {
            this.strokeDp = strokeDp;
            this.strokeColor = strokeColor;
            this.text = text == null ? "" : text;
            this.textColor = textColor;
            this.textSizeSp = textSizeSp;
        }

        boolean visible() {
            return strokeDp > 0 || (text != null && !text.isEmpty() && textSizeSp > 0);
        }
    }

    private NfRailStyle() {}

    static Style load(Context context, String component, int userId) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String key = key(component, userId);
        Style defaults = new Style(DEFAULT_STROKE_DP, DEFAULT_STROKE_COLOR, "",
                DEFAULT_TEXT_COLOR, DEFAULT_TEXT_SIZE_SP);
        if (!p.contains("s:" + key)) return defaults;
        return new Style(
                clamp(p.getInt("s:" + key, DEFAULT_STROKE_DP), 0, MAX_STROKE_DP),
                p.getInt("c:" + key, DEFAULT_STROKE_COLOR),
                p.getString("t:" + key, ""),
                p.getInt("tc:" + key, DEFAULT_TEXT_COLOR),
                clamp(p.getInt("ts:" + key, DEFAULT_TEXT_SIZE_SP), 0, MAX_TEXT_SIZE_SP));
    }

    static Style load(Context context, String component) {
        return load(context, component, 0);
    }

    static boolean exists(Context context, String component, int userId) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains("s:" + key(component, userId));
    }

    static boolean exists(Context context, String component) {
        return exists(context, component, 0);
    }

    static void save(Context context, String component, int userId, Style style) {
        String key = key(component, userId);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("s:" + key, clamp(style.strokeDp, 0, MAX_STROKE_DP))
                .putInt("c:" + key, style.strokeColor)
                .putString("t:" + key, style.text == null ? "" : style.text)
                .putInt("tc:" + key, style.textColor)
                .putInt("ts:" + key, clamp(style.textSizeSp, 0, MAX_TEXT_SIZE_SP))
                .apply();
    }

    static void save(Context context, String component, Style style) {
        save(context, component, 0, style);
    }

    /** 清掉某个应用（按 component + 用户空间）的边框与文本，恢复默认。 */
    static void clear(Context context, String component, int userId) {
        if (context == null) return;
        String key = key(component, userId);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("s:" + key).remove("c:" + key).remove("t:" + key)
                .remove("tc:" + key).remove("ts:" + key).apply();
    }

    /** 删除用户空间时清掉该空间下所有应用的边框/文本样式。 */
    static void forgetUser(Context context, int userId) {
        if (context == null || userId == 0) return;
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String suffix = "#user" + userId;
        SharedPreferences.Editor edit = p.edit();
        boolean changed = false;
        for (String key : new java.util.ArrayList<>(p.getAll().keySet())) {
            if (key.endsWith(suffix)) {
                edit.remove(key);
                changed = true;
            }
        }
        if (changed) edit.apply();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String key(String component, int userId) {
        String base = component == null ? "" : component.replace(':', '@');
        // 主空间沿用原有 key，保留已有样式；非主用户/分身追加用户号，主空间与各分身互不影响。
        return userId == 0 ? base : base + "#user" + userId;
    }
}