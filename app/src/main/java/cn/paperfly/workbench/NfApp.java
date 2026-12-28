package cn.paperfly.workbench;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;

/**
 * 进程级容器：分辨率改动的 30 秒回滚计时器挂在这里，
 * 这样改分辨率引起的 Activity 重建不会把倒计时弄丢。
 */
public class NfApp extends Application {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 应用后不确认就自动恢复的时限（与界面小字一致）。 */
    static final long CONFIRM_MS = 30_000L;
    /** 保留后的音量减自救窗口：10 分钟。 */
    static final long WATCH_MS = 10 * 60 * 1000L;
    private static Runnable pending;

    @Override public void onCreate() {
        super.onCreate();
        recoverIfExpired(this);
        final Context app = getApplicationContext();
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

    /** 应用分辨率和 DPI；size 形如 "720x1280"，空 = 设备默认。 */
    static void applyResolution(Context context, String size, String dpi) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        final String safeSize = size == null ? "" : size;
        final String safeDpi = dpi == null ? "" : dpi;
        long until = System.currentTimeMillis() + CONFIRM_MS;
        prefs.edit()
                .putString("pending_size", safeSize)
                .putString("pending_dpi", safeDpi)
                .putLong("pending_until", until)
                .apply();
        new Thread(() -> {
            if (!prefs.contains("prev_wm")) {
                prefs.edit().putString("prev_wm", NfResolution.snapshot(NfResolution.read())).apply();
            }
            NfResolution.apply(safeSize, safeDpi);
        }, "nf-resize").start();
        schedule(app, CONFIRM_MS);
        NfKeepService.sync(app);
    }

    /** 确认保留：写入持久配置（开机重下发），并开启 10 分钟音量减自救。 */
    static void confirm(Context context) {
        final Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        String size = prefs.getString("pending_size", "");
        String dpi = prefs.getString("pending_dpi", "");
        prefs.edit().putString("res_size", size).putString("res_dpi", dpi)
                .remove("pending_until").remove("prev_wm")
                .remove("pending_size").remove("pending_dpi").apply();
        cancel();
        if (!size.isEmpty() || !dpi.isEmpty()) startVolWatch(app);
        else stopVolWatch(app);
        NfKeepService.sync(app);
    }

    /** 立即恢复到应用前的状态（超时自动调用）。 */
    static void undo(Context context) {
        final Context app = context.getApplicationContext();
        cancel();
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        final String prev = prefs.getString("prev_wm", null);
        prefs.edit().remove("pending_until").remove("prev_wm")
                .remove("pending_size").remove("pending_dpi").apply();
        new Thread(() -> {
            if (prev != null && !prev.isEmpty()) NfResolution.restore(prev);
            else NfResolution.apply("", "");
            MAIN.post(() -> Toast.makeText(app, "分辨率已撤销", Toast.LENGTH_SHORT).show());
        }, "nf-resize-undo").start();
        NfKeepService.sync(app);
    }

    static void clearOverride(Context context) {
        final Context app = context.getApplicationContext();
        cancel();
        stopVolWatch(app);
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        prefs.edit().remove("pending_until").remove("prev_wm").remove("pending_size")
                .remove("pending_dpi").remove("res_size").remove("res_dpi").apply();
        new Thread(() -> {
            NfResolution.apply("", "");
            MAIN.post(() -> Toast.makeText(app, "已回到物理分辨率", Toast.LENGTH_SHORT).show());
        }, "nf-resize-reset").start();
        NfKeepService.sync(app);
    }

    private static void schedule(Context app, long delay) {
        cancel();
        pending = () -> {
            pending = null;
            SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
            String prev = prefs.getString("prev_wm", null);
            prefs.edit().remove("pending_until").remove("prev_wm")
                    .remove("pending_size").remove("pending_dpi").apply();
            new Thread(() -> {
                if (prev != null && !prev.isEmpty()) NfResolution.restore(prev);
                else NfResolution.apply("", "");
                MAIN.post(() -> Toast.makeText(app, "30 秒内未确认，分辨率已自动撤销", Toast.LENGTH_LONG).show());
            }, "nf-resize-rollback").start();
        };
        MAIN.postDelayed(pending, delay);
    }

    private static void cancel() {
        if (pending != null) {
            MAIN.removeCallbacks(pending);
            pending = null;
        }
    }

