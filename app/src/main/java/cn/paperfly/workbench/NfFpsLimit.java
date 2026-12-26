package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Process;
import android.provider.Settings;
import android.view.Display;

import java.util.TreeSet;

/**
 * 帧数限制（应用侧控制）：校验数值、计算「全局 / 前台」两个目标与开机档位，并启动/热更新/停止 root 守护 NfFpsDaemon。
 * - 全局帧数限制：除系统核心/网络/热点蓝牙等共享 UID、SystemUI、工作台自身与网络/VPN 包外，所有 UID 通过 SurfaceFlinger override 限帧；
 * - 前台帧数限制：仅作用于物理屏 + 虚拟屏当前可见应用（前台目标），低于屏幕最低刷新率时由守护做 SIGSTOP/SIGCONT 节拍限帧；
 * - 前台优先级高于全局（前台值 > 0 时前台目标按前台值，其余按全局值；前台留空则跟随全局）；
 * - 数值变化通过配置文件热更新，不再重启守护；只有守护缺失时才重新拉起。
 */
final class NfFpsLimit {
    private static final String LEGACY_BASE = "/data/local/tmp/nf_fps";
    private static final String PREF_CFG = "fps_daemon_cfg";
    private static final Object LOCK = new Object();

    private NfFpsLimit() {}

    static String baseFor(String pkg) {
        return "/data/local/tmp/nf_fps_" + pkg;
    }

    private static String pidFile(String base) { return base + ".pid"; }
    private static String lockFile(String base) { return base + ".lock"; }
    private static String uidsFile(String base) { return base + ".uids"; }
    private static String targetsFile(String base) { return base + ".targets"; }
    private static String stopFile(String base) { return base + ".stop"; }
    private static String cfgFile(String base) { return base + ".cfg"; }
    private static String stateFile(String base) { return base + ".state"; }

    static final class ScreenInfo {
        int minHz = 60;
        int maxHz = 60;
        int peakHz = 60;
        final TreeSet<Integer> rates = new TreeSet<>();
        int pickFor(int target) {
            return NfFpsPolicy.pickFor(rates, target);
        }
    }

