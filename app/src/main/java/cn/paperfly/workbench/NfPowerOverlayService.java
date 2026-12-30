package cn.paperfly.workbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 「悬浮球显示到应用外」：用系统悬浮窗显示功耗胶囊，轻量前台服务 + 2 秒采样。 */
public class NfPowerOverlayService extends Service {
    static final String ACTION_SYNC = "cn.paperfly.workbench.nf.action.POWER_OVERLAY_SYNC";
    static final String ACTION_REFRESH = "cn.paperfly.workbench.nf.action.POWER_OVERLAY_REFRESH";
    private static final String CHANNEL = "nf_power_overlay";
    private static final int NOTIF_ID = 20261205;
    private static volatile boolean active;
    private static volatile boolean hostForeground;
    private static volatile boolean menuVisible;
    private static volatile NfPowerOverlayService current;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WorkbenchDialog menu;
    private NfOutsidePowerPanel panel;
    private boolean returnToRootOnDismiss;
    private boolean suppressRootOnDismiss;
    private final Runnable refreshMenuForConfig = () -> {
        if (!active || hostForeground) return;
        if (NfResolutionPanel.isPendingOverlayShowing()) return; // 确认弹窗在上，面板由待确认流程统一按新配置重建
        if (NfResolutionPanel.isOverlayShowing()) {
            NfResolution.log(this, "overlay-refresh config resolution-panel");
            showStrategyMenu();
            return;
        }
        if (panel != null && menu != null && menu == panel.dialog && menu.isShowing()) {
            NfResolution.log(this, "overlay-refresh config root-panel");
            showRootPanel();
        }
    };
    private int tickCount;
    private final PowerMonitorPolicy monitor = new PowerMonitorPolicy();
    private WindowManager wm;
    private PowerOverlayView overlay;
    private WindowManager.LayoutParams lp;
    private android.widget.TextView toastView;
    private final Runnable hideToast = () -> {
        if (toastView != null) {
            try { wm.removeView(toastView); } catch (Throwable ignored) {}
            toastView = null;
        }
    };
    private ExecutorService sampler;
    private boolean sampling;
    private int touchSlop;
    private float downRawX, downRawY;
    private int startX, startY;
    private float normX = 1f, normY = 0f;
    private boolean dragging;
    private boolean longPressFired;
    private final Runnable overlayLongPress = () -> {
        if (dragging || longPressFired || overlay == null) return;
        longPressFired = true;
        overlay.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        cleanBackgroundMemory();
    };

    static boolean isActive() {
        return active;
    }

    static boolean wanted(Context c) {
        return Settings.canDrawOverlays(c)
                && NfScreenStrategy.powerOverlayOn(c)
                && NfScreenStrategy.overlayOutside(c);
    }

    static void sync(Context c) {
        if (wanted(c)) {
            if (!active) {
                try {
                    Intent i = new Intent(c, NfPowerOverlayService.class).setAction(ACTION_SYNC);
                    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
                    else c.startService(i);
                } catch (Throwable ignored) {}
            }
        } else if (active && !menuVisible) {
            try { c.stopService(new Intent(c, NfPowerOverlayService.class)); } catch (Throwable ignored) {}
        }
    }

    /** StageActivity 在前台时隐藏应用外胶囊与菜单，交由应用内组件承担展示与交互。 */
    static void setHostForeground(boolean foreground) {
        if (hostForeground == foreground) return;
        hostForeground = foreground;
        NfPowerOverlayService service = current;
        if (service != null) service.main.post(service::applyOverlayVisibility);
    }