    private static void recoverIfExpired(Context app) {
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        long until = prefs.getLong("pending_until", 0L);
        if (until <= 0) return;
        if (until > System.currentTimeMillis()) {
            schedule(app, until - System.currentTimeMillis());
        } else {
            String prev = prefs.getString("prev_wm", null);
            prefs.edit().remove("pending_until").remove("prev_wm")
                    .remove("pending_size").remove("pending_dpi").apply();
            new Thread(() -> {
                if (prev != null && !prev.isEmpty()) NfResolution.restore(prev);
                else NfResolution.apply("", "");
            }, "nf-resize-recover").start();
        }
    }

    // ---------- 音量减连按 5 次自救（轻量 shell + getevent 守护，不再起 app_process） ----------

    private static final String VOLWATCH_SCRIPT = "#!/system/bin/sh\n"
            + "window=${1:-600}\n"
            + "fifo=\"/data/local/tmp/nf_vw.$$\"\n"
            + "rm -f \"$fifo\"\n"
            + "mkfifo \"$fifo\" 2>/dev/null || exit 0\n"
            + "gp=\n"
            + "stop_listener() {\n"
            + "  if [ -n \"$gp\" ]; then\n"
            + "    pkill -P \"$gp\" 2>/dev/null\n"
            + "    kill \"$gp\" 2>/dev/null\n"
            + "    gp=\n"
            + "  fi\n"
            + "}\n"
            + "cleanup() { stop_listener; rm -f \"$fifo\"; }\n"
            + "trap 'cleanup' EXIT\n"
            + "trap 'exit 0' TERM INT HUP\n"
            + "timeout \"$window\" getevent -l > \"$fifo\" 2>/dev/null &\n"
            + "gp=$!\n"
            + "hits=0\n"
            + "last=0\n"
            + "while IFS= read -r line; do\n"
            + "  case \"$line\" in\n"
            + "    *KEY_VOLUMEDOWN*' DOWN '*)\n"
            + "      t=$(date +%H%M%S%3N)\n"
            + "      now=$((10#$t))\n"
            + "      gap=$((now - last))\n"
            + "      if [ \"$last\" -gt 0 ] && [ \"$gap\" -ge 0 ] && [ \"$gap\" -le 700 ]; then\n"
            + "        hits=$((hits + 1))\n"
            + "      else\n"
            + "        hits=1\n"
            + "      fi\n"
            + "      last=$now\n"
            + "      if [ \"$hits\" -ge 5 ]; then\n"
            + "        stop_listener\n"
            + "        wm size reset\n"
            + "        wm density reset\n"
            + "        i=0\n"
            + "        while [ \"$i\" -lt 5 ]; do\n"
            + "          input keyevent 24\n"
            + "          i=$((i + 1))\n"
            + "        done\n"
            + "        am broadcast -a cn.paperfly.workbench.nf.action.VOL_RESET -n cn.paperfly.workbench.nf/cn.paperfly.workbench.NfVolResetReceiver --user 0 >/dev/null 2>&1\n"
            + "        break\n"
            + "      fi\n"
            + "      ;;\n"
            + "  esac\n"
            + "done < \"$fifo\"\n"
            + "cleanup\n";

    static void startVolWatch(Context context) {
        final Context app = context.getApplicationContext();
        final int sec = (int) (WATCH_MS / 1000L);
        final File script = new File(app.getFilesDir(), "nf_volwatch.sh");
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(VOLWATCH_SCRIPT.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return;
        }
        final String path = script.getAbsolutePath().replace("'", "");
        final String cmd = "pkill -f '[c]n.paperfly.workbench.NfVolWatchTask' 2>/dev/null\n"
                + "pkill -f '[n]f_volwatch.sh' 2>/dev/null\n"
                + "chmod 700 '" + path + "' 2>/dev/null\n"
                + "nohup sh '" + path + "' " + sec
                + " >/dev/null 2>&1 </dev/null &\necho PF_VOLW_BG_OK";
        new Thread(() -> NfRoot.exec(cmd), "nf-volw").start();
    }

    static void stopVolWatch(Context context) {
        new Thread(() -> NfRoot.exec("pkill -f '[c]n.paperfly.workbench.NfVolWatchTask' 2>/dev/null; "
                + "pkill -f '[n]f_volwatch.sh' 2>/dev/null; echo 1"), "nf-volw-stop").start();
    }
}