    static ScreenInfo screenInfo(Context c) {
        ScreenInfo info = new ScreenInfo();
        try {
            DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                Display.Mode[] modes = d.getSupportedModes();
                if (modes != null) {
                    for (Display.Mode m : modes) {
                        int hz = Math.round(m.getRefreshRate());
                        if (hz >= 1 && hz <= 1200) info.rates.add(hz);
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (info.rates.isEmpty()) info.rates.add(60);
        info.minHz = info.rates.first();
        info.maxHz = info.rates.last();
        try {
            float peak = Settings.System.getFloat(c.getContentResolver(), "peak_refresh_rate", 0f);
            if (peak >= 1f && peak <= 1200f) info.peakHz = Math.round(peak);
            else info.peakHz = info.maxHz;
        } catch (Throwable t) {
            info.peakHz = info.maxHz;
        }
        if (info.peakHz < info.minHz) info.peakHz = info.minHz;
        if (info.peakHz > info.maxHz) info.peakHz = info.maxHz;
        return info;
    }

    static void applyAsync(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            synchronized (LOCK) {
                try { applyLocked(app); } catch (Throwable ignored) {}
            }
        }, "nf-fps-apply");
        t.setDaemon(true);
        t.start();
    }

    /** 自动保持守护调用（已在 NfKeepService 的工作线程里）：只在缺失或配置变化时拉起/热更新守护。 */
    static void ensure(Context c) {
        if (c == null || !NfScreenStrategy.fpsLimitEnabled(c)) return;
        synchronized (LOCK) {
            try { applyLocked(c.getApplicationContext()); } catch (Throwable ignored) {}
        }
    }

    /** 进程启动时对齐一次：开启则确保守护在跑，关闭则清理可能残留的 override/守护进程。 */
    static void reconcile(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        synchronized (LOCK) {
            try {
                if (NfScreenStrategy.fpsLimitEnabled(app)) applyLocked(app);
                else stopLocked(app);
            } catch (Throwable ignored) {}
        }
    }

    private static final class Plan {
        int globalFps;
        int fgFps;
        int globalOverride;
        int fgOverride;
        boolean pace;
        boolean smart;
    }

    private static Plan plan(Context c) {
        int g = NfScreenStrategy.fpsGlobal(c);
        int f = NfScreenStrategy.fpsForeground(c);
        int fgEff = NfFpsPolicy.effectiveForeground(f, g);
        if (g <= 0 && fgEff <= 0) return null;
        ScreenInfo info = screenInfo(c);
        boolean gOn = NfFpsPolicy.isLimitEffective(g, info.peakHz);
        boolean fOn = NfFpsPolicy.isLimitEffective(fgEff, info.peakHz);
        Plan p = new Plan();
        p.globalFps = gOn ? g : 0;
        p.globalOverride = gOn ? info.pickFor(g) : 0;
        p.fgFps = fOn ? fgEff : 0;
        p.fgOverride = fOn ? info.pickFor(fgEff) : 0;
        p.pace = fOn && NfFpsPolicy.needsPace(fgEff, info.minHz);
        p.smart = NfScreenStrategy.fpsSmartEnabled(c);
        if (p.globalOverride <= 0 && p.fgOverride <= 0 && !p.pace) return null;
        return p;
    }

    private static String cfgLine(Plan p) {
        return "fg=" + p.fgFps
                + ",fgo=" + p.fgOverride
                + ",g=" + p.globalFps
                + ",go=" + p.globalOverride
                + ",pace=" + (p.pace ? 1 : 0)
                + ",smart=" + (p.smart ? 1 : 0);
    }

    private static void applyLocked(Context c) {
        if (!NfRoot.available()) return;
        Plan p = NfScreenStrategy.fpsLimitEnabled(c) ? plan(c) : null;
        if (p == null) {
            stopLocked(c);
            return;
        }
        String cfg = cfgLine(p);
        SharedPreferences sp = c.getSharedPreferences(NfRoot.PREFS, 0);
        String saved = sp.getString(PREF_CFG, "");
        boolean alive = daemonAlive(c);
        if (alive && cfg.equals(saved)) return;
        if (alive) {
            // 守护在跑：数值/开关变化走配置文件热更新，不重启 JVM、不出现全速空窗
            if (writeCfg(c, cfg)) {
                sp.edit().putString(PREF_CFG, cfg).apply();
                return;
            }
            stopLocked(c);
        }
        if (!writeCfg(c, cfg)) return;
        if (launch(c)) sp.edit().putString(PREF_CFG, cfg).apply();
    }

    private static boolean writeCfg(Context c, String cfg) {
        String base = baseFor(c.getPackageName());
        String cmd = "printf '%s' '" + cfg + "' > " + cfgFile(base) + ".tmp && mv " + cfgFile(base) + ".tmp "
                + cfgFile(base) + " && echo NF_CFG_OK";
        String out = NfRoot.exec(cmd);
        return out != null && out.contains("NF_CFG_OK");
    }

    private static boolean daemonAlive(Context c) {
        String base = baseFor(c.getPackageName());
        String out = NfRoot.exec("p=$(cat " + pidFile(base) + " 2>/dev/null); "
                + "if [ -n \"$p\" ] && kill -0 \"$p\" 2>/dev/null; then "
                + "if tr '\\0' ' ' < /proc/$p/cmdline 2>/dev/null | grep -q NfFpsDaemon; then echo NF_FPS_ALIVE; "
                + "else echo NF_FPS_STALE; fi; else echo NF_FPS_DEAD; fi");
        return out != null && out.contains("NF_FPS_ALIVE");
    }

    /** 清理旧版本固定路径守护/残留（升级兼容）：先优雅停旧守护并等它退出，残留 uid 文件并入新文件待 reset。 */
    private static String legacyCleanup(String uids) {
        return "if [ -r " + LEGACY_BASE + ".pid ]; then lp=$(cat " + LEGACY_BASE + ".pid 2>/dev/null); "
                + "if [ -n \"$lp\" ]; then kill -TERM \"$lp\" 2>/dev/null; i=0; "
                + "while kill -0 \"$lp\" 2>/dev/null && [ $i -lt 20 ]; do sleep 0.1; i=$((i+1)); done; "
                + "kill -9 \"$lp\" 2>/dev/null; fi; fi; "
                + "if [ -s " + LEGACY_BASE + ".uids ]; then cat " + LEGACY_BASE + ".uids >> " + uids + " 2>/dev/null; fi; "
                + "rm -f " + LEGACY_BASE + ".pid " + LEGACY_BASE + ".uids " + LEGACY_BASE + ".targets "
                + LEGACY_BASE + ".stop " + LEGACY_BASE + ".lock; ";
    }

    private static boolean launch(Context c) {
        String apk = c.getPackageCodePath();
        if (apk == null) return false;
        apk = apk.replace("\"", "").replace("'", "");
        String pkg = c.getPackageName();
        String base = baseFor(pkg);
        String uids = uidsFile(base);
        String pid = pidFile(base);
        String targets = targetsFile(base);
        String inner = "/system/bin/app_process -Djava.class.path=\"" + apk + "\" /system/bin "
                + "cn.paperfly.workbench.NfFpsDaemon " + Process.myPid() + " " + pkg
                + "; rc=$?; if [ \"$rc\" != \"3\" ]; then "
                + "for x in $(cat " + targets + " 2>/dev/null); do kill -CONT \"$x\" 2>/dev/null; done; "
                + "fi";
        String cmd = legacyCleanup(uids)
                + "rm -f " + stopFile(base) + "; "
                + "nohup sh -c '" + inner + "' >/dev/null 2>&1 </dev/null & "
                + "i=0; ok=0; while [ $i -lt 15 ]; do sleep 0.15; "
                + "pp=$(cat " + pid + " 2>/dev/null); "
                + "if [ -n \"$pp\" ] && tr '\\0' ' ' < /proc/$pp/cmdline 2>/dev/null | grep -q NfFpsDaemon; then ok=1; break; fi; "
                + "i=$((i+1)); done; "
                + "if [ $ok -eq 1 ]; then echo NF_FPS_LAUNCHED; else echo NF_FPS_FAILED; fi";
        String out = NfRoot.exec(cmd);
        return out != null && out.contains("NF_FPS_LAUNCHED");
    }

    private static void stopLocked(Context c) {
        String pkg = c.getPackageName();
        String base = baseFor(pkg);
        String apk = c.getPackageCodePath();
        if (apk == null) apk = "";
        apk = apk.replace("\"", "").replace("'", "");
        String pid = pidFile(base);
        String uids = uidsFile(base);
        String targets = targetsFile(base);
        String stop = stopFile(base);
        String lock = lockFile(base);
        String cfg = cfgFile(base);
        String state = stateFile(base);
        String cmd = legacyCleanup(uids)
                + "if [ -e " + pid + " ] || [ -e " + uids + " ] || [ -e " + targets + " ] || [ -e " + cfg + " ]; then "
                + "touch " + stop + "; p=''; [ -r " + pid + " ] && p=$(cat " + pid + " 2>/dev/null); "
                + "if [ -n \"$p\" ]; then kill -TERM \"$p\" 2>/dev/null; i=0; "
                + "while kill -0 \"$p\" 2>/dev/null && [ $i -lt 25 ]; do sleep 0.1; i=$((i+1)); done; "
                + "kill -0 \"$p\" 2>/dev/null && kill -9 \"$p\" 2>/dev/null; fi; "
                + "if [ -s " + uids + " ] && [ -n \"" + apk + "\" ]; then "
                + "/system/bin/app_process -Djava.class.path=\"" + apk + "\" /system/bin "
                + "cn.paperfly.workbench.NfFpsDaemon reset " + pkg + " >/dev/null 2>&1; fi; "
                + "rm -f " + pid + " " + targets + " " + uids + " " + stop + " " + lock + " " + cfg + " " + state + "; "
                + "echo NF_FPS_STOPPED; "
                + "else rm -f " + state + "; echo NF_FPS_IDLE; fi";
        try { NfRoot.exec(cmd); } catch (Throwable ignored) {}
        try {
            c.getSharedPreferences(NfRoot.PREFS, 0).edit().remove(PREF_CFG).apply();
        } catch (Throwable ignored) {}
    }

    /** 宿主窗口刷新率上限用：当前全局限帧目标值（未开启或未设置返回 0）。 */
    static int currentTargetFps(Context c) {
        if (c == null || !NfScreenStrategy.fpsLimitEnabled(c)) return 0;
        int g = NfScreenStrategy.fpsGlobal(c);
        return g > 0 ? g : 0;
    }

    /** 面板状态小字（阻塞读 root 状态文件，只能在后台线程调用）。 */
    static String describe(Context c) {
        if (!NfScreenStrategy.fpsLimitEnabled(c)) return "未开启（屏幕策略右侧开关控制帧数限制）";
        int g = NfScreenStrategy.fpsGlobal(c);
        int f = NfScreenStrategy.fpsForeground(c);
        if (g <= 0 && f <= 0) return "未设置数值，当前不限帧";
        String gv = g > 0 ? ("全局 " + g + " FPS") : "全局不限";
        String fv = f > 0 ? ("前台 " + f + " FPS") : "前台跟随全局";
        String smart = NfScreenStrategy.fpsSmartEnabled(c) ? " · 智能限帧" : "";
        if (!NfRoot.available()) return "未生效：无 Root";
        String base = baseFor(c.getPackageName());
        String state = NfRoot.exec("cat " + stateFile(base) + " 2>/dev/null; echo");
        boolean running = state != null && state.contains("running=1");
        if (!running) return "未生效：守护未运行 · " + gv + " · " + fv + "（重开面板可重试）";
        return "已生效：" + gv + " · " + fv + smart;
    }
}