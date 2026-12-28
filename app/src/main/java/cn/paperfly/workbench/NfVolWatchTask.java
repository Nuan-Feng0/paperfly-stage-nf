package cn.paperfly.workbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 音量减连按复位守护（Root，app_process 拉起，逻辑沿用 NF 双开挂机 VolWatchTask）。
 * 窗口内连按 5 次音量减：恢复默认分辨率 / DPI，补回音量，并通知 App 清掉持久配置。
 *
 * 用法：app_process -Djava.class.path=<apk> /system/bin cn.paperfly.workbench.NfVolWatchTask <秒>
 */
public class NfVolWatchTask {
    private static final int KEY_VOLUMEDOWN = 114;
    private static final int NEED = 5;
    private static final long GAP_MS = 700;
    private static final int REC = 24;

    private static final Object LOCK = new Object();
    private static int hits;
    private static long lastDown;
    private static volatile boolean fired;
    private static volatile boolean done;
    private static volatile long deadline;

    public static void main(String[] args) {
        int windowSec = 600;
        if (args != null && args.length > 0) {
            try { windowSec = Integer.parseInt(args[0].trim()); } catch (Throwable ignored) {}
        }
        if (windowSec <= 0) windowSec = 600;
        deadline = System.currentTimeMillis() + windowSec * 1000L;

        File[] fs = new File("/dev/input").listFiles();
        if (fs == null) {
            System.out.println("PF_VOLW_ERR no-input-dir");
            return;
        }
        int opened = 0;
        for (int i = 0; i < fs.length; i++) {
            final File f = fs[i];
            if (f == null || !f.getName().startsWith("event")) continue;
            InputStream in = null;
            try { in = new FileInputStream(f); } catch (Throwable ignored) {}
            if (in == null) continue;
            opened++;
            final InputStream fin = in;
            Thread t = new Thread(() -> loop(fin), "pf-volw-" + f.getName());
            t.setDaemon(true);
            t.start();
        }
        System.out.println("PF_VOLW_START devices=" + opened + " windowSec=" + windowSec);
        if (opened == 0) {
            System.out.println("PF_VOLW_ERR no-device");
            return;
        }
        while (!fired && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(400); } catch (Throwable ignored) {}
        }
        long hardStop = System.currentTimeMillis() + 20000L;
        while (fired && !done && System.currentTimeMillis() < hardStop) {
            try { Thread.sleep(150); } catch (Throwable ignored) {}
        }
        if (!fired) System.out.println("PF_VOLW_TIMEOUT");
        System.exit(0);
    }

    private static void loop(InputStream in) {
        byte[] buf = new byte[REC];
        try {
            while (!fired && System.currentTimeMillis() < deadline) {
                if (!readFully(in, buf)) break;
                ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder());
                bb.getLong();
                bb.getLong();
                short type = bb.getShort();
                short code = bb.getShort();
                int value = bb.getInt();
                if (type != 1 || code != KEY_VOLUMEDOWN || value != 1) continue;
                onDown();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean readFully(InputStream in, byte[] buf) {
        int off = 0;
        try {
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) return false;
                off += n;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void onDown() {
        long now = System.currentTimeMillis();
        int n;
        synchronized (LOCK) {
            if (now - lastDown <= GAP_MS) hits++; else hits = 1;
            lastDown = now;
            n = hits;
            if (n < NEED) return;
            if (fired) return;
            fired = true;
            hits = 0;
        }
        System.out.println("PF_VOLW_FIRED hits=" + n);
        sh("wm size reset; wm density reset");
        for (int i = 0; i < NEED; i++) sh("input keyevent 24");
        sh("am broadcast -a cn.paperfly.workbench.nf.action.VOL_RESET"
                + " -n cn.paperfly.workbench.nf/cn.paperfly.workbench.NfVolResetReceiver --user 0");
        done = true;
        System.out.println("PF_VOLW_DONE");
    }

    private static void sh(String cmd) {
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            p.waitFor();
        } catch (Throwable ignored) {}
    }
}