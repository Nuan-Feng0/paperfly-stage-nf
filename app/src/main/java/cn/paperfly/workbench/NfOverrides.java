package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 每个应用（按 包名 + 分身用户）的自定义名称与图标。
 * 数据存 SharedPreferences（名称）+ files/nf_icons/（图标），
 * 所有显示位置（添加应用列表、已加入、侧边栏、桌面卡片、舞台）统一从这取，改一处全都变。
 */
final class NfOverrides {
    static final String PREFS = "nf_overrides";
    static final int ICON_SIZE = 256;
    private static final Map<String, Drawable> CACHE = new HashMap<>();
    private static final Map<Integer, String> SPACE_SYSTEM_NAMES = new HashMap<>();
    private static final java.util.List<Listener> LISTENERS = new java.util.ArrayList<>();
    private static int version;

    /** 改名/换图标后，已画好的侧边栏、Dock、桌面卡片需要立刻重画，就注册这个。 */
    interface Listener { void changed(); }

    static void watch(Listener listener) {
        if (listener == null) return;
        synchronized (LISTENERS) { if (!LISTENERS.contains(listener)) LISTENERS.add(listener); }
    }

    static void unwatch(Listener listener) {
        synchronized (LISTENERS) { LISTENERS.remove(listener); }
    }

    private NfOverrides() {}

    /** 每次改名/换图标/恢复默认都会 +1，缓存类组件据此整体失效重取。 */
    static int version() { synchronized (CACHE) { return version; } }

    private static void bump() {
        java.util.List<Listener> snapshot;
        synchronized (CACHE) { version++; }
        synchronized (LISTENERS) { snapshot = new java.util.ArrayList<>(LISTENERS); }
        for (Listener listener : snapshot) {
            try { listener.changed(); } catch (RuntimeException ignored) { /* 单个界面重画失败不影响其它 */ }
        }
    }

