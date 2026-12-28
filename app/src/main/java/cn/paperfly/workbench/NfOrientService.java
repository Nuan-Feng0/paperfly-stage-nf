package cn.paperfly.workbench;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * 极简无障碍服务：只挂一个 1x1 透明的 TYPE_ACCESSIBILITY_OVERLAY 方向锚点。
 * 通过 WindowManager.LayoutParams.screenOrientation 请求横屏/竖屏，兼容固定方向的 Activity。
 * 是否启用由 NF设置 里的「强制横竖屏无障碍优化」控制，开关关闭时会从系统无障碍列表移除。
 */
public class NfOrientService extends AccessibilityService {
    private static volatile NfOrientService inst;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private View anchor;
    private int anchorMode;

    static boolean isConnected() {
        return inst != null;
    }

    static String componentName(Context c) {
        return c.getPackageName() + "/" + NfOrientService.class.getName();
    }

    static boolean isEnabledInSettings(Context c) {
        try {
            int en = Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (en != 1) return false;
            String cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) return false;
            String canonical = componentName(c);
            String shortName = c.getPackageName() + "/.NfOrientService";
            for (String item : cur.split(":")) {
                String t = item.trim();
                if (t.equalsIgnoreCase(canonical) || t.equalsIgnoreCase(shortName)) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 把本服务追加进系统无障碍列表并等待连接（需要 root；已连接直接返回 true）。 */
    static boolean ensureEnabled(Context c) {
        if (inst != null) return true;
        Context app = c.getApplicationContext();
        if (!isEnabledInSettings(app)) {
            String cur = NfRoot.exec("settings get secure enabled_accessibility_services");
            cur = cur == null ? "" : cur.trim();
            if (cur.startsWith("ERR")) return false;
            if ("null".equals(cur)) cur = "";
            String canonical = componentName(app);
            boolean present = false;
            for (String item : cur.split(":")) {
                if (item.trim().equalsIgnoreCase(canonical)) present = true;
            }
            if (!present) {
                String next = cur.isEmpty() ? canonical : cur + ":" + canonical;
                String out = NfRoot.exec("settings put secure enabled_accessibility_services '" + next.replace("'", "")
                        + "'; settings put secure accessibility_enabled 1");
                if (out.startsWith("ERR")) return false;
            }
        }
        for (int i = 0; i < 30; i++) {
            if (inst != null) return true;
            try { Thread.sleep(100); } catch (Throwable ignored) {}
        }
        return inst != null;
    }

    /** 从系统无障碍列表里移除本服务，若列表空了同时把总开关关掉。 */
    static void removeFromSettings(Context c) {
        Context app = c.getApplicationContext();
        if (!isEnabledInSettings(app) && inst == null) return;
        String cur = NfRoot.exec("settings get secure enabled_accessibility_services");
        if (cur == null || cur.startsWith("ERR")) return;
        cur = cur.trim();
        if ("null".equals(cur)) return;
        String canonical = componentName(c);
        String shortName = c.getPackageName() + "/.NfOrientService";
        StringBuilder next = new StringBuilder();
        for (String item : cur.split(":")) {
            String t = item.trim();
            if (t.isEmpty() || t.equalsIgnoreCase(canonical) || t.equalsIgnoreCase(shortName)) continue;
            if (next.length() > 0) next.append(':');
            next.append(t);
        }
        String cmd;
        if (next.length() == 0) {
            cmd = "settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 0";
        } else {
            cmd = "settings put secure enabled_accessibility_services '" + next.toString().replace("'", "") + "'";
        }
        NfRoot.exec(cmd);
    }

    /** 按当前偏好重挂/取消方向锚点（可在任意线程调用）。 */
    static void updateAnchor(Context c) {
        final NfOrientService service = inst;
        if (service == null) return;
        final boolean on = NfScreenStrategy.a11yOrient(c) && NfScreenStrategy.orientMode(c) != 0;
        final int mode = on ? NfScreenStrategy.orientMode(c) : 0;
        MAIN.post(() -> service.applyAnchor(mode));
    }

    private void applyAnchor(int mode) {
        int desired = mode == 1 ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : (mode == 2 ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT : 0);
        if (desired == anchorMode && (desired == 0 || anchor != null)) return;
        removeAnchor();
        anchorMode = desired;
        if (desired == 0) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return;
            View v = new View(this);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSPARENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.screenOrientation = desired;
            wm.addView(v, lp);
            anchor = v;
        } catch (Throwable ignored) {
            anchor = null;
            anchorMode = 0;
        }
    }

    private void removeAnchor() {
        if (anchor == null) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) wm.removeView(anchor);
        } catch (Throwable ignored) {}
        anchor = null;
        anchorMode = 0;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
        updateAnchor(this);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override public void onInterrupt() {
        removeAnchor();
        inst = null;
    }

    @Override public boolean onUnbind(Intent intent) {
        removeAnchor();
        if (inst == this) inst = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        removeAnchor();
        if (inst == this) inst = null;
        super.onDestroy();
    }
}