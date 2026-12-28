package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 省电模式：按档位限制 CPU / GPU / 内存总线最高频率，并可临时停用 Scene 动态调频。
 * - 通用能力探测：只使用标准 cpufreq / kgsl devfreq / devfreq 节点，不写死机型路径；
 * - 改动前保存原值快照，关闭或开机回退时按快照还原；
 * - NfAutoKeep 守护会周期性调用 ensure() 复检并恢复被其它进程改掉的上限。
 */
final class NfPowerSave {
    static final int OFF = 0, LIGHT = 1, BALANCED = 2, EXTREME = 3;
    static final String[] LEVEL_NAMES = {"关闭", "轻度", "均衡", "极致"};
    private static final int[] PCT = {0, 75, 55, 40};
    private static final String PREF_ORIG = "power_save_orig";
    private static final String PREF_STATUS = "power_save_status";
    private static final String PREF_SCENE_PAUSED = "power_save_scene_paused";
    private static final Object LOCK = new Object();
    private static final String CLI_SNAP = "/data/local/tmp/nf_power_cli.orig";

    interface Callback {
        void done(String status);
    }

    private NfPowerSave() {}

    static final class Node {
        String kind, path;
        long[] avail;
        long max, min, cur, hwmax;

        /**
         * 计算某档位的目标上限：
         * - CPU 在接管 Scene 动态调频时以硬件上限（cpuinfo_max_freq）为基准，否则以原快照/当前 max 为基准；
         * - GPU/总线以原快照（首次开启前记录）为基准，只降不升；
         * - 目标必须落在可用频率表内，且不高于基准。
         */
        long target(int pct, Map<String, Long> orig, boolean cpuTakeover) {
            long availMax = 0;
            if (avail != null) for (long f : avail) if (f > availMax) availMax = f;
            long base;
            long ceiling = 0;
            Long o = orig != null ? orig.get(path) : null;
            if ("CPU".equals(kind) && cpuTakeover && hwmax > 0) {
                base = hwmax;
                // 省电模式只能降不能升：CPU 接管 Scene 时也不能超过首次开启前 Scene 当时的实际上限，
                // 否则 M8 上“均衡档”会把 little 从 ~750MHz 抬到 902MHz、big 从 ~980MHz 抬到 1.5GHz，反而更费电。
                ceiling = (o != null && o > 0) ? o : max;
            } else if (o != null && o > 0) base = o;
            else if (max > 0) base = max;
            else base = Math.max(availMax, Math.max(min, 1));
            long cap = base * pct / 100;
            long best = 0;
            long minAvail = 0;
            if (avail != null) {
                for (long f : avail) {
                    if (f <= 0) continue;
                    if (minAvail == 0 || f < minAvail) minAvail = f;
                    if (f <= cap && f > best) best = f;
                }
            }
            if (best <= 0) {
                // 目标低于最低可用档：落到最低可用频率（不能回退到最高档，否则会反向升频）
                best = minAvail > 0 ? minAvail : cap;
            }
            if (ceiling > 0 && best > ceiling) {
                long capped = 0;
                if (avail != null) for (long f : avail) if (f > 0 && f <= ceiling && f > capped) capped = f;
                best = capped > 0 ? capped : Math.min(best, ceiling);
            }
            if (base > 0 && best > base) best = base;
            if (min > 0 && best < min) best = min;
            return best;
        }

        long target(int pct) {
            return target(pct, null, "CPU".equals(kind));
        }
    }

    static final class Probe {
        final List<Node> cpus = new ArrayList<>();
        Node gpu;
        final List<Node> bus = new ArrayList<>();
        String boostPath;
        long boostVal = -1;
        String scenePids = "";

        boolean anyNode() {
            return !cpus.isEmpty() || gpu != null || !bus.isEmpty() || boostPath != null;
        }

        Node find(String path) {
            for (Node n : cpus) if (n.path.equals(path)) return n;
            if (gpu != null && gpu.path.equals(path)) return gpu;
            for (Node n : bus) if (n.path.equals(path)) return n;
            return null;
        }
    }

    // ---------- 公共入口 ----------

    static void applyAsync(Context c) {
        applyAsync(c, null);
    }