    static String key(String pkg, int userId) { return pkg + "@" + userId; }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, 0);
    }

    /** 自定义名称；没设过返回 null。 */
    static String customLabel(Context context, String pkg, int userId) {
        if (context == null || pkg == null || pkg.isEmpty()) return null;
        String value = prefs(context).getString("label:" + key(pkg, userId), null);
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /** 自定义名称；没设过就返回原名称。 */
    static String label(Context context, String pkg, int userId, String fallback) {
        if (context == null || pkg == null || pkg.isEmpty()) return fallback;
        String value = customLabel(context, pkg, userId);
        return value == null ? fallback : value;
    }

    static void setLabel(Context context, String pkg, int userId, String label) {
        SharedPreferences.Editor edit = prefs(context).edit();
        if (label == null || label.trim().isEmpty()) edit.remove("label:" + key(pkg, userId));
        else edit.putString("label:" + key(pkg, userId), label.trim());
        edit.apply();
        bump();
    }

    // ---------- 空间（分身用户）名称 ----------

    /** 记住系统给该用户起的名字，作为空间名的默认值（改过空间名后清空重设时回到它）。 */
    static void rememberSpaceName(int userId, String systemName) {
        if (userId <= 0 || systemName == null) return;
        String value = systemName.trim();
        if (value.isEmpty() || "user".equalsIgnoreCase(value)) return;
        synchronized (SPACE_SYSTEM_NAMES) { SPACE_SYSTEM_NAMES.put(userId, value); }
    }

    static String defaultSpaceLabel(int userId) {
        return userId <= 0 ? "user0" : "分身";
    }

    static String customSpaceLabel(Context context, int userId) {
        if (context == null || userId <= 0) return null;
        String value = prefs(context).getString("space:" + userId, null);
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /** 列表后缀和二级菜单统一用的空间名：有自定义用自定义，否则用系统默认名。 */
    static String spaceLabel(Context context, int userId, String fallbackSystemName) {
        if (userId == 0) return "user0";
        if (fallbackSystemName != null && !fallbackSystemName.trim().isEmpty()) {
            rememberSpaceName(userId, fallbackSystemName);
        }
        String custom = customSpaceLabel(context, userId);
        if (custom != null) return custom;
        return defaultSpaceLabel(userId);
    }

    static void setSpaceLabel(Context context, int userId, String label) {
        if (userId <= 0) return;
        String value = label == null ? "" : label.trim();
        SharedPreferences.Editor edit = prefs(context).edit();
        if (value.isEmpty() || value.equals(defaultSpaceLabel(userId))) edit.remove("space:" + userId);
        else edit.putString("space:" + userId, value);
        edit.apply();
        bump();
    }

    /** 清空主分身空间里的应用时，只清这个空间下各应用的自定义名称/图标，保留空间后缀本身。 */
    static void forgetSpaceApps(Context context, int userId) {
        if (context == null || userId <= 0) return;
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor edit = p.edit();
        String suffix = "@" + userId;
        for (String key : new java.util.ArrayList<>(p.getAll().keySet())) {
            if (key.startsWith("label:") && key.endsWith(suffix)) edit.remove(key);
        }
        edit.apply();
        synchronized (CACHE) {
            for (String key : new java.util.ArrayList<>(CACHE.keySet())) {
                if (key.startsWith("icon:") && key.endsWith(suffix)) CACHE.remove(key);
            }
        }
        File dir = new File(context.getApplicationContext().getFilesDir(), "nf_icons");
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.getName().endsWith(suffix + ".png")) file.delete();
            }
        }
        bump();
    }

    /** 删除某个用户空间时，一并清掉这个空间的自定义名称、图标与记住的默认空间名。 */
    static void forgetSpace(Context context, int userId) {
        if (context == null || userId <= 0) return;
        prefs(context).edit().remove("space:" + userId).apply();
        synchronized (SPACE_SYSTEM_NAMES) { SPACE_SYSTEM_NAMES.remove(userId); }
        forgetSpaceApps(context, userId);
    }

    static File iconFile(Context context, String pkg, int userId) {
        return new File(new File(context.getApplicationContext().getFilesDir(), "nf_icons"), key(pkg, userId) + ".png");
    }

    static boolean hasIcon(Context context, String pkg, int userId) {
        return iconFile(context, pkg, userId).isFile();
    }

    /** 自定义图标；没设过返回 null，调用方回退系统图标。 */
    static Drawable icon(Context context, String pkg, int userId) {
        if (context == null || pkg == null || pkg.isEmpty()) return null;
        String k = "icon:" + key(pkg, userId);
        synchronized (CACHE) {
            if (CACHE.containsKey(k)) return CACHE.get(k);
        }
        File file = iconFile(context, pkg, userId);
        Drawable drawable = null;
        if (file.isFile()) {
            try {
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
                if (bitmap != null) drawable = new BitmapDrawable(context.getResources(), bitmap);
            } catch (RuntimeException ignored) {
                drawable = null;
            }
        }
        synchronized (CACHE) {
            CACHE.put(k, drawable);
        }
        return drawable;
    }

    /** 把用户选的图片居中裁方并缩到 size×size，得到可继续涂改的位图；读不出来返回 null。 */
    static Bitmap decodeSquare(Context context, Uri uri, int size) {
        if (context == null || uri == null || size <= 0) return null;
        InputStream input = null;
        try {
            input = context.getContentResolver().openInputStream(uri);
            if (input == null) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(input, null, bounds);
            input.close();
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / sample > 512) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            input = context.getContentResolver().openInputStream(uri);
            Bitmap bitmap = BitmapFactory.decodeStream(input, null, options);
            if (input != null) input.close();
            if (bitmap == null) return null;
            int side = Math.min(bitmap.getWidth(), bitmap.getHeight());
            Bitmap square = Bitmap.createBitmap(bitmap, (bitmap.getWidth() - side) / 2, (bitmap.getHeight() - side) / 2, side, side);
            Bitmap scaled = Bitmap.createScaledBitmap(square, size, size, true);
            if (scaled == square) scaled = square.copy(Bitmap.Config.ARGB_8888, true);
            return scaled;
        } catch (Exception error) {
            return null;
        }
    }

    /** 把一张位图存成该应用（包名 + 分身用户）的自定义图标；成功返回 true。 */
    static boolean saveIcon(Context context, String pkg, int userId, Bitmap bitmap) {
        if (context == null || pkg == null || bitmap == null) return false;
        try {
            Bitmap square = bitmap;
            if (bitmap.getWidth() != ICON_SIZE || bitmap.getHeight() != ICON_SIZE) {
                int side = Math.min(bitmap.getWidth(), bitmap.getHeight());
                Bitmap cropped = Bitmap.createBitmap(bitmap,
                        (bitmap.getWidth() - side) / 2, (bitmap.getHeight() - side) / 2, side, side);
                square = Bitmap.createScaledBitmap(cropped, ICON_SIZE, ICON_SIZE, true);
            }
            File file = iconFile(context, pkg, userId);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
            FileOutputStream output = new FileOutputStream(file);
            square.compress(Bitmap.CompressFormat.PNG, 100, output);
            output.close();
            synchronized (CACHE) { CACHE.remove("icon:" + key(pkg, userId)); }
            bump();
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    /** 把用户选的图片缩到 256 存下来。成功返回 true。 */
    static boolean setIcon(Context context, String pkg, int userId, Uri uri) {
        Bitmap square = decodeSquare(context, uri, ICON_SIZE);
        return square != null && saveIcon(context, pkg, userId, square);
    }

    /** 清掉某个应用的自定义名称与图标。 */
    static void reset(Context context, String pkg, int userId) {
        prefs(context).edit().remove("label:" + key(pkg, userId)).apply();
        File file = iconFile(context, pkg, userId);
        if (file.isFile()) file.delete();
        synchronized (CACHE) { CACHE.remove("icon:" + key(pkg, userId)); }
        bump();
    }

    static void dropCache() {
        synchronized (CACHE) { CACHE.clear(); }
    }
}

