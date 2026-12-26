package cn.paperfly.workbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 系统级挂机策略前台服务：A 黑幕假息屏 / B 面板伪息屏 / C 只保持 CPU（按系统时间息屏）。
 */
public class NfHangService extends Service {
    static final String ACTION_ON = "cn.paperfly.workbench.nf.action.HANG_ON";
    static final String ACTION_REAPPLY = "cn.paperfly.workbench.nf.action.HANG_REAPPLY";
    static final String ACTION_OFF = "cn.paperfly.workbench.nf.action.HANG_OFF";
    private static final String CHANNEL = "nf_hang";
    private static final int NOTIF_ID = 20261204;
    private static final long HANG_CHECK_MS = 10000L;
    private static volatile boolean running;

    private final Object lock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private WindowManager wm;
    private PowerManager.WakeLock wake;
    private View standby;
    private volatile boolean standbyShowing;
    private volatile String activeMode = "";
    private long standbyLastTap;
    private long lastEnforce;

    static boolean isRunning() {
        return running;
    }

    static void start(Context c) {
        Intent i = new Intent(c, NfHangService.class).setAction(ACTION_ON);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {}
    }

    static void stop(Context c) {
        Intent i = new Intent(c, NfHangService.class).setAction(ACTION_OFF);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        worker = Executors.newSingleThreadExecutor();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nf:hang");
            wake.setReferenceCounted(false);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "屏幕策略", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("系统级挂机策略运行状态");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        startForeground(NOTIF_ID, notification("准备中"));
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenR, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenR, f);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // 每次 startForegroundService 都必须有对应的 startForeground；重复下发 ON/OFF 也先满足前台要求，避免 5 秒超时崩溃。
        try { startForeground(NOTIF_ID, notification("准备中")); } catch (Throwable ignored) {}
        final String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_REAPPLY;
        worker.execute(() -> handleAction(action));
        return START_STICKY;
    }

    private void handleAction(String action) {
        synchronized (lock) {
            if (ACTION_OFF.equals(action)) {
                if (!activeMode.isEmpty()) exitInternal(false);
                else {
                    main.removeCallbacks(hangWatch);
                    runOnMainSync(this::removeStandbyMain);
                    NfScreenStrategy.restoreHangSettings(this);
                    releaseWake();
                    stopForegroundNow();
                }
                main.post(this::stopSelf);
                return;
            }
            if (!NfScreenStrategy.enabled(this) || NfScreenStrategy.D.equals(NfScreenStrategy.mode(this))) {
                if (!activeMode.isEmpty()) exitInternal(false);
                else NfScreenStrategy.restoreHangSettings(this);
                main.post(this::stopSelf);
                return;
            }
            applyModeInternal(NfScreenStrategy.mode(this));
        }
    }

    private void applyModeInternal(String mode) {
        if (!activeMode.isEmpty()) exitInternal(true);
        if (NfScreenStrategy.A.equals(mode)) {
            NfScreenStrategy.applyHangSettings(this);
            if (!Settings.canDrawOverlays(this)) {
                fail("A 黑幕假息屏需要悬浮窗权限");
                return;
            }
            activeMode = NfScreenStrategy.A;
            NfScreenStrategy.prepareBlackNav(this);
            runOnMainSync(this::showStandbyMain);
            if (!standbyShowing) {
                activeMode = "";
                fail("无法显示黑幕，请检查悬浮窗权限");
                return;
            }
            launchBlackHost();
            acquireWake();
            updateNotification(mode);
            scheduleHangWatch();
            toast("A 黑幕假息屏已开启，双击黑幕退出");
        } else if (NfScreenStrategy.B.equals(mode)) {
            NfScreenStrategy.applyHangSettings(this);
            if (!NfRoot.available()) {
                fail("B 面板伪息屏需要 Root 权限");
                return;
            }
            activeMode = NfScreenStrategy.B;
            String out = NfRoot.exec(powerCmd(0));
            if (out == null || !out.contains("OK")) {
                activeMode = "";
                fail("B 面板伪息屏启动失败：" + brief(out));
                return;
            }
            acquireWake();
            updateNotification(mode);
            lastEnforce = 0;
            scheduleHangWatch();
            toast("B 面板伪息屏已开启，按电源键恢复");
        } else {
            // C 只保持 CPU：不改系统超时/亮度/stay_on，不强制灭屏；按系统时间或电源键正常息屏/亮屏。
            NfScreenStrategy.restoreScreenSettings(this);
            activeMode = NfScreenStrategy.C;
            acquireWake();
            updateNotification(mode);
            scheduleHangWatch();
            toast("C 系统真息屏已开启：按系统时间息屏，按电源键不关策略");
        }
    }

    private void scheduleHangWatch() {
        main.removeCallbacks(hangWatch);
        main.postDelayed(hangWatch, HANG_CHECK_MS);
    }

    private void exitInternal(boolean keepEnabled) {
        String mode = activeMode;
        activeMode = "";
        main.removeCallbacks(hangWatch);
        runOnMainSync(() -> {
            removeStandbyMain();
            NfBlackHostActivity.finishIfRunning();
        });
        if (NfScreenStrategy.A.equals(mode)) NfScreenStrategy.restoreBlackNav(this);
        if (NfScreenStrategy.B.equals(mode)) {
            NfRoot.exec(powerCmd(2) + "; input keyevent 224");
        }
        if (!keepEnabled) {
            NfScreenStrategy.restoreHangSettings(this);
            releaseWake();
            stopForegroundNow();
        }
    }

    private void exitByUser() {
        synchronized (lock) {
            if (activeMode.isEmpty()) return;
            exitInternal(false);
            main.post(this::stopSelf);
        }
    }

    private void fail(String message) {
        activeMode = "";
        main.removeCallbacks(hangWatch);
        runOnMainSync(() -> {
            removeStandbyMain();
            NfBlackHostActivity.finishIfRunning();
        });
        NfScreenStrategy.restoreHangSettings(this);
        releaseWake();
        toast(message);
        stopForegroundNow();
        main.post(this::stopSelf);
    }

    private String powerCmd(int mode) {
        return "/system/bin/app_process -Djava.class.path=" + getPackageCodePath()
                + " /system/bin cn.paperfly.workbench.NfPowerOff " + mode;
    }

    private static boolean isErr(String out) {
        if (out == null) return true;
        String t = out.trim();
        return t.startsWith("ERR") || t.contains("Exception") || t.contains("Error")
                || t.contains("Permission denied") || t.contains("not found");
    }

    private static String brief(String out) {
        if (out == null) return "";
        String t = out.trim().replace('\n', ' ');
        return t.length() > 48 ? t.substring(0, 48) : t;
    }

    private void acquireWake() {
        try { if (wake != null && !wake.isHeld()) wake.acquire(); } catch (Throwable ignored) {}
    }

    private void releaseWake() {
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) {}
    }

    private void stopForegroundNow() {
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
    }

    // ---------- 通知 ----------

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_workbench)
                .setContentTitle("屏幕策略运行中")
                .setContentText(text)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotification(String mode) {
        final String text;
        if (NfScreenStrategy.A.equals(mode)) text = "A 黑幕假息屏 · 双击黑幕退出";
        else if (NfScreenStrategy.B.equals(mode)) text = "B 面板伪息屏 · 按电源键恢复";
        else text = "C 系统真息屏 · 按系统时间息屏，按电源键不关策略";
        main.post(() -> {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIF_ID, notification(text));
            } catch (Throwable ignored) {}
        });
    }

    // ---------- A 黑幕假息屏 ----------

    private void showStandbyMain() {
        if (standby != null) { standbyShowing = true; return; }
        FrameLayout v = new FrameLayout(this);
        v.setBackgroundColor(0xFF000000);
        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) return true;
            if (a == MotionEvent.ACTION_UP) {
                long now = SystemClock.uptimeMillis();
                if (now - standbyLastTap < 450L) {
                    standbyLastTap = 0;
                    if (worker != null) worker.execute(this::exitByUser);
                } else {
                    standbyLastTap = now;
                    toast("再点一次恢复屏幕");
                }
            }
            return true;
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.screenBrightness = 0.0f;
        if (Build.VERSION.SDK_INT >= 30) {
            try { lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS; }
            catch (Throwable ignored) {}
            try { lp.setFitInsetsTypes(0); } catch (Throwable ignored) {}
            try { lp.setFitInsetsSides(0); } catch (Throwable ignored) {}
            try { lp.setFitInsetsIgnoringVisibility(true); } catch (Throwable ignored) {}
        } else {
            try { lp.layoutInDisplayCutoutMode = 1; } catch (Throwable ignored) {}
        }
        try {
            wm.addView(v, lp);
            standby = v;
            standbyShowing = true;
        } catch (Throwable t) {
            standby = null;
            standbyShowing = false;
        }
    }

    private void removeStandbyMain() {
        if (standby != null) {
            try { wm.removeView(standby); } catch (Throwable ignored) {}
            standby = null;
        }
        standbyShowing = false;
    }

    /** 拉起只负责隐藏系统栏的透明宿主 Activity，让 A 档黑幕真正覆盖导航栏/状态栏。 */
    private void launchBlackHost() {
        try {
            Intent i = new Intent(this, NfBlackHostActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            startActivity(i);
        } catch (Throwable ignored) {}
    }

    // ---------- A/B/C 挂机息屏定时检查 ----------

    private final Runnable hangWatch = new Runnable() {
        @Override public void run() {
            if (activeMode.isEmpty()) return;
            worker.execute(NfHangService.this::checkHang);
            main.postDelayed(this, HANG_CHECK_MS);
        }
    };

    private void checkHang() {
        String mode = activeMode;
        if (mode.isEmpty()) return;
        if (NfScreenStrategy.C.equals(mode)) {
            // C 只保持 CPU：系统按原超时/电源键正常息屏、亮屏不退出、不重写任何系统屏幕设置。
            acquireWake();
            return;
        }
        // A/B 定时重新钉住挂机系统设置，防止超时/亮度被系统或其它应用改回。
        NfScreenStrategy.applyHangSettings(this);
        if (NfScreenStrategy.A.equals(mode)) {
            runOnMainSync(() -> {
                if (!NfScreenStrategy.A.equals(activeMode)) return;
                if (standby == null || !standbyShowing || !standby.isAttachedToWindow()) {
                    removeStandbyMain();
                    showStandbyMain();
                }
            });
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) NfRoot.exec("input keyevent 224");
        } else if (NfScreenStrategy.B.equals(mode)) {
            String out = NfRoot.exec("lit=0; for f in /sys/class/backlight/*/bl_power; do [ -r \"$f\" ] || continue; "
                    + "read x < \"$f\" 2>/dev/null; case \"$x\" in ''|*[!0-9]*) continue ;; esac; "
                    + "[ \"$x\" -eq 0 ] && lit=1; done; echo $lit");
            if (!panelLitOutput(out)) return;
            synchronized (lock) {
                if (!NfScreenStrategy.B.equals(activeMode)) return;
                long now = SystemClock.uptimeMillis();
                if (now - lastEnforce < 1200L) return;
                lastEnforce = now;
                NfRoot.exec(powerCmd(0));
            }
        }
    }

    private static boolean panelLitOutput(String out) {
        if (out == null) return false;
        String[] ls = out.trim().split("\\r?\\n");
        for (int i = ls.length - 1; i >= 0; i--) {
            try { return Integer.parseInt(ls[i].trim()) > 0; } catch (Throwable ignored) {}
        }
        return false;
    }

    // ---------- 亮灭屏广播 ----------

    private final BroadcastReceiver screenR = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String action = i != null ? i.getAction() : null;
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                if (NfScreenStrategy.B.equals(activeMode)) {
                    worker.execute(() -> {
                        String out = NfRoot.exec("dumpsys power | grep -m1 mLastSleepReason");
                        boolean powerKey = out != null && out.toLowerCase().contains("power_button");
                        if (powerKey) worker.execute(NfHangService.this::exitByUser);
                    });
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                // C 档按电源键亮屏不关闭策略；仅 B 档保持旧的亮屏退出行为。
                if (NfScreenStrategy.B.equals(activeMode)) {
                    worker.execute(NfHangService.this::exitByUser);
                }
            }
        }
    };

    // ---------- 工具 ----------

    private void runOnMainSync(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) { r.run(); return; }
        CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> { try { r.run(); } finally { latch.countDown(); } });
        try { latch.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    private void toast(final String s) {
        main.post(() -> {
            try { Toast.makeText(NfHangService.this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        });
    }

    @Override public void onDestroy() {
        running = false;
        try { unregisterReceiver(screenR); } catch (Throwable ignored) {}
        main.removeCallbacks(hangWatch);
        removeStandbyMain();
        NfBlackHostActivity.finishIfRunning();
        releaseWake();
        final String mode = activeMode;
        activeMode = "";
        if (!mode.isEmpty()) {
            new Thread(() -> {
                if (NfScreenStrategy.B.equals(mode)) NfRoot.exec(powerCmd(2) + "; input keyevent 224");
                NfScreenStrategy.restoreHangSettings(NfHangService.this);
            }, "nf-hang-destroy").start();
        }
        if (worker != null) worker.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}