    static void applyAsync(Context c, Callback cb) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            String status;
            synchronized (LOCK) {
                try {
                    status = applyLocked(app);
                } catch (Throwable e) {
                    status = "省电模式执行失败：" + e.getMessage();
                    saveStatus(app, status);
                }
            }
            if (cb != null) {
                final String s = status;
                try {
                    Looper lo = Looper.getMainLooper();
                    if (lo != null) new Handler(lo).post(() -> cb.done(s));
                    else cb.done(s);
                } catch (Throwable ignoredMain) {
                    try { cb.done(s); } catch (Throwable ignored) {}
                }
            }
        }, "nf-power-save");
        t.setDaemon(true);
        t.start();
    }

    /** 自动保持守护调用：开启时复检并恢复上限；关闭时如仍有快照则还原。 */
    static void ensure(Context c) {
        if (c == null) return;
        synchronized (LOCK) {
            try {
                if (!NfScreenStrategy.powerSaveOn(c)) {
                    SharedPreferences sp = c.getSharedPreferences(NfRoot.PREFS, 0);
                    if (!sp.getString(PREF_ORIG, "").isEmpty() || sp.getBoolean(PREF_SCENE_PAUSED, false)) {
                        restoreLocked(c, true);
                    }
                    return;
                }
                applyLocked(c);
            } catch (Throwable ignored) {
            }
        }
    }

    static String statusNow(Context c) {
        if (c == null || !NfScreenStrategy.powerSaveOn(c)) return "未开启";
        String s = c.getSharedPreferences(NfRoot.PREFS, 0).getString(PREF_STATUS, "");
        return s == null || s.isEmpty() ? "等待生效…" : s;
    }

    /** 面板/二级菜单提示里的能力探测和档位目标说明（会阻塞做一次 root 探测，需在后台线程调用）。 */
    static String describe(Context c, int level) {
        if (c == null) return "";
        try {
            Probe p = probe();
            if (!p.anyNode()) return "未探测到可调频节点（此机可能不支持）";
            int lv = Math.max(1, Math.min(3, level));
            StringBuilder sb = new StringBuilder();
            sb.append(LEVEL_NAMES[lv]).append("：");
            List<String> parts = new ArrayList<>();
            if (!p.cpus.isEmpty()) {
                StringBuilder cs = new StringBuilder("CPU ");
                for (int i = 0; i < p.cpus.size(); i++) {
                    if (i > 0) cs.append(" / ");
                    cs.append(fmtCpuKhz(p.cpus.get(i).target(PCT[lv])));
                }
                parts.add(cs.toString());
            }
            if (p.gpu != null) parts.add("GPU " + fmtFreq(p.gpu.target(PCT[lv])));
            if (!p.bus.isEmpty()) parts.add("内存总线 " + PCT[lv] + "%");
            if (p.boostPath != null) parts.add("关输入 boost");
            if (parts.isEmpty()) return "未探测到可调频节点";
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(parts.get(i));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 能力概览（后台线程调用）。 */
    static String capability(Context c) {
        if (c == null) return "";
        try {
            Probe p = probe();
            if (!p.anyNode()) return "未探测到可调频节点";
            StringBuilder sb = new StringBuilder("探测：CPU ");
            sb.append(p.cpus.size()).append(" 簇");
            if (p.gpu != null) {
                int n = p.gpu.avail == null ? 0 : p.gpu.avail.length;
                sb.append(" · GPU ").append(n > 0 ? (n + " 档") : "可调");
            } else {
                sb.append(" · GPU 未探测到");
            }
            sb.append(" · 内存总线 ").append(p.bus.size()).append(" 项");
            if (p.boostPath != null) sb.append(" · 可关 boost");
            if (!p.scenePids.isEmpty()) sb.append(" · 检测到 Scene 动态调频");
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    static boolean sceneRunning(Context c) {
        try {
            Probe p = probe();
            return !p.scenePids.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------- 应用/还原核心 ----------

    private static String applyLocked(Context c) {
        SharedPreferences sp = c.getSharedPreferences(NfRoot.PREFS, 0);
        if (!NfScreenStrategy.powerSaveOn(c)) return restoreLocked(c, true);
        int level = NfScreenStrategy.powerSaveLevel(c);
        if (level <= OFF) return restoreLocked(c, true);
        if (!NfRoot.available()) {
            String st = "未生效：无 Root";
            saveStatus(c, st);
            return st;
        }
        Probe p = probe();
        if (!p.anyNode()) {
            String st = "未生效：未探测到可调频节点";
            saveStatus(c, st);
            return st;
        }
        String orig = sp.getString(PREF_ORIG, "");
        boolean cpu = NfScreenStrategy.powerSaveCpu(c);
        boolean gpu = NfScreenStrategy.powerSaveGpu(c);
        boolean bus = NfScreenStrategy.powerSaveBus(c);
        boolean boost = NfScreenStrategy.powerSaveBoost(c);
        boolean scene = NfScreenStrategy.powerSaveScenePause(c);
        boolean stopScene = scene && !p.scenePids.isEmpty();
        if (orig.isEmpty()) {
            String built = buildOrig(p, stopScene);
            sp.edit().putString(PREF_ORIG, built).apply();
            orig = built;
            writeOrigFile(c, built);
        }
        Map<String, Long> origMap = parseOrig(orig);
        boolean cpuTakeover = stopScene || orig.contains("SCENE|1");
        boolean prevPaused = sp.getBoolean(PREF_SCENE_PAUSED, false);
        String cmd = buildApplyCmd(p, level, cpu, gpu, bus, boost, stopScene,
                cpuTakeover, origMap);
        sh(cmd);
        Probe after = probe();
        boolean ok = verify(after, level, cpu, gpu, bus, boost, origMap, cpuTakeover);
        if (prevPaused && !stopScene) {
            sh("kill -CONT $(pidof scene-daemon 2>/dev/null) 2>/dev/null; echo NF_SCENE_CONT");
        }
        if (stopScene) sp.edit().putBoolean(PREF_SCENE_PAUSED, true).apply();
        else if (prevPaused) sp.edit().remove(PREF_SCENE_PAUSED).apply();
        String status;
        if (ok) {
            StringBuilder sb = new StringBuilder("已生效：").append(LEVEL_NAMES[level]);
            String sum = summary(after, level, cpu, gpu, bus, boost);
            if (!sum.isEmpty()) sb.append(" · ").append(sum);
            if (stopScene) sb.append(" · 已暂停 Scene 调频");
            status = sb.toString();
        } else {
            status = "部分未生效（可能被其它调频进程覆盖）：" + summary(after, level, cpu, gpu, bus, boost);
        }
        saveStatus(c, status);
        return status;
    }

    private static String restoreLocked(Context c, boolean clearPrefs) {
        SharedPreferences sp = c.getSharedPreferences(NfRoot.PREFS, 0);
        if (!NfRoot.available()) return "未生效：无 Root";
        String orig = sp.getString(PREF_ORIG, "");
        boolean paused = sp.getBoolean(PREF_SCENE_PAUSED, false);
        if (orig.isEmpty()) {
            if (paused) {
                sh("kill -CONT $(pidof scene-daemon 2>/dev/null) 2>/dev/null; echo NF_SCENE_CONT");
                sp.edit().remove(PREF_SCENE_PAUSED).apply();
            }
            return "已关闭";
        }
        StringBuilder cmd = new StringBuilder();
        if (paused) {
            cmd.append("kill -STOP $(pidof scene-daemon 2>/dev/null) 2>/dev/null; sleep 0.15; ");
        }
        Map<String, Long> want = parseOrig(orig);
        for (Map.Entry<String, Long> e : want.entrySet()) {
            cmd.append("echo ").append(e.getValue()).append(" > ").append(e.getKey()).append("; ");
        }
        sh(cmd.toString());
        Probe after = probe();
        boolean ok = true;
        for (Map.Entry<String, Long> e : want.entrySet()) {
            Node n = after.find(e.getKey());
            if (n == null) continue;
            if (n.max != e.getValue()) { ok = false; break; }
        }
        if (paused) {
            sh("kill -CONT $(pidof scene-daemon 2>/dev/null) 2>/dev/null; echo NF_SCENE_CONT");
        }
        if (ok) {
            if (clearPrefs) {
                sp.edit().remove(PREF_ORIG).remove(PREF_SCENE_PAUSED).putString(PREF_STATUS, "已关闭").apply();
            }
            sh("rm -f " + origFile(c));
            return "已关闭（已恢复原始频率）";
        }
        String st = "还原未完成：部分节点未恢复，将自动重试";
        saveStatus(c, st);
        return st;
    }

    // ---------- 探测/命令构造 ----------

    static Probe probe() {
        Probe p = new Probe();
        String out = sh(probeCmd());
        if (out == null) return p;
        for (String line : out.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || !line.contains("|")) continue;
            String[] a = line.split("\\|", -1);
            try {
                if ("CPU".equals(a[0]) || "GPU".equals(a[0]) || "BUS".equals(a[0])) {
                    if (a.length < 6) continue;
                    Node n = new Node();
                    n.kind = a[0];
                    n.path = a[1];
                    n.avail = parseFreqs(a[2]);
                    n.max = parseLong(a[3], 0);
                    n.min = parseLong(a[4], 0);
                    n.cur = parseLong(a[5], 0);
                    if (a.length > 6) n.hwmax = parseLong(a[6], 0);
                    if (n.max <= 0) continue;
                    if ("CPU".equals(n.kind)) p.cpus.add(n);
                    else if ("GPU".equals(n.kind) && p.gpu == null) p.gpu = n;
                    else p.bus.add(n);
                } else if ("BOOST".equals(a[0]) && a.length >= 3) {
                    p.boostPath = a[1];
                    p.boostVal = parseLong(a[2], -1);
                } else if ("SCENE".equals(a[0]) && a.length >= 2) {
                    p.scenePids = a[1].trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return p;
    }

    private static String probeCmd() {
        StringBuilder s = new StringBuilder();
        s.append("for d in /sys/devices/system/cpu/cpufreq/policy*; do ")
                .append("[ -f $d/scaling_max_freq ] || continue; ")
                .append("a=$(cat $d/scaling_available_frequencies 2>/dev/null | tr ' ' ','); ")
                .append("[ -z \"$a\" ] && a=$(cat $d/cpuinfo_max_freq 2>/dev/null); ")
                .append("echo \"CPU|$d/scaling_max_freq|$a|$(cat $d/scaling_max_freq 2>/dev/null)|$(cat $d/scaling_min_freq 2>/dev/null)|$(cat $d/scaling_cur_freq 2>/dev/null)|$(cat $d/cpuinfo_max_freq 2>/dev/null)\"; done; ");
        s.append("G=/sys/class/kgsl/kgsl-3d0/devfreq; ")
                .append("[ -f $G/max_freq ] || { G=\"\"; for g in /sys/class/devfreq/*; do case \"$g\" in *gpu*) [ -f \"$g/max_freq\" ] && { G=\"$g\"; break; };; esac; done; }; ")
                .append("if [ -n \"$G\" ]; then ")
                .append("a=$(cat $G/available_frequencies 2>/dev/null | tr ' ' ','); ")
                .append("[ -z \"$a\" ] && a=$(cat /sys/class/kgsl/kgsl-3d0/gpu_available_frequencies 2>/dev/null | tr ' ' ','); ")
                .append("echo \"GPU|$G/max_freq|$a|$(cat $G/max_freq 2>/dev/null)|$(cat $G/min_freq 2>/dev/null)|$(cat $G/cur_freq 2>/dev/null)\"; fi; ");
        s.append("for b in /sys/class/devfreq/*; do case \"$b\" in *cpubw*|*gpubw*|*ddr*|*DDR*) ")
                .append("[ -f \"$b/max_freq\" ] && echo \"BUS|$b/max_freq|$(cat $b/available_frequencies 2>/dev/null | tr ' ' ',')|$(cat $b/max_freq 2>/dev/null)|$(cat $b/min_freq 2>/dev/null)|$(cat $b/cur_freq 2>/dev/null)\";; esac; done; ");
        s.append("[ -f /sys/module/cpu_boost/parameters/input_boost_ms ] && echo \"BOOST|/sys/module/cpu_boost/parameters/input_boost_ms|$(cat /sys/module/cpu_boost/parameters/input_boost_ms 2>/dev/null)\"; ");
        s.append("echo \"SCENE|$(pidof scene-daemon 2>/dev/null)\"; echo NF_POWER_PROBE_END");
        return s.toString();
    }

    private static String buildOrig(Probe p, boolean cpuTakeover) {
        StringBuilder sb = new StringBuilder();
        for (Node n : p.cpus) {
            // 记录开启前的真实上限（含 Scene 当时的动态限频），用于“只降不升”的天花板和关闭时还原。
            long v = n.max > 0 ? n.max : n.hwmax;
            sb.append(n.path).append('|').append(v).append('\n');
        }
        if (p.gpu != null) sb.append(p.gpu.path).append('|').append(p.gpu.max).append('\n');
        for (Node n : p.bus) sb.append(n.path).append('|').append(n.max).append('\n');
        if (p.boostPath != null) sb.append(p.boostPath).append('|').append(p.boostVal).append('\n');
        if (cpuTakeover) sb.append("SCENE|1\n");
        return sb.toString().trim();
    }

    private static Map<String, Long> parseOrig(String orig) {
        Map<String, Long> map = new LinkedHashMap<>();
        if (orig == null) return map;
        for (String line : orig.split("\n")) {
            line = line.trim();
            int bar = line.lastIndexOf('|');
            if (bar <= 0) continue;
            String path = line.substring(0, bar);
            if (!path.startsWith("/")) continue;
            long v = parseLong(line.substring(bar + 1), -1);
            if (v >= 0) map.put(path, v);
        }
        return map;
    }

    private static String buildApplyCmd(Probe p, int level, boolean cpu, boolean gpu, boolean bus,
                                        boolean boost, boolean stopScene, boolean cpuTakeover,
                                        Map<String, Long> orig) {
        int pct = PCT[level];
        StringBuilder sb = new StringBuilder();
        // 必须先停掉 Scene 动态调频再写 CPU 上限，否则写完后会被 Scene 立刻改回去（甚至把目标窗口冻结在错误频率）。
        if (stopScene && !p.scenePids.isEmpty()) {
            sb.append("kill -STOP ").append(p.scenePids).append(" 2>/dev/null; sleep 0.15; ");
        }
        if (cpu) appendCaps(sb, p.cpus, pct, cpuTakeover, orig);
        else appendRestore(sb, p.cpus, orig);
        if (p.gpu != null) {
            if (gpu) appendCaps(sb, java.util.Collections.singletonList(p.gpu), pct, false, orig);
            else appendRestore(sb, java.util.Collections.singletonList(p.gpu), orig);
        }
        if (bus) appendCaps(sb, p.bus, pct, false, orig);
        else appendRestore(sb, p.bus, orig);
        if (p.boostPath != null) {
            Long origBoost = orig != null ? orig.get(p.boostPath) : null;
            if (boost) {
                if (origBoost == null || origBoost != 0) sb.append("echo 0 > ").append(p.boostPath).append("; ");
            } else if (origBoost != null) {
                sb.append("echo ").append(origBoost).append(" > ").append(p.boostPath).append("; ");
            }
        }
        sb.append("sync; echo NF_POWER_APPLIED");
        return sb.toString();
    }

    private static void appendCaps(StringBuilder sb, List<Node> nodes, int pct, boolean cpuTakeover, Map<String, Long> orig) {
        for (Node n : nodes) {
            long t = n.target(pct, orig, cpuTakeover);
            if (t > 0) sb.append("echo ").append(t).append(" > ").append(n.path).append("; ");
        }
    }

    private static void appendRestore(StringBuilder sb, List<Node> nodes, Map<String, Long> orig) {
        if (orig == null) return;
        for (Node n : nodes) {
            Long v = orig.get(n.path);
            if (v != null && v >= 0) sb.append("echo ").append(v).append(" > ").append(n.path).append("; ");
        }
    }

    private static boolean verify(Probe after, int level, boolean cpu, boolean gpu, boolean bus,
                                  boolean boost, Map<String, Long> orig, boolean cpuTakeover) {
        int pct = PCT[level];
        if (cpu) for (Node n : after.cpus) if (n.max > n.target(pct, orig, cpuTakeover)) return false;
        if (gpu && after.gpu != null && after.gpu.max > after.gpu.target(pct, orig, false)) return false;
        if (bus) for (Node n : after.bus) if (n.max > n.target(pct, orig, false)) return false;
        if (boost && after.boostPath != null && after.boostVal != 0) return false;
        return true;
    }

    private static String summary(Probe p, int level, boolean cpu, boolean gpu, boolean bus, boolean boost) {
        int pct = PCT[level];
        List<String> parts = new ArrayList<>();
        if (cpu && !p.cpus.isEmpty()) {
            StringBuilder cs = new StringBuilder("CPU ");
            for (int i = 0; i < p.cpus.size(); i++) {
                if (i > 0) cs.append("/");
                cs.append(fmtCpuKhz(p.cpus.get(i).max));
            }
            parts.add(cs.toString());
        }
        if (gpu && p.gpu != null) parts.add("GPU " + fmtFreq(p.gpu.max));
        if (bus && !p.bus.isEmpty()) parts.add("内存总线 " + pct + "%");
        if (boost && p.boostPath != null) parts.add(p.boostVal == 0 ? "boost 已关" : "boost 未关");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(" · ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static void saveStatus(Context c, String status) {
        try {
            c.getSharedPreferences(NfRoot.PREFS, 0).edit().putString(PREF_STATUS, status).apply();
        } catch (Throwable ignored) {
        }
    }

    private static String origFile(Context c) {
        return "/data/local/tmp/nf_power_" + c.getPackageName() + ".orig";
    }

    private static void writeOrigFile(Context c, String orig) {
        try {
            StringBuilder sb = new StringBuilder("rm -f ").append(origFile(c)).append("; ");
            for (String line : orig.split("\n")) {
                if (line.trim().isEmpty()) continue;
                sb.append("echo '").append(line.replace("'", "")).append("' >> ").append(origFile(c)).append("; ");
            }
            sh(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    // ---------- 工具 ----------

    private static long[] parseFreqs(String csv) {
        if (csv == null) return new long[0];
        String[] parts = csv.trim().split("[,\\s]+");
        List<Long> vals = new ArrayList<>();
        for (String s : parts) {
            long v = parseLong(s, -1);
            if (v > 0) vals.add(v);
        }
        long[] arr = new long[vals.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = vals.get(i);
        Arrays.sort(arr);
        return arr;
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static String fmtFreq(long hz) {
        if (hz <= 0) return "?";
        if (hz >= 1_000_000_000L) return String.format(java.util.Locale.ROOT, "%.2fGHz", hz / 1e9);
        return String.format(java.util.Locale.ROOT, "%dMHz", Math.round(hz / 1e6));
    }

    /** cpufreq 节点单位是 kHz（如 1766400 = 1.76GHz），与 GPU/devfreq 的 Hz 不同。 */
    private static String fmtCpuKhz(long khz) {
        if (khz <= 0) return "?";
        if (khz >= 1_000_000L) return String.format(java.util.Locale.ROOT, "%.2fGHz", khz / 1e6);
        return String.format(java.util.Locale.ROOT, "%dMHz", Math.round(khz / 1e3));
    }

    static String sh(String cmd) {
        try {
            if (android.os.Process.myUid() == 0) {
                Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append('\n');
                }
                p.waitFor();
                return sb.toString().trim();
            }
        } catch (Throwable ignored) {
        }
        return NfRoot.exec(cmd);
    }

    // ---------- 测试用 CLI（root 下 app_process 调用） ----------

    public static void main(String[] args) {
        try {
            if (args == null || args.length == 0) {
                System.out.println("usage: probe | apply <level> [cpu gpu bus boost scene] | restore | status");
                return;
            }
            String op = args[0];
            if ("probe".equals(op)) {
                Probe p = probe();
                System.out.println(capability(null));
                for (Node n : p.cpus) System.out.println("CPU " + n.path + " max=" + n.max + " avail=" + Arrays.toString(n.avail));
                if (p.gpu != null) System.out.println("GPU " + p.gpu.path + " max=" + p.gpu.max + " avail=" + Arrays.toString(p.gpu.avail));
                for (Node n : p.bus) System.out.println("BUS " + n.path + " max=" + n.max + " avail=" + Arrays.toString(n.avail));
                if (p.boostPath != null) System.out.println("BOOST " + p.boostPath + "=" + p.boostVal);
                System.out.println("SCENE=" + p.scenePids);
                for (int lv = 1; lv <= 3; lv++) {
                    Probe q = p;
                    StringBuilder sb = new StringBuilder(LEVEL_NAMES[lv] + ":");
                    if (!q.cpus.isEmpty()) { sb.append(" CPU"); for (Node n : q.cpus) sb.append(" ").append(n.target(PCT[lv])); }
                    if (q.gpu != null) sb.append(" GPU ").append(q.gpu.target(PCT[lv]));
                    System.out.println(sb);
                }
            } else if ("apply".equals(op)) {
                int level = Integer.parseInt(args[1]);
                boolean cpu = args.length < 3 || !"0".equals(args[2]);
                boolean gpu = args.length < 4 || !"0".equals(args[3]);
                boolean bus = args.length < 5 || !"0".equals(args[4]);
                boolean boost = args.length < 6 || !"0".equals(args[5]);
                boolean scene = args.length < 7 || !"0".equals(args[6]);
                Probe p = probe();
                String orig = sh("cat " + CLI_SNAP + " 2>/dev/null");
                boolean stopScene = scene && !p.scenePids.isEmpty();
                if (orig == null || orig.trim().isEmpty()) {
                    orig = buildOrig(p, stopScene);
                    String esc = orig.replace("'", "");
                    sh("rm -f " + CLI_SNAP + "; echo '" + esc.replace("\n", "' >> " + CLI_SNAP + "; echo '") + "' >> " + CLI_SNAP + "; sync");
                }
                Map<String, Long> origMap = parseOrig(orig);
                boolean cpuTakeover = orig.contains("SCENE|1");
                sh(buildApplyCmd(p, level, cpu, gpu, bus, boost, stopScene, cpuTakeover, origMap));
                Probe after = probe();
                System.out.println("verify=" + verify(after, level, cpu, gpu, bus, boost, origMap, cpuTakeover));
                System.out.println("summary=" + summary(after, level, cpu, gpu, bus, boost));
                for (Node n : after.cpus) System.out.println("CPU " + n.path + " max=" + n.max + " cur=" + n.cur);
                if (after.gpu != null) System.out.println("GPU " + after.gpu.path + " max=" + after.gpu.max + " cur=" + after.gpu.cur);
                for (Node n : after.bus) System.out.println("BUS " + n.path + " max=" + n.max);
                if (after.boostPath != null) System.out.println("BOOST=" + after.boostVal);
            } else if ("restore".equals(op)) {
                String orig = sh("cat " + CLI_SNAP + " 2>/dev/null");
                if (orig == null || orig.trim().isEmpty()) { System.out.println("no snapshot"); return; }
                Map<String, Long> want = parseOrig(orig);
                StringBuilder cmd = new StringBuilder();
                if (orig.contains("SCENE|1")) {
                    cmd.append("kill -STOP $(pidof scene-daemon 2>/dev/null) 2>/dev/null; sleep 0.15; ");
                }
                for (Map.Entry<String, Long> e : want.entrySet()) {
                    cmd.append("echo ").append(e.getValue()).append(" > ").append(e.getKey()).append("; ");
                }
                cmd.append("sync; echo NF_POWER_RESTORED");
                sh(cmd.toString());
                Probe after = probe();
                boolean ok = true;
                for (Map.Entry<String, Long> e : want.entrySet()) {
                    Node n = after.find(e.getKey());
                    if (n != null && n.max != e.getValue()) ok = false;
                }
                System.out.println("restore_ok=" + ok);
                for (Node n : after.cpus) System.out.println("CPU " + n.path + " max=" + n.max);
                if (after.gpu != null) System.out.println("GPU " + after.gpu.path + " max=" + after.gpu.max);
                for (Node n : after.bus) System.out.println("BUS " + n.path + " max=" + n.max);
                if (after.boostPath != null) System.out.println("BOOST=" + after.boostVal);
                if (orig.contains("SCENE|1")) {
                    sh("kill -CONT $(pidof scene-daemon 2>/dev/null) 2>/dev/null; echo NF_SCENE_CONT");
                    System.out.println("scene_resumed=1");
                }
                if (ok) sh("rm -f " + CLI_SNAP);
            } else if ("status".equals(op)) {
                Probe p = probe();
                System.out.println(capability(null));
                for (Node n : p.cpus) System.out.println("CPU " + n.path + " max=" + n.max + " cur=" + n.cur);
                if (p.gpu != null) System.out.println("GPU " + p.gpu.path + " max=" + p.gpu.max + " cur=" + p.gpu.cur);
                for (Node n : p.bus) System.out.println("BUS " + n.path + " max=" + n.max + " cur=" + n.cur);
                if (p.boostPath != null) System.out.println("BOOST=" + p.boostVal);
                System.out.println("SCENE=" + p.scenePids);
            }
        } catch (Throwable t) {
            System.out.println("ERR " + t);
        }
    }
}