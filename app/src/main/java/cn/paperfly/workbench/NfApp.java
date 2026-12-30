package cn.paperfly.workbench;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;

/**
 * 进程级容器：
 * - 分辨率默认仅本次开机生效：应用后 30 秒未确认自动恢复默认；确认后 10 分钟保护窗内，
 *   音量加/减、电源键、系统息屏、面板灭屏都恢复默认；
 * - 点「保留」后才允许在面板里设为永久生效：永久配置单独保存，重启时早启脚本先复位默认，
 *   再由开机接收器重下发并回读校验，失败自动恢复默认并关闭永久生效；
 * - 独立 root 守护（NfResolutionGuard）监控 App 死亡/卡死、按键、灭屏与窗口超时，
 *   App 进程死亡由守护立即复位；整机死机由开机早启脚本 + NfBootReceiver 兜底。
 */
public class NfApp extends Application {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 应用后不确认就自动恢复的时限（与界面小字一致）。 */
    static final long CONFIRM_MS = 30_000L;
    /** 确认后的保护窗口：10 分钟。 */
    static final long WATCH_MS = 10 * 60 * 1000L;
    private static Runnable pending;

    @Override public void onCreate() {
        super.onCreate();
        final Context app = getApplicationContext();
        registerResolutionRecoveryReceiver(app);
        try {
            getContentResolver().registerContentObserver(
                    android.provider.Settings.System.getUriFor("peak_refresh_rate"), false,
                    new android.database.ContentObserver(MAIN) {
                        @Override public void onChange(boolean selfChange) {
                            // 系统峰值刷新率变化会影响「留空=系统默认」与全局限帧是否生效，立即重算
                            try {
                                if (NfScreenStrategy.fpsLimitEnabled(app)) NfFpsLimit.applyAsync(app);
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable ignored) {}
        Thread init = new Thread(() -> {
            try { cleanupStaleRootHelpers(app); } catch (Throwable ignored) {}
            try { NfRoot.available(); } catch (Throwable ignored) {}
            try { recoverOnStart(app); } catch (Throwable ignored) {}
            try { NfScreenStrategy.repairHangState(app); } catch (Throwable ignored) {}
            try { NfFpsLimit.reconcile(app); } catch (Throwable ignored) {}
            try { NfKeepService.sync(app); } catch (Throwable ignored) {}
        }, "nf-root-init");
        init.setDaemon(true);
        init.start();
    }

    /** 若没有新版本 helper 持有单实例锁，顺手清掉旧版本或卡死残留的 helper 进程。 */
    private static void cleanupStaleRootHelpers(Context app) {
        File dir = app.getFilesDir();
        if (dir == null) return;
        if (!dir.exists()) dir.mkdirs();
        File lockFile = new File(dir, "nf_root_helper.lock");
        RandomAccessFile raf = null;
        FileChannel channel = null;
        FileLock lock = null;
        try {
            raf = new RandomAccessFile(lockFile, "rw");
            channel = raf.getChannel();
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException busy) {
                lock = null;
            }
            if (lock == null) return;
            NfRoot.exec("for d in /proc/[0-9]*; do "
                    + "IFS= read -r n < \"$d/cmdline\" 2>/dev/null; "
                    + "case \"$n\" in paperfly_workbench_root*|paperfly_workbench_server*) "
                    + "kill -9 \"${d#/proc/}\" 2>/dev/null;; esac; done; echo NF_CLEAN_DONE");
        } catch (Throwable ignored) {
        } finally {
            if (lock != null) try { lock.release(); } catch (Throwable ignored) {}
            if (channel != null) try { channel.close(); } catch (Throwable ignored) {}
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    /** 进程重启时，上一次会话已经不安全（Activity 重建不会重启进程）；一律回默认并清状态。永久生效模式则跳过。 */
    private static void recoverOnStart(Context app) {
        if (NfResolution.isPermanentEnabled(app)) {
            NfResolution.log(app, "startup-skip permanent active");
            return;
        }
        if (!NfResolution.hasResolutionSession(app)) {
            NfResolutionGuard.stop(app, true);
            NfResolutionGuard.clearPermanentMarker(app);
            return;
        }
        NfResolution.log(app, "startup-recover: found stale resolution session, reset default");
        synchronized (NfResolution.OP_LOCK) {
            NfResolutionGuard.stop(app, false);
            NfResolution.resetDefaultAndVerify(app, "startup-recover");
            NfResolutionGuard.stop(app, true);
            NfResolution.clearResolutionPrefs(app);
            NfResolutionGuard.clearPermanentMarker(app);
        }
    }

    /** 系统息屏 / 关机在 App 存活时立即恢复默认；App 死了由 root 守护兜底。 */
    private static void registerResolutionRecoveryReceiver(Context app) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent == null ? null : intent.getAction();
                String reason = null;
                if (Intent.ACTION_SCREEN_OFF.equals(action)) reason = "screen-off";
                else if (Intent.ACTION_SHUTDOWN.equals(action)) reason = "shutdown";
                if (reason == null || NfResolution.isPermanentEnabled(app)
                        || !NfResolution.hasResolutionSession(app)) return;
                resetByTrigger(app, reason, true);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SHUTDOWN);
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
            else app.registerReceiver(r, f);
        } catch (Throwable ignored) {}
    }

    /** 应用分辨率和 DPI；size 形如 "720x1280"，空 = 设备默认。不写持久配置。 */
    static void applyResolution(Context context, String size, String dpi) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        final String safeSize = size == null ? "" : size;
        final String safeDpi = dpi == null ? "" : dpi;
        final long until = System.currentTimeMillis() + CONFIRM_MS;
        prefs.edit()
                .remove("res_size").remove("res_dpi").remove("prev_wm")
                .remove("res_perm_enabled").remove("res_perm_size").remove("res_perm_dpi")
                .remove("res_active_size").remove("res_active_dpi")
                .putString("pending_size", safeSize)
                .putString("pending_dpi", safeDpi)
                .putBoolean("res_session_active", false)
                .putLong("res_session_until", 0L)
                .putString("res_boot_id", NfResolution.bootId())
                .putLong("pending_until", until)
                .apply();
        cancel();
        NfResolution.log(app, "apply-request size=" + safeSize + " dpi=" + safeDpi);
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                NfResolutionGuard.clearPermanentMarker(app);
                // 保险前置：独立 root 守护没起来，绝不动 wm
                boolean guardOk = NfResolutionGuard.start(app, until, (int) (WATCH_MS / 1000L));
                if (!guardOk) {
                    NfResolution.clearResolutionPrefs(app);
                    NfResolution.log(app, "apply-abort guard-start-failed");
                    toast(app, "安全守护启动失败，未修改分辨率");
                    return;
                }
                String err = NfResolution.apply(safeSize, safeDpi);
                try { Thread.sleep(700L); } catch (Throwable ignored) {}
                NfResolution.State after = NfResolution.read();
                boolean ok = after != null && after.ok;
                if (ok && !safeSize.isEmpty() && !after.sizeForced) ok = false;
                if (ok && !safeDpi.isEmpty() && !after.dpiForced) ok = false;
                NfResolution.log(app, "apply-done ok=" + ok + " err=" + (err == null ? "" : err.replace('\n', ' '))
                        + " actual=" + (after == null ? "null" : (after.w + "x" + after.h + "@" + after.dpi
                        + " forced=" + after.sizeForced + "/" + after.dpiForced)));
                if (!ok) {
                    NfResolution.resetDefaultAndVerify(app, "apply-verify-failed");
                    NfResolutionGuard.stop(app, true);
                    NfResolution.clearResolutionPrefs(app);
                    toast(app, "分辨率未生效，已恢复默认");
                    NfKeepService.sync(app);
                    return;
                }
                MAIN.post(() -> {
                    long still = prefs.getLong("pending_until", 0L);
                    if (still == until) schedule(app, CONFIRM_MS);
                });
                NfKeepService.sync(app);
            }
        }, "nf-resize").start();
    }

    /** 确认保留：只保持到本次关机/重启，不再写持久配置；并开启 10 分钟保护窗。 */
    static void confirm(Context context) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        final String size = prefs.getString("pending_size", "");
        final String dpi = prefs.getString("pending_dpi", "");
        final boolean active = !size.isEmpty() || !dpi.isEmpty();
        final long now = System.currentTimeMillis();
        final long until = now + WATCH_MS;
        prefs.edit()
                .remove("res_size").remove("res_dpi")
                .remove("res_perm_enabled").remove("res_perm_size").remove("res_perm_dpi")
                .remove("pending_until").remove("pending_size").remove("pending_dpi").remove("prev_wm")
                .putString("res_active_size", active ? size : "")
                .putString("res_active_dpi", active ? dpi : "")
                .putBoolean("res_session_active", active)
                .putLong("res_session_until", active ? until : 0L)
                .putString("res_boot_id", NfResolution.bootId())
                .apply();
        cancel();
        NfResolution.log(app, "confirm active=" + active + " size=" + size + " dpi=" + dpi);
        if (!active) {
            resetByTrigger(app, "confirm-default", false);
            return;
        }
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                NfResolutionGuard.clearPermanentMarker(app);
                int remain = (int) Math.max(5L, (until - System.currentTimeMillis()) / 1000L);
                boolean guardOk = NfResolutionGuard.start(app, 0L, remain);
                if (!guardOk) {
                    NfResolution.resetDefaultAndVerify(app, "confirm-guard-failed");
                    NfResolutionGuard.stop(app, true);
                    NfResolution.clearResolutionPrefs(app);
                    NfResolution.log(app, "confirm-abort guard-start-failed -> reset default");
                    toast(app, "安全守护启动失败，已恢复默认分辨率");
                    NfResolutionPanel.refreshPermanentState();
                    NfKeepService.sync(app);
                    return;
                }
                toast(app, "已保留 · 仅本次开机生效");
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-res-confirm").start();
    }

    /** 仅在当前已应用并点击「保留」后允许：把当前规格设为永久生效。 */
    static void setPermanent(Context context) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        if (!NfResolution.isRetainedSession(app)) {
            toast(app, "请先应用并点击保留，再设永久生效");
            NfResolutionPanel.refreshPermanentState();
            return;
        }
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                if (!NfResolution.isRetainedSession(app)) {
                    toast(app, "请先应用并点击保留，再设永久生效");
                    NfResolutionPanel.refreshPermanentState();
                    return;
                }
                final String size = prefs.getString("res_active_size", "");
                final String dpi = prefs.getString("res_active_dpi", "");
                if (size.isEmpty() && dpi.isEmpty()) {
                    toast(app, "当前规格无效，请重新应用并保留");
                    return;
                }
                NfResolution.State st = NfResolution.read();
                if (st == null || !st.ok || !NfResolution.matches(st, size, dpi)) {
                    NfResolution.log(app, "permanent-abort current-mismatch size=" + size + " dpi=" + dpi);
                    toast(app, "当前分辨率与已保留规格不一致，请重新应用并保留");
                    return;
                }
                boolean markerOk = NfResolutionGuard.enablePermanent(app, size, dpi);
                if (!markerOk) {
                    NfResolution.log(app, "permanent-abort marker-write-failed");
                    toast(app, "永久生效写入失败，请检查 Root 后重试");
                    return;
                }
                prefs.edit()
                        .putBoolean("res_perm_enabled", true)
                        .putString("res_perm_size", size)
                        .putString("res_perm_dpi", dpi)
                        .putString("res_active_size", size)
                        .putString("res_active_dpi", dpi)
                        .remove("res_session_active").remove("res_session_until").remove("res_boot_id")
                        .remove("pending_until").remove("pending_size").remove("pending_dpi").remove("prev_wm")
                        .apply();
                cancel();
                NfResolutionGuard.stop(app, true); // 结束 10 分钟保护窗；永久标记独立保留
                NfResolution.log(app, "permanent-enable size=" + size + " dpi=" + dpi);
                toast(app, "已设为永久生效");
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-res-perm-on").start();
    }

    /** 取消永久生效：下次开机恢复默认，本次保持并重新进入仅本次开机的保护窗。 */
    static void cancelPermanent(Context context) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        if (!NfResolution.isPermanentEnabled(app)) {
            NfResolutionPanel.refreshPermanentState();
            return;
        }
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                if (!NfResolution.isPermanentEnabled(app)) {
                    NfResolutionPanel.refreshPermanentState();
                    return;
                }
                String size = prefs.getString("res_active_size", prefs.getString("res_perm_size", ""));
                String dpi = prefs.getString("res_active_dpi", prefs.getString("res_perm_dpi", ""));
                NfResolutionGuard.clearPermanentMarker(app);
                if (size.isEmpty() && dpi.isEmpty()) {
                    NfResolution.resetDefaultAndVerify(app, "perm-cancel-empty");
                    NfResolutionGuard.stop(app, true);
                    NfResolution.clearResolutionPrefs(app);
                    toast(app, "已取消永久生效");
                    NfResolutionPanel.refreshPermanentState();
                    NfKeepService.sync(app);
                    return;
                }
                final long until = System.currentTimeMillis() + WATCH_MS;
                prefs.edit()
                        .remove("res_perm_enabled").remove("res_perm_size").remove("res_perm_dpi")
                        .putString("res_active_size", size)
                        .putString("res_active_dpi", dpi)
                        .putBoolean("res_session_active", true)
                        .putLong("res_session_until", until)
                        .putString("res_boot_id", NfResolution.bootId())
                        .apply();
                int remain = (int) Math.max(5L, (until - System.currentTimeMillis()) / 1000L);
                boolean guardOk = NfResolutionGuard.start(app, 0L, remain);
                if (!guardOk) {
                    NfResolution.resetDefaultAndVerify(app, "perm-cancel-guard-failed");
                    NfResolutionGuard.stop(app, true);
                    NfResolution.clearResolutionPrefs(app);
                    NfResolution.log(app, "perm-cancel-abort guard-start-failed -> reset default");
                    toast(app, "安全守护启动失败，已恢复默认分辨率");
                } else {
                    NfResolution.log(app, "permanent-cancel size=" + size + " dpi=" + dpi);
                    toast(app, "已取消永久生效：本次仍保留，重启恢复默认");
                }
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-res-perm-off").start();
    }

    /** 立即恢复默认（超时、用户点立即恢复、确认失败等）。 */
    static void undo(Context context) {
        final Context app = context.getApplicationContext();
        cancel();
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                NfResolutionGuard.stop(app, false);
                NfResolution.resetDefaultAndVerify(app, "manual-undo");
                NfResolutionGuard.stop(app, true);
                NfResolution.clearResolutionPrefs(app);
                NfResolutionGuard.clearPermanentMarker(app);
                toast(app, "分辨率已恢复默认");
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-resize-undo").start();
    }

    static void clearOverride(Context context) {
        final Context app = context.getApplicationContext();
        cancel();
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                NfResolutionGuard.stop(app, false);
                NfResolution.resetDefaultAndVerify(app, "manual-reset");
                NfResolutionGuard.stop(app, true);
                NfResolution.clearResolutionPrefs(app);
                NfResolutionGuard.clearPermanentMarker(app);
                toast(app, "已回到物理分辨率");
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-resize-reset").start();
    }

    /** 保护窗内任意触发事件统一走这里：先停守护，再复位校验，清状态。 */
    static void resetByTrigger(final Context context, final String reason, final boolean showToast) {
        final Context app = context.getApplicationContext();
        if ("pending-timeout".equals(reason)) {
            SharedPreferences p = app.getSharedPreferences(NfRoot.PREFS, 0);
            if (p.getLong("pending_until", 0L) <= 0L) return;
        }
        new Thread(() -> {
            synchronized (NfResolution.OP_LOCK) {
                NfResolution.log(app, "trigger reason=" + reason);
                NfResolutionGuard.stop(app, false);
                boolean ok = NfResolution.resetDefaultAndVerify(app, reason);
                NfResolutionGuard.stop(app, true);
                NfResolution.clearResolutionPrefs(app);
                NfResolutionGuard.clearPermanentMarker(app);
                if (showToast) {
                    String txt = ok ? ("已恢复默认（" + reasonText(reason) + "）")
                            : "恢复默认失败，请手动重启设备";
                    toast(app, txt);
                }
                NfResolutionPanel.refreshPermanentState();
                NfKeepService.sync(app);
            }
        }, "nf-res-trigger").start();
    }

    static String reasonText(String reason) {
        if (reason == null) return "保护触发";
        if ("key-vol-down".equals(reason)) return "音量减";
        if ("key-vol-up".equals(reason)) return "音量加";
        if ("key-power".equals(reason)) return "电源键";
        if ("screen-off".equals(reason)) return "系统息屏";
        if (reason.startsWith("display-off")) return "面板灭屏";
        if ("pending-timeout".equals(reason)) return "30 秒未确认";
        if ("app-gone".equals(reason)) return "应用异常退出";
        if ("shutdown".equals(reason)) return "关机/重启";
        if ("startup-recover".equals(reason)) return "应用重启恢复";
        if ("boot-marker".equals(reason) || "boot-legacy".equals(reason)) return "开机恢复";
        if ("boot-escape".equals(reason)) return "开机音量减";
        return reason;
    }

    private static void schedule(final Context app, long delay) {
        cancel();
        pending = () -> {
            pending = null;
            SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
            if (prefs.getLong("pending_until", 0L) <= 0L) return;
            resetByTrigger(app, "pending-timeout", true);
        };
        MAIN.postDelayed(pending, Math.max(0L, delay));
    }

    private static void cancel() {
        if (pending != null) {
            MAIN.removeCallbacks(pending);
            pending = null;
        }
    }

    private static void toast(final Context app, final String text) {
        MAIN.post(() -> {
            try { Toast.makeText(app, text, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
        });
    }
}