    static void refresh(Context c) {
        if (!active || !wanted(c)) return;
        try { c.startService(new Intent(c, NfPowerOverlayService.class).setAction(ACTION_REFRESH)); } catch (Throwable ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        active = true;
        current = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        sampler = Executors.newSingleThreadExecutor();
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "悬浮功耗球", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("功耗悬浮球在其他应用上方显示");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        startForeground(NOTIF_ID, notification());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean want = wanted(this);
        if (!want && !menuVisible) {
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureOverlay();
        if (overlay != null) {
            overlay.refreshForConfiguration();
            applyOverlayVisibility();
            if (want) {
                overlay.post(this::clampOverlayPosition);
                main.removeCallbacks(tick);
                main.post(tick);
            }
        }
        return START_STICKY;
    }

    private void applyOverlayVisibility() {
        if (hostForeground && menu != null && menu.isShowing()) {
            try { menu.dismiss(); } catch (Throwable ignored) {}
        }
        if (overlay == null) return;
        boolean show = wanted(this) && !hostForeground;
        int visibility = show ? android.view.View.VISIBLE : android.view.View.GONE;
        if (overlay.getVisibility() != visibility) overlay.setVisibility(visibility);
        if (show) {
            overlay.refreshForConfiguration();
            overlay.post(this::clampOverlayPosition);
        }
    }

    private void ensureOverlay() {
        if (overlay != null || wm == null) return;
        normX = NfScreenStrategy.overlayNormX(this);
        normY = NfScreenStrategy.overlayNormY(this);
        overlay = new PowerOverlayView(this, this::toggleMenu, this::cleanBackgroundMemory);
        overlay.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (overlay.getVisibility() != android.view.View.VISIBLE) return;
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                if (lp != null) overlay.post(this::clampOverlayPosition);
            }
        });
        overlay.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                startX = lp != null ? lp.x : 0;
                startY = lp != null ? lp.y : 0;
                dragging = false;
                longPressFired = false;
                main.removeCallbacks(overlayLongPress);
                main.postDelayed(overlayLongPress, ViewConfiguration.getLongPressTimeout());
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (longPressFired) return true;
                if (lp == null) return true;
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    main.removeCallbacks(overlayLongPress);
                }
                if (dragging) {
                    int[] scr = screenInfo();
                    int w = overlay.getWidth();
                    int h = overlay.getHeight();
                    int maxX = Math.max(0, scr[0] - w);
                    int minY = scr[2];
                    int maxY = Math.max(minY, scr[1] - h);
                    int nx = clamp(Math.round(startX + dx), 0, maxX);
                    int ny = clamp(Math.round(startY + dy), minY, maxY);
                    normX = maxX > 0 ? nx / (float) maxX : 1f;
                    normY = maxY > minY ? (ny - minY) / (float) (maxY - minY) : 0f;
                    if (nx != lp.x || ny != lp.y) {
                        lp.x = nx;
                        lp.y = ny;
                        try { wm.updateViewLayout(overlay, lp); } catch (Throwable ignored) {}
                    }
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                main.removeCallbacks(overlayLongPress);
                if (action == MotionEvent.ACTION_UP && !dragging && !longPressFired) toggleMenu();
                else if (dragging) NfScreenStrategy.setOverlayNormPosition(NfPowerOverlayService.this, normX, normY);
                longPressFired = false;
                dragging = false;
                return true;
            }
            return false;
        });
        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        try { lp.layoutInDisplayCutoutMode = 1; } catch (Throwable ignored) {}
        int[] scr = screenInfo();
        lp.x = 0;
        lp.y = scr[2];
        try {
            wm.addView(overlay, lp);
            overlay.post(this::applyNormPosition);
        } catch (Throwable t) {
            overlay = null;
            stopSelf();
        }
    }

    /** 按应用内外共用的归一化位置摆放；分辨率/密度/高度变化后也按比例重新落点。 */
    private void applyNormPosition() {
        if (overlay == null || lp == null) return;
        if (overlay.getVisibility() != android.view.View.VISIBLE) return;
        int w = overlay.getWidth(), h = overlay.getHeight();
        if (w <= 0 || h <= 0) {
            overlay.post(this::applyNormPosition);
            return;
        }
        int[] scr = screenInfo();
        int maxX = Math.max(0, scr[0] - w);
        int minY = scr[2], maxY = Math.max(minY, scr[1] - h);
        int nx = clamp(Math.round(maxX * normX), 0, maxX);
        int ny = clamp(Math.round(minY + (maxY - minY) * normY), minY, maxY);
        if (nx == lp.x && ny == lp.y) return;
        lp.x = nx;
        lp.y = ny;
        try { wm.updateViewLayout(overlay, lp); } catch (Throwable ignored) {}
    }

    private void clampOverlayPosition() {
        applyNormPosition();
    }

    private int[] screenInfo() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                WindowInsets in = wm.getCurrentWindowMetrics().getWindowInsets();
                int top = in.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
                return new int[]{b.width(), b.height(), top};
            } catch (Throwable ignored) {}
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels, 0};
    }

    private void toggleMenu() {
        if (hostForeground) return;
        if (menu != null && menu.isShowing()) {
            try { menu.dismiss(); } catch (Throwable ignored) {}
            return;
        }
        if (!Settings.canDrawOverlays(this)) return;
        showRootPanel();
    }

    /** 显示「内存与功耗」主面板（二级菜单返回时的落点）。 */
    private void showRootPanel() {
        if (hostForeground) return;
        NfOutsidePowerPanel.Host panelHost = new NfOutsidePowerPanel.Host() {
            @Override public Context context() { return NfPowerOverlayService.this; }
            @Override public void toast(String message) { NfPowerOverlayService.this.toast(message); }
            @Override public void openSettings() { showSettingsMenu(); }
            @Override public void openAutoStart() { showAutoStartMenu(); }
            @Override public void openStrategy() { showStrategyMenu(); }
            @Override public void openPowerSave() { showPowerSaveMenu(); }
            @Override public void onOverlayStateChanged() { applyOverlayVisibility(); }
        };
        try {
            NfOutsidePowerPanel created = NfOutsidePowerPanel.create(this, panelHost);
            panel = created;
            created.refreshPower(monitor.latest());
            created.refreshMemory();
            openMenu(created.dialog, false);
        } catch (Throwable t) {
            panel = null;
            toast("无法显示悬浮窗菜单");
        }
    }

    /** 统一换页：先把 menu 指向新窗口再 dismiss 旧窗口，旧窗口的 dismiss 回调不会把服务停掉。 */
    private void openMenu(WorkbenchDialog next) {
        openMenu(next, false);
    }

    /** 分辨率面板准备关闭并切换分辨率：这次 dismiss 不要自动拉起旧配置的根面板。 */
    void beginResolutionOverlayTransition() {
        if (menu != null && menu.isShowing()) suppressRootOnDismiss = true;
    }

    /** 分辨率配置生效后，按新尺寸/密度重建策略悬浮面板。 */
    void reopenResolutionOverlayPanel() {
        suppressRootOnDismiss = false;
        if (!active || hostForeground || !wanted(this)) return;
        NfResolution.log(this, "overlay-refresh reopen-strategy");
        showStrategyMenu();
    }

    private void openMenu(WorkbenchDialog next, boolean backToRoot) {
        if (next == null) return;
        WorkbenchDialog old = menu;
        menu = next;
        menuVisible = true;
        returnToRootOnDismiss = backToRoot;
        suppressRootOnDismiss = false;
        if (old != null && old != next && old.isShowing()) {
            try { old.dismiss(); } catch (Throwable ignored) {}
        }
        next.setOnDismissListener(d -> {
            if (menu != d) return;
            menu = null;
            panel = null;
            menuVisible = false;
            boolean back = returnToRootOnDismiss;
            returnToRootOnDismiss = false;
            if (suppressRootOnDismiss) {
                suppressRootOnDismiss = false;
                back = false;
            }
            if (back && !hostForeground && wanted(NfPowerOverlayService.this)) {
                showRootPanel();
                return;
            }
            if (!wanted(NfPowerOverlayService.this)) {
                stopSelf();
                return;
            }
            applyOverlayVisibility();
        });
        try {
            next.show();
        } catch (Throwable t) {
            if (menu == next) {
                menu = null;
                panel = null;
                menuVisible = false;
                returnToRootOnDismiss = false;
            }
            try { next.dismiss(); } catch (Throwable ignored) {}
            toast("无法显示悬浮窗菜单");
            if (!wanted(this)) stopSelf();
            else applyOverlayVisibility();
        }
    }

    private void cleanBackgroundMemory() {
        toast("正在清理内存…");
        final long started = android.os.SystemClock.uptimeMillis();
        NfMemoryCleaner.cleanAsync(this, message -> {
            long elapsed = android.os.SystemClock.uptimeMillis() - started;
            long wait = Math.max(0L, 350L - elapsed);
            if (wait > 0L) main.postDelayed(() -> toast(message), wait);
            else main.post(() -> toast(message));
        });
    }

    /**
     * 应用外没有前台 Activity，且系统通知常被关闭时普通 Toast 会被系统静默拦截；
     * 这里用同一个系统悬浮窗通道显示轻量提示条，保证「正在清理内存…」和清理结果可见。
     */
    private void toast(String message) {
        if (message == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> toast(message));
            return;
        }
        try {
            main.removeCallbacks(hideToast);
            if (toastView == null) {
                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setTextColor(0xffffffff);
                tv.setTextSize(14f);
                tv.setGravity(Gravity.CENTER);
                tv.setIncludeFontPadding(false);
                int hp = dp(12), vp = dp(7);
                tv.setPadding(hp, vp, hp, vp);
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(0xdd1b1f24);
                bg.setCornerRadius(dp(20));
                tv.setBackground(bg);
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                p.y = dp(96);
                tv.setText(message);
                wm.addView(tv, p);
                toastView = tv;
            } else {
                toastView.setText(message);
            }
            main.postDelayed(hideToast, 1800L);
        } catch (Throwable t) {
            try { android.widget.Toast.makeText(getApplicationContext(), message, android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        }
    }

    private void showSettingsMenu() {
        final NfPowerMenu.Host host = new NfPowerMenu.Host() {
            @Override public Context context() { return NfPowerOverlayService.this; }
            @Override public void toast(String message) { NfPowerOverlayService.this.toast(message); }
            @Override public void requestOverlayPermission(android.widget.Switch toggle) {
                NfPowerOverlayService.this.toast("请先授予悬浮窗权限");
            }
            @Override public void onPowerOverlayChanged(boolean enabled) {
                applyOverlayVisibility();
            }
            @Override public void onOverlayOutsideChanged(boolean enabled) {
                applyOverlayVisibility();
            }
            @Override public void onOverlayHeightChanged(int heightDp) {
                if (overlay != null) {
                    overlay.refreshForConfiguration();
                    overlay.post(NfPowerOverlayService.this::clampOverlayPosition);
                }
            }
        };
        try {
            openMenu(NfPowerMenu.createOutside(this, host), true);
        } catch (Throwable t) {
            toast("无法打开功耗浮标设置页");
        }
    }

    private void showAutoStartMenu() {
        WorkbenchDialog dialog = WorkbenchDialog.overlay(this, "自动保持", "开机自启，并持续守护以下项目，可分别开关", 420);
        dialog.switchRowLive(WorkbenchIcon.Kind.SHORTCUT, "悬浮球自动保持", null,
                NfScreenStrategy.bootFloating(this), (checked, sw) -> NfScreenStrategy.setBootFloating(this, checked));
        dialog.switchRowLive(WorkbenchIcon.Kind.PHYSICAL_SCREEN, "分辨率与屏幕方向保持", null,
                NfScreenStrategy.bootOrientation(this), (checked, sw) -> NfScreenStrategy.setBootOrientation(this, checked));
        dialog.switchRowLive(WorkbenchIcon.Kind.LIVE, "挂机模式自动保持", null,
                NfScreenStrategy.bootHang(this), (checked, sw) -> NfScreenStrategy.setBootHang(this, checked));
        dialog.switchRowLive(WorkbenchIcon.Kind.FPS, "帧数限制自动保持", null,
                NfScreenStrategy.bootFps(this), (checked, sw) -> NfScreenStrategy.setBootFps(this, checked));
        dialog.switchRowLive(WorkbenchIcon.Kind.LIVE, "省电模式自动保持", null,
                NfScreenStrategy.bootPower(this), (checked, sw) -> NfScreenStrategy.setBootPower(this, checked));
        dialog.action("完成", false, dialog::dismiss);
        openMenu(dialog, true);
    }

    private void showStrategyMenu() {
        try {
            NfResolutionPanel.showOverlay(this, d -> openMenu(d, true), null);
        } catch (Throwable t) {
            toast("无法打开屏幕策略");
        }
    }

    private void showPowerSaveMenu() {
        try {
            NfPowerSavePanel.showOverlay(this, d -> openMenu(d, true), null);
        } catch (Throwable t) {
            toast("无法打开省电模式");
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (overlay == null) return;
            boolean menuShowing = menu != null && menu.isShowing();
            if ((overlay.getVisibility() == android.view.View.VISIBLE || menuShowing) && !sampling) {
                sampling = true;
                sampler.execute(() -> {
                    PowerMonitorPolicy.RawSample raw = PowerSampler.sample(NfPowerOverlayService.this);
                    main.post(() -> {
                        sampling = false;
                        if (overlay == null) return;
                        monitor.record(raw);
                        overlay.render(monitor.latest());
                        if (panel != null && panel.dialog.isShowing()) {
                            panel.refreshPower(monitor.latest());
                            tickCount++;
                            if (tickCount % 8 == 0) panel.refreshMemory();
                        }
                    });
                });
            }
            main.postDelayed(this, PowerMonitorPolicy.INTERVAL_MS);
        }
    };

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_workbench)
                .setContentTitle("功耗悬浮球显示中")
                .setContentText("点按悬浮球回到纸飞工作台")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (overlay != null) {
            overlay.refreshForConfiguration();
            applyOverlayVisibility();
            overlay.post(this::clampOverlayPosition);
        }
        main.removeCallbacks(refreshMenuForConfig);
        main.postDelayed(refreshMenuForConfig, 250L);
    }

    @Override public void onDestroy() {
        active = false;
        if (menu != null && menu.isShowing()) {
            try { menu.dismiss(); } catch (Throwable ignored) {}
        }
        menu = null;
        menuVisible = false;
        if (current == this) current = null;
        main.removeCallbacks(tick);
        main.removeCallbacks(hideToast);
        main.removeCallbacks(refreshMenuForConfig);
        suppressRootOnDismiss = false;
        if (toastView != null) {
            try { wm.removeView(toastView); } catch (Throwable ignored) {}
            toastView = null;
        }
        sampling = false;
        if (overlay != null) {
            try { wm.removeView(overlay); } catch (Throwable ignored) {}
            overlay = null;
        }
        if (sampler != null) sampler.shutdownNow();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    private int dp(float v) { return WorkbenchUi.dp(this, v); }
    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }

    @Override public IBinder onBind(Intent intent) { return null; }
}
