package cn.paperfly.workbench;

import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.system.Os;
import android.view.Choreographer;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Root app_process 守护：帧数限制（全局 + 前台/虚拟屏 + 智能限制）。
 *
 * 1) 全局帧数限制：用 SurfaceFlinger setGameModeFrameRateOverride 给除豁免外的所有 UID 写目标帧率上限。
 *    豁免 = 系统共享 UID（uid<10000：system_server、电话、蓝牙、WiFi、NFC、networkstack、VPN 等系统核心/网络/热点蓝牙进程）、
 *    SystemUI、工作台自身、网络/VPN/跳过表中的包。
 * 2) 前台帧数限制：只作用于所有显示（物理屏 + 虚拟屏）当前可见应用的主进程。
 *    目标低于屏幕最低刷新率档位时用 SIGSTOP/SIGCONT 短占空比节拍限帧，否则只靠 SF override。
 *    前台目标 UID 的 override 用前台值，其余用全局值；前台值优先于全局值。
 * 3) 智能限制：前台目标处于「启动宽限期」（冷启动 15 秒 / 热切换 5 秒）时既不做节拍暂停也不下发 override（恢复不限帧）。
 * 4) 配置通过配置文件热更新（无需重启 JVM）：fg/fgo/g/go/pace/smart 变化即时生效。
 * 5) 守护异常退出时由外层 shell watchdog 恢复被暂停进程；正常退出时恢复所有 UID override 与进程状态。
 */
public final class NfFpsDaemon {
    private static final String DEFAULT_PKG = "cn.paperfly.workbench.nf";
    private static final String DESCRIPTOR = "android.gui.ISurfaceComposer";

    private static String ownPkg = DEFAULT_PKG;
    private static String PID_FILE, LOCK_FILE, UIDS_FILE, TARGETS_FILE, STOP_FILE, LOG_FILE, CFG_FILE, STATE_FILE;

    private static final Set<String> SKIP_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.systemui",
            "com.android.networkstack",
            "com.android.networkstack.tethering",
            "com.android.networkstack.tethering.inprocess",
            "com.google.android.networkstack",
            "com.google.android.networkstack.tethering",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.providers.telephony",
            "com.android.providers.settings",
            "com.android.bluetooth",
            "com.android.nfc",
            "com.android.deskclock",
            "com.android.camera2",
            "com.android.camera",
            "com.android.hotspot2",
            "com.android.shell",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.qualcomm.qti.telephonyservice",
            "com.qualcomm.qcrilmsgtunnel",
            "com.termux",
            "com.tailscale.ipn",
            "com.wireguard.android",
            "org.amnezia.vpn",
            "io.nekohasekai.sagernet",
            "com.v2ray.ang",
            "com.github.metacubex.clash",
            // 系统权限/安装弹窗：不做整进程暂停，避免弹窗被冻住
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.securitycenter",
            "com.miui.packageinstaller"
    ));
    private static final Pattern RESUMED_PKG = Pattern.compile("\\bu(\\d+)\\s+([A-Za-z0-9_.]+)/");
    private static final Set<String> SYSTEM_PACKAGES = new HashSet<>();

    private static final Object UID_LOCK = new Object();
    private static final Object TARGET_LOCK = new Object();
    private static final Object STATE_LOCK = new Object();
    private static final Object CLEAN_LOCK = new Object();
    private static final Object SCHED_LOCK = new Object();
    private static final int[] EMPTY_PIDS = new int[0];
    private static volatile long schedSeq;
    private static volatile boolean stopSeen;
    /** uid → 已下发的 override fps（0 表示已明确清零），用于增量更新与退出恢复。 */
    private static final Map<Integer, Integer> APPLIED_FPS = new LinkedHashMap<>();
    private static final Set<Integer> lastStopped = new LinkedHashSet<>();
    private static final Map<Integer, Long> firstSeenPids = new HashMap<>();
    private static final Map<Integer, Long> procStartPids = new HashMap<>();
    private static Set<Integer> targetUids = new HashSet<>();
    private static Map<Integer, Long> graceByUid = new HashMap<>();
    private static Set<Integer> graceActiveUids = new HashSet<>();

    /** 一次 /proc 扫描的结果：候选 UID 列表、包名→pid 表、SurfaceFlinger pid（替代 pidof 子进程）。 */
    private static final class ProcSnapshot {
        final Set<Integer> candidates = new TreeSet<>();
        final Map<Integer, String> uidPkg = new HashMap<>();
        final Map<String, int[]> pkgPids = new HashMap<>();
        int sfPid;
        long atNs;
    }
    private static volatile ProcSnapshot procSnapshot;
    private static int lastSfPid = -1;

    private static final class Target {
        final int pid;
        final int uid;
        final String pkg;
        final long graceUntilNs;
        Target(int pid, int uid, String pkg, long graceUntilNs) {
            this.pid = pid;
            this.uid = uid;
            this.pkg = pkg;
            this.graceUntilNs = graceUntilNs;
        }
    }

    /**
     * 单个目标的自适应节拍状态：闭环测量目标图层的实际呈现帧率，动态调节放行窗口（SIGCONT 时长），
     * 解决不同负载下“固定 0.75×vsync 放行窗口”导致的实际帧率偏离目标（轻负载限不住、重负载过度压帧）的问题。
     */
    private static final class PaceState {
        volatile double duty = 0.5;
        volatile long runNs;
        volatile String layer;
        volatile long nextMeasureAtNs;
        volatile long lastMeasureNs;
        volatile float lastFps = -1f;
        volatile int goodStreak;
        volatile int badLayerCount;
        volatile int logCount;
    }
    private static final Map<Integer, PaceState> PACE_STATES = new HashMap<>();
    /** SurfaceFlinger 是否开启 per-UID 帧率覆盖（ro.surface_flinger.enable_frame_rate_override）。 */
    private static boolean sfOverrideProp = true;
    private static volatile Target[] targets = new Target[0];
    private static volatile Map<Integer, Long> displayPeriods = new HashMap<>();
    private static volatile long lastDisplayQuery;
    private static volatile boolean displayPeriodsDirty = true;
    private static volatile long lastVsyncNs;
    private static volatile long vsyncPeriodNs = 16_666_667L;
    private static volatile long vsyncSampleAt;
    private static volatile boolean vsyncSampling;
    private static final long VSYNC_ALIGN_OFFSET_NS = 600_000L;
    private static volatile boolean running = true;
    private static volatile boolean cleaned;
    private static volatile String lastUidFile = "";
    private static volatile String lastTargetFile = "";
    private static volatile long nextTargetScanNs;
    private static int targetStableCount;
    private static int emptyScanCount;
    private static volatile boolean vsyncWanted;
    private static volatile Looper vsyncLooper;
    private static volatile int vsyncGen;
    private static volatile IBinder cachedSf;
    private static volatile Method serviceGetMethod;

    // 热更新配置（volatile 读取）
    private static volatile int fgFps;
    private static volatile int fgOverrideFps;
    private static volatile int globalReqFps;
    private static volatile int globalOverrideFps;
    private static volatile boolean pace;
    private static volatile boolean smart = true;
    private static volatile String lastCfgRaw = "";
    private static volatile boolean uidsDirty = true;
    private static volatile boolean targetRefreshNow = true;
    private static volatile long lastFullReapply;

    private static int appPid;
    private static int modeCode;
    private static FileChannel lockChannel;
    private static FileLock lock;

    private NfFpsDaemon() {}

    private static void initPaths(String pkg) {
        String base = NfFpsLimit.baseFor(pkg);
        PID_FILE = base + ".pid";
        LOCK_FILE = base + ".lock";
        UIDS_FILE = base + ".uids";
        TARGETS_FILE = base + ".targets";
        STOP_FILE = base + ".stop";
        LOG_FILE = base + ".log";
        CFG_FILE = base + ".cfg";
        STATE_FILE = base + ".state";
    }

    public static void main(String[] args) {
        if (args != null && args.length > 0 && "reset".equals(args[0])) {
            ownPkg = args.length > 1 && args[1] != null && !args[1].isEmpty() ? args[1] : DEFAULT_PKG;
            initPaths(ownPkg);
            resetFromFile();
            return;
        }
        if (args == null || args.length < 2) return;
        try {
            appPid = Integer.parseInt(args[0]);
        } catch (Throwable t) {
            return;
        }
        ownPkg = args[1] != null && !args[1].isEmpty() ? args[1] : DEFAULT_PKG;
        initPaths(ownPkg);
        if (!acquireLockRetry(25)) {
            System.exit(3);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(NfFpsDaemon::cleanup, "nf-fps-clean"));
        try {
            new File(STOP_FILE).delete();
            writeText(PID_FILE, String.valueOf(Os.getpid()));
            modeCode = resolveCode("setGameModeFrameRateOverride");
            if (modeCode <= 0) modeCode = fallbackCode();
            sfOverrideProp = readSystemPropBool("ro.surface_flinger.enable_frame_rate_override", true);
            log("start pid=" + Os.getpid() + " app=" + appPid + " pkg=" + ownPkg + " modeCode=" + modeCode
                    + " sfOvr=" + (sfOverrideProp ? 1 : 0));
            if (modeCode <= 0) {
                writeState("error=no_code");
                resetUidsFromFile();
                return;
            }
            resetUidsFromFile();
            loadSystemPackages();
            loadImePackages();
            readCfgIfChanged();
            writeState(null);
            Thread ht = new Thread(NfFpsDaemon::housekeepingLoop, "nf-fps-house");
            ht.setDaemon(true);
            ht.start();
            runMainLoop();
        } catch (Throwable t) {
            log("fatal " + t);
        } finally {
            cleanup();
        }
    }

    // ---------- SurfaceFlinger override ----------

    private static boolean setOverride(int code, int uid, float fps) {
        try {
            IBinder binder = sfBinder();
            if (binder == null) return false;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(uid);
                data.writeFloat(fps);
                boolean ok = binder.transact(code, data, reply, 0);
                reply.readException();
                return ok;
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable t) {
            cachedSf = null;
            return false;
        }
    }

    /** 缓存 ServiceManager.getService 反射与 SurfaceFlinger binder，避免每次下发都重新反射查询。 */
    private static IBinder sfBinder() throws Exception {
        IBinder b = cachedSf;
        if (b != null && b.isBinderAlive()) return b;
        Method get = serviceGetMethod;
        if (get == null) {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            get = sm.getDeclaredMethod("getService", String.class);
            get.setAccessible(true);
            serviceGetMethod = get;
        }
        b = (IBinder) get.invoke(null, "SurfaceFlingerAIDL");
        if (b == null) b = (IBinder) get.invoke(null, "SurfaceFlinger");
        cachedSf = b;
        return b;
    }

    private static int resolveCode(String symbolNeedle) {
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile("/system/bin/surfaceflinger", "r");
            byte[] hdr = new byte[64];
            f.readFully(hdr);
            ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            if ((hb.getInt(0) != 0x464c457f) || hdr[4] != 2) return -1;
            long e_phoff = hb.getLong(0x20);
            int e_phentsize = hb.getShort(0x36) & 0xffff;
            int e_phnum = hb.getShort(0x38) & 0xffff;
            long e_shoff = hb.getLong(0x28);
            int e_shentsize = hb.getShort(0x3a) & 0xffff;
            int e_shnum = hb.getShort(0x3c) & 0xffff;

            List<long[]> loads = new ArrayList<>();
            byte[] ph = new byte[56];
            for (int i = 0; i < e_phnum; i++) {
                f.seek(e_phoff + (long) i * e_phentsize);
                f.readFully(ph);
                ByteBuffer b = ByteBuffer.wrap(ph).order(ByteOrder.LITTLE_ENDIAN);
                int type = b.getInt(0);
                if (type != 1) continue; // PT_LOAD
                long off = b.getLong(8);
                long vaddr = b.getLong(16);
                long filesz = b.getLong(32);
                loads.add(new long[]{off, vaddr, filesz});
            }

            byte[] sh = new byte[64];
            for (int i = 0; i < e_shnum; i++) {
                f.seek(e_shoff + (long) i * e_shentsize);
                f.readFully(sh);
                ByteBuffer b = ByteBuffer.wrap(sh).order(ByteOrder.LITTLE_ENDIAN);
                int type = b.getInt(4);
                if (type != 11 && type != 2) continue; // SHT_DYNSYM / SHT_SYMTAB
                long symOff = b.getLong(24);
                long symSize = b.getLong(32);
                int link = b.getInt(40);
                long entsize = b.getLong(56);
                if (entsize < 24 || symSize <= 0) continue;

                byte[] linkSh = new byte[64];
                f.seek(e_shoff + (long) link * e_shentsize);
                f.readFully(linkSh);
                ByteBuffer lb = ByteBuffer.wrap(linkSh).order(ByteOrder.LITTLE_ENDIAN);
                long strOff = lb.getLong(24);
                long strSize = lb.getLong(32);
                if (strSize <= 0 || strSize > 4_000_000L) continue;
                byte[] strtab = new byte[(int) strSize];
                f.seek(strOff);
                f.readFully(strtab);

                byte[] sym = new byte[24];
                long count = symSize / entsize;
                for (long j = 0; j < count; j++) {
                    f.seek(symOff + j * entsize);
                    f.readFully(sym);
                    ByteBuffer sb = ByteBuffer.wrap(sym).order(ByteOrder.LITTLE_ENDIAN);
                    int stName = sb.getInt(0);
                    long stValue = sb.getLong(8);
                    long stSize = sb.getLong(16);
                    if (stName <= 0 || stName >= strtab.length || stSize <= 0 || stSize > 4096) continue;
                    String name = cstr(strtab, stName);
                    if (!name.contains("BpSurfaceComposer") || !name.contains(symbolNeedle)) continue;
                    long fileOff = mapVaddr(loads, stValue);
                    if (fileOff < 0) fileOff = stValue;
                    int len = (int) Math.min(stSize, 1024);
                    byte[] code = new byte[len];
                    f.seek(fileOff);
                    f.readFully(code);
                    int imm = scanMovzW1(code);
                    if (imm > 0) return imm;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (f != null) try { f.close(); } catch (Throwable ignored) {}
        }
        return -1;
    }

    private static long mapVaddr(List<long[]> loads, long vaddr) {
        for (long[] l : loads) {
            if (vaddr >= l[1] && vaddr < l[1] + l[2]) return l[0] + (vaddr - l[1]);
        }
        return -1;
    }

    private static String cstr(byte[] tab, int off) {
        int end = off;
        while (end < tab.length && tab[end] != 0 && end - off < 200) end++;
        return new String(tab, off, end - off, StandardCharsets.UTF_8);
    }

    private static int scanMovzW1(byte[] code) {
        for (int i = 0; i + 4 <= code.length; i += 4) {
            int w = (code[i] & 0xff) | ((code[i + 1] & 0xff) << 8)
                    | ((code[i + 2] & 0xff) << 16) | ((code[i + 3] & 0xff) << 24);
            if ((w & 0xff800000) == 0x52800000 && (w & 0x1f) == 1 && ((w >>> 21) & 3) == 0) {
                int imm = (w >>> 5) & 0xffff;
                if (imm >= 1 && imm <= 512) return imm;
            }
        }
        return -1;
    }

    private static int fallbackCode() {
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= 37) return 59;
        if (sdk == 36) return 57;
        if (sdk == 35) return 55;
        if (sdk == 34) return 53;
        if (sdk == 33) return 51;
        return -1;
    }

    // ---------- 配置热更新 / 状态文件 ----------

    private static void readCfgIfChanged() {
        String s = readText(CFG_FILE);
        if (s == null) return;
        s = s.trim();
        if (s.isEmpty() || s.equals(lastCfgRaw)) return;
        lastCfgRaw = s;
        int nf = fgFps, nfgo = fgOverrideFps, ng = globalReqFps, ngo = globalOverrideFps;
        boolean np = pace, ns = smart;
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            try {
                int iv = Integer.parseInt(v);
                if ("fg".equals(k)) nf = iv;
                else if ("fgo".equals(k)) nfgo = iv;
                else if ("g".equals(k)) ng = iv;
                else if ("go".equals(k)) ngo = iv;
                else if ("pace".equals(k)) np = iv != 0;
                else if ("smart".equals(k)) ns = iv != 0;
            } catch (Throwable ignored) {}
        }
        int oldFg = fgFps;
        fgFps = Math.max(0, Math.min(1200, nf));
        fgOverrideFps = Math.max(0, Math.min(1200, nfgo));
        globalReqFps = Math.max(0, Math.min(1200, ng));
        globalOverrideFps = Math.max(0, Math.min(1200, ngo));
        // 60Hz 屏幕上目标 ≥60fps 时不能再用 SIGSTOP/SIGCONT 节拍：和 vsync 同频的暂停会让应用频繁错过 vsync，
        // 实测 M8 设 60 反而掉到 ~21fps（功耗也失真）。此时直接按不限帧处理，释放节拍目标。
        boolean nativeRateBypass = vsyncPeriodNs >= 15_000_000L && fgFps >= 59;
        boolean newPace = np && fgFps > 0 && !nativeRateBypass;
        if (oldFg != fgFps || !np) {
            synchronized (TARGET_LOCK) { PACE_STATES.clear(); }
        }
        pace = newPace;
        smart = ns;
        targetRefreshNow = true; // 配置任意变化：下一轮家政周期重扫前台目标并按新值下发
        if (!pace && !needTargetsForOverride()) releaseTargets();
        uidsDirty = true;
        notifySched();
        writeState(null);
        log("cfg " + s + " pace=" + pace);
    }

    private static boolean needTargetsForOverride() {
        return fgOverrideFps > 0 && fgOverrideFps != globalOverrideFps;
    }

    private static void writeState(String extra) {
        synchronized (STATE_LOCK) {
            String s = "running=" + (running && !cleaned ? 1 : 0)
                    + ";pid=" + Os.getpid()
                    + ";fg=" + fgFps
                    + ";fgo=" + fgOverrideFps
                    + ";g=" + globalReqFps
                    + ";go=" + globalOverrideFps
                    + ";pace=" + (pace ? 1 : 0)
                    + ";smart=" + (smart ? 1 : 0)
                    + ";targets=" + targets.length
                    + (extra != null && !extra.isEmpty() ? ";" + extra : "");
            writeText(STATE_FILE, s);
        }
    }

    // ---------- UID 维护 ----------

    private static void loadSystemPackages() {
        Process p = null;
        BufferedReader r = null;
        try {
            p = new ProcessBuilder("/system/bin/pm", "list", "packages", "-s").redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 128);
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("package:")) {
                    String pkg = line.substring(8).trim();
                    if (!pkg.isEmpty()) SYSTEM_PACKAGES.add(pkg);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (p != null) try { p.waitFor(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 读取系统属性（app_process 下可用反射访问 android.os.SystemProperties）。
     */
    private static boolean readSystemPropBool(String key, boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("get", String.class);
            get.setAccessible(true);
            Object v = get.invoke(null, key);
            if (v == null) return def;
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) return def;
            return "1".equals(s) || "true".equalsIgnoreCase(s) || "yes".equalsIgnoreCase(s);
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * 输入法进程不做整进程暂停（否则打字时 SIGSTOP 会让按键/候选响应卡顿，甚至冻住输入法）。
     * 通用做法：从各用户 settings_secure.xml 读 enabled_input_methods / default_input_method，解析组件包名；
     * 读不到时退回常见输入法包名表。
     */
    private static void loadImePackages() {
        final Set<String> known = new HashSet<>(Arrays.asList(
                "com.android.inputmethod.latin",
                "com.google.android.inputmethod.latin",
                "com.iflytek.inputmethod",
                "com.sohu.inputmethod.sogou",
                "com.baidu.input",
                "com.baidu.input_mi",
                "com.baidu.input_huawei",
                "com.miui.securityinputmethod",
                "com.samsung.android.honeyboard",
                "com.touchtype.swiftkey"
        ));
        SKIP_PACKAGES.addAll(known);
        try {
            File usersDir = new File("/data/system/users");
            File[] users = usersDir.listFiles();
            if (users == null) return;
            Pattern p = Pattern.compile("name=\"[^\"]*input_method[^\"]*\"\\s+value=\"([^\"]+)\"");
            for (File u : users) {
                File f = new File(u, "settings_secure.xml");
                if (!f.isFile()) continue;
                String xml = readText(f.getAbsolutePath());
                if (xml == null || xml.isEmpty()) continue;
                Matcher m = p.matcher(xml);
                while (m.find()) {
                    String val = m.group(1);
                    if (val == null || val.isEmpty()) continue;
                    for (String comp : val.split(":")) {
                        int slash = comp.indexOf('/');
                        if (slash <= 0) continue;
                        String pkg = comp.substring(0, slash).trim();
                        if (pkg.startsWith("com.") || pkg.startsWith("org.")) SKIP_PACKAGES.add(pkg);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void notifySched() {
        synchronized (SCHED_LOCK) {
            schedSeq++;
            SCHED_LOCK.notifyAll();
        }
    }

    /** 主循环等待：若等待前已有新状态变化（seq 变了）立即返回，避免丢通知睡满超时。 */
    private static void waitSched(long seq, long maxMs) {
        if (!running || stopSeen) return;
        long ms = Math.max(10L, Math.min(maxMs, 5000L));
        synchronized (SCHED_LOCK) {
            if (seq != schedSeq || !running || stopSeen) return;
            try { SCHED_LOCK.wait(ms); } catch (InterruptedException ignored) {}
        }
    }

    private static boolean hasActivePacedTarget(long nowNs) {
        Target[] t = targets;
        for (Target x : t) if (nowNs >= x.graceUntilNs) return true;
        return false;
    }

    /**
     * 单一家政线程（低优先级，每秒一醒）：配置/停止检查、UID 下发、目标扫描、vsync 生命周期。
     * 替代原来的 uidLoop(300ms) + targetLoop(400ms) 两个线程常驻轮询。
     */
    private static void housekeepingLoop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) {}
        long lastUid = 0;
        long lastApp = 0;
        long lastCfg = 0;
        while (running) {
            long now = System.nanoTime();
            try {
                if (new File(STOP_FILE).exists()) {
                    stopSeen = true;
                    notifySched();
                    break;
                }
                if (now - lastCfg >= 1_000_000_000L) {
                    lastCfg = now;
                    try { readCfgIfChanged(); } catch (Throwable t) { log("cfg " + t); }
                }
                if (now - lastApp >= 5_000_000_000L) {
                    lastApp = now;
                    if (!appAlive()) {
                        log("app gone");
                        stopSeen = true;
                        notifySched();
                        break;
                    }
                }
                checkGraceState(now);
                boolean need = pace || needTargetsForOverride();
                if (!need) {
                    if (targets.length > 0 || !targetUids.isEmpty() || !lastTargetFile.isEmpty()) releaseTargets();
                    nextTargetScanNs = 0;
                } else if (targetRefreshNow || nextTargetScanNs == 0 || now >= nextTargetScanNs) {
                    targetRefreshNow = false;
                    refreshTargets();
                }
                if (uidsDirty || now - lastUid >= 20_000_000_000L) {
                    uidsDirty = false;
                    lastUid = now;
                    try { refreshUids(); } catch (Throwable t) { log("uid " + t); }
                }
                if (pace && hasActivePacedTarget(now)) {
                    try { updatePaceMeasurements(); } catch (Throwable t) { log("pace " + t); }
                }
                boolean active = pace && hasActivePacedTarget(now);
                if (active) {
                    if (!vsyncSampling) startVsyncTracker();
                } else if (vsyncSampling) {
                    stopVsyncTracker();
                }
            } catch (Throwable t) {
                log("house " + t);
            }
            if (!running) break;
            try { Thread.sleep(1000L); } catch (InterruptedException ignored) {}
        }
    }

    private static void refreshUids() {
        if (!running) return;
        ProcSnapshot snap = scanProcesses();
        procSnapshot = snap;
        Set<Integer> candidates = snap.candidates;
        Set<Integer> tgt;
        Map<Integer, Long> grace;
        synchronized (TARGET_LOCK) {
            tgt = new HashSet<>(targetUids);
            grace = new HashMap<>(graceByUid);
        }
        int fgo = fgOverrideFps;
        int go = globalOverrideFps;
        long now = System.nanoTime();
        boolean sfChanged = snap.sfPid != lastSfPid;
        if (sfChanged) lastSfPid = snap.sfPid;
        // 全量重下发：仅在 SurfaceFlinger 进程变化（SF 重启丢 override）或每 10 分钟兜底时做
        boolean force = sfChanged || now - lastFullReapply > 600_000_000_000L;
        synchronized (UID_LOCK) {
            if (!running) return;
            // 已不存在或已变为豁免的 UID：清掉 override
            for (Iterator<Map.Entry<Integer, Integer>> it = APPLIED_FPS.entrySet().iterator(); it.hasNext();) {
                Map.Entry<Integer, Integer> e = it.next();
                int uid = e.getKey();
                if (candidates.contains(uid)) continue;
                if (e.getValue() != 0) setOverride(modeCode, uid, 0f);
                it.remove();
            }
            for (int uid : candidates) {
                int desired;
                if (tgt.contains(uid) && fgo > 0) {
                    Long gu = grace.get(uid);
                    boolean inGrace = gu != null && now < gu;
                    desired = inGrace ? 0 : fgo;
                } else {
                    desired = go;
                }
                Integer prev = APPLIED_FPS.get(uid);
                if (prev == null || prev != desired || force) {
                    if (setOverride(modeCode, uid, desired)) APPLIED_FPS.put(uid, desired);
                }
            }
            if (force) lastFullReapply = now;
            writeUidsLocked();
        }
    }

    private static boolean isOverrideExemptPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (pkg.equals(ownPkg)) return true;
        if (SKIP_PACKAGES.contains(pkg)) return true;
        if (pkg.startsWith("com.android.providers.")) return true;
        if (pkg.startsWith("com.android.networkstack")) return true;
        if (pkg.startsWith("com.google.android.networkstack")) return true;
        return false;
    }

    /** 直接 stat /proc/<pid> 取属主 UID：一次 syscall 代替读几十行 status，降低守护自身占用。 */
    private static int readUidByStat(String procPath) {
        try {
            return Os.stat(procPath).st_uid;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void writeUidsLocked() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : APPLIED_FPS.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey());
        }
        String s = sb.toString();
        if (!s.equals(lastUidFile)) {
            lastUidFile = s;
            writeText(UIDS_FILE, s);
        }
    }

    private static void resetUidsFromFile() {
        String s = readText(UIDS_FILE);
        if (s == null || s.trim().isEmpty()) return;
        if (modeCode <= 0) modeCode = fallbackCode();
        if (modeCode <= 0) return;
        for (String part : s.split("[,\\s]+")) {
            try {
                int uid = Integer.parseInt(part.trim());
                if (uid > 0) setOverride(modeCode, uid, 0f);
            } catch (Throwable ignored) {}
        }
        new File(UIDS_FILE).delete();
    }

    private static void resetFromFile() {
        modeCode = resolveCode("setGameModeFrameRateOverride");
        if (modeCode <= 0) modeCode = fallbackCode();
        if (modeCode <= 0) return;
        resetUidsFromFile();
    }

    // ---------- 被限帧应用目标 ----------

    private static void checkGraceState(long now) {
        Set<Integer> active = new HashSet<>();
        Map<Integer, Long> grace;
        synchronized (TARGET_LOCK) {
            grace = new HashMap<>(graceByUid);
        }
        for (Map.Entry<Integer, Long> e : grace.entrySet()) {
            if (e.getValue() != null && e.getValue() > now) active.add(e.getKey());
        }
        boolean changed;
        synchronized (TARGET_LOCK) {
            changed = !active.equals(graceActiveUids);
            if (changed) graceActiveUids = active;
        }
        if (changed) uidsDirty = true;
    }

    private static void refreshTargets() {
        Map<String, Long> appFrameNs = visibleAppFrameNs();
        long now = System.nanoTime();
        double uptimeSec = Double.NaN;
        List<Target> nextList = new ArrayList<>();
        Set<Integer> nextPidSet = new HashSet<>();
        for (Map.Entry<String, Long> e : appFrameNs.entrySet()) {
            String key = e.getKey();
            int bar = key == null ? -1 : key.indexOf('|');
            if (bar <= 0 || bar + 1 >= key.length()) continue;
            int userId;
            try { userId = Integer.parseInt(key.substring(0, bar)); } catch (Throwable t) { continue; }
            String pkg = key.substring(bar + 1);
            for (int pid : findPids(pkg)) {
                if (containsTarget(nextList, pid) || !pidAlive(pid)) continue;
                if (!pidBelongsToUser(pid, userId)) continue; // 分身与主空间同包名：只节拍当前可见那个用户空间的进程
                long firstSeen;
                synchronized (TARGET_LOCK) {
                    Long fs = firstSeenPids.get(pid);
                    if (fs == null) {
                        fs = now;
                        firstSeenPids.put(pid, fs);
                    }
                    firstSeen = fs;
                    Long ps = procStartPids.get(pid);
                    if (ps == null) {
                        if (Double.isNaN(uptimeSec)) uptimeSec = readUptimeSec();
                        ps = procStartNanos(pid, uptimeSec, now);
                        procStartPids.put(pid, ps);
                    }
                    long graceUntil = NfFpsPolicy.graceUntil(smart, now, firstSeen, ps,
                            NfFpsPolicy.GRACE_WARM_NS, NfFpsPolicy.GRACE_COLD_NS);
                    int uid = readUidByStat("/proc/" + pid);
                    nextList.add(new Target(pid, uid, pkg, graceUntil));
                    PaceState st = PACE_STATES.get(pid);
                    if (st == null) {
                        st = new PaceState();
                        st.duty = defaultDuty();
                        st.runNs = defaultRunWindowNs(1_000_000_000L / Math.max(1, fgFps));
                        st.nextMeasureAtNs = graceUntil + 1_600_000_000L;
                        PACE_STATES.put(pid, st);
                    }
                }
                nextPidSet.add(pid);
            }
        }
        Target[] next = nextList.toArray(new Target[0]);
        Set<Integer> nextUids = new HashSet<>();
        Map<Integer, Long> nextGrace = new HashMap<>();
        for (Target t : next) {
            if (t.uid < 10000) continue;
            nextUids.add(t.uid);
            Long old = nextGrace.get(t.uid);
            if (old == null || t.graceUntilNs > old) nextGrace.put(t.uid, t.graceUntilNs);
        }
        boolean changed;
        boolean logTargets = false;
        String targetLine = "";
        synchronized (TARGET_LOCK) {
            if (!running) return;
            firstSeenPids.keySet().retainAll(nextPidSet);
            procStartPids.keySet().retainAll(nextPidSet);
            PACE_STATES.keySet().retainAll(nextPidSet);
            Target[] old = targets;
            changed = old.length != next.length;
            if (!changed) {
                for (Target t : next) {
                    if (!containsTarget(old, t.pid)) {
                        changed = true;
                        break;
                    }
                }
            }
            targets = next;
            for (Target t : old) {
                if (!containsTarget(next, t.pid)) kill(t.pid, 18); // CONT removed
            }
            boolean uidChanged = !nextUids.equals(targetUids);
            targetUids = nextUids;
            graceByUid = nextGrace;
            if (uidChanged) uidsDirty = true;
            StringBuilder sb = new StringBuilder();
            for (Target t : next) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t.pid);
            }
            String s = sb.toString();
            if (!s.equals(lastTargetFile)) {
                lastTargetFile = s;
                writeText(TARGETS_FILE, s);
                targetLine = s;
                logTargets = true;
            }
        }
        // 自适应扫描节奏：有可见目标 2.5s（刚变化后 1s 快跟）；无目标逐步退避到 10s
        long intervalMs;
        if (next.length > 0) {
            emptyScanCount = 0;
            targetStableCount = changed ? 0 : targetStableCount + 1;
            intervalMs = changed ? 1000L : 2500L;
        } else {
            targetStableCount = 0;
            if (changed) emptyScanCount = 0;
            else if (emptyScanCount < 4) emptyScanCount++;
            switch (emptyScanCount) {
                case 0: intervalMs = 1500L; break;
                case 1: intervalMs = 2000L; break;
                case 2: intervalMs = 4000L; break;
                case 3: intervalMs = 8000L; break;
                default: intervalMs = 10000L; break;
            }
        }
        nextTargetScanNs = System.nanoTime() + intervalMs * 1_000_000L;
        if (changed) writeState(null);
        notifySched();
        if (logTargets) log("targets " + targetLine + " n=" + next.length + " next=" + intervalMs + "ms");
    }

    private static boolean containsTarget(List<Target> list, int pid) {
        for (Target t : list) if (t.pid == pid) return true;
        return false;
    }

    private static boolean containsTarget(Target[] arr, int pid) {
        for (Target t : arr) if (t.pid == pid) return true;
        return false;
    }

    /**
     * 收集所有显示（物理屏 display 0 + 各虚拟屏）上的可见应用窗口，并记录该显示的一帧时长。
     * 虚拟屏里顶层 Activity 可能不是默认屏的 ResumedActivity，单独查 ResumedActivity 会漏掉；
     * 这里只读取 `dumpsys window visible-apps`，在 Java 侧过滤（不再另起 grep 子进程）。
     */
    private static Map<String, Long> visibleAppFrameNs() {
        long now = System.nanoTime();
        Map<Integer, Long> periods = displayPeriods;
        if (periods.isEmpty() || displayPeriodsDirty || now - lastDisplayQuery > 30_000_000_000L) {
            periods = queryDisplayPeriods();
            displayPeriods = periods;
            displayPeriodsDirty = false;
            lastDisplayQuery = now;
        }
        Map<String, Long> out = new LinkedHashMap<>();
        Process p = null;
        BufferedReader r = null;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "window", "visible-apps")
                    .redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 256);
            String line;
            int displayId = -1;
            int lines = 0;
            boolean finished = false;
            while ((line = r.readLine()) != null && lines++ < 2000) {
                int di = line.indexOf("Display: mDisplayId=");
                if (di >= 0) {
                    int i = di + 20;
                    int j = i;
                    while (j < line.length() && line.charAt(j) >= '0' && line.charAt(j) <= '9') j++;
                    if (j > i) {
                        try { displayId = Integer.parseInt(line.substring(i, j)); } catch (Throwable ignored) {}
                    }
                    continue;
                }
                boolean windowLine = line.contains("mObscuringWindow=Window{")
                        || line.contains("mHoldScreenWindow=Window{")
                        || line.contains("mCurrentFocus=Window{")
                        || line.contains("mFocusedWindow=Window{");
                int wpos = line.indexOf("Window #");
                if (wpos >= 0 && line.indexOf("Window{", wpos) > wpos) windowLine = true;
                if (!windowLine || displayId < 0) continue;
                Matcher m = RESUMED_PKG.matcher(line);
                if (!m.find()) continue;
                int userId = -1;
                try { userId = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
                String pkg = m.group(2);
                if (pkg == null || pkg.isEmpty() || userId < 0 || skipPacePackage(pkg)) continue;
                Long frameNs = periods.get(displayId);
                if (frameNs == null || frameNs <= 0) frameNs = 16_666_667L;
                String key = userId + "|" + pkg;
                Long old = out.get(key);
                if (old == null || frameNs < old) out.put(key, frameNs);
            }
            if (lines >= 2000) finished = true;
        } catch (Throwable ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { p.waitFor(); } catch (Throwable ignored) {}
            }
        }
        return out;
    }

    private static Map<Integer, Long> queryDisplayPeriods() {
        Map<Integer, Long> map = new HashMap<>();
        Process p = null;
        BufferedReader r = null;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "display").redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 256);
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.contains("mBaseDisplayInfo=DisplayInfo")) continue;
                int id = -1;
                int i = line.indexOf("displayId ");
                if (i >= 0) {
                    int j = i + 10;
                    int start = j;
                    while (j < line.length() && line.charAt(j) >= '0' && line.charAt(j) <= '9') j++;
                    if (j > start) { try { id = Integer.parseInt(line.substring(start, j)); } catch (Throwable ignored) {} }
                }
                float hz = 0f;
                i = line.indexOf("renderFrameRate ");
                if (i >= 0) {
                    int j = i + 16;
                    int start = j;
                    while (j < line.length() && (Character.isDigit(line.charAt(j)) || line.charAt(j) == '.')) j++;
                    if (j > start) { try { hz = Float.parseFloat(line.substring(start, j)); } catch (Throwable ignored) {} }
                }
                if (id >= 0 && hz >= 1f && hz <= 240f) {
                    map.put(id, Math.round(1_000_000_000.0 / hz));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { p.waitFor(); } catch (Throwable ignored) {}
            }
        }
        return map;
    }

    /**
     * 节拍限帧跳过：自身、跳过表（系统核心/网络/热点蓝牙/权限弹窗/输入法等）。
     * 普通系统应用（uid>=10000，如桌面、相册、Chrome 等预装应用）不跳过，按用户要求同样受全局限帧约束。
     */
    private static boolean skipPacePackage(String pkg) {
        if (pkg.equals(ownPkg)) return true;
        if (SKIP_PACKAGES.contains(pkg)) return true;
        if (pkg.startsWith("com.android.providers.")) return true;
        if (pkg.startsWith("com.android.networkstack")) return true;
        if (pkg.startsWith("com.google.android.networkstack")) return true;
        return false;
    }

    /** uid 是否属于指定用户空间（多用户/分身同包名区分：uid/100000 = userId）。 */
    private static boolean pidBelongsToUser(int pid, int userId) {
        int uid = readUidByStat("/proc/" + pid);
        return uid >= 0 && uid / 100000 == userId;
    }

    /** 全量 /proc 扫描一次：候选 UID、包名→pid、SurfaceFlinger pid。不调用任何外部子进程。 */
    private static ProcSnapshot scanProcesses() {
        ProcSnapshot s = new ProcSnapshot();
        s.atNs = System.nanoTime();
        String[] names = new File("/proc").list();
        if (names == null) return s;
        int self = Os.getpid();
        Map<String, List<Integer>> tmp = new HashMap<>();
        for (String n : names) {
            if (!isDigits(n)) continue;
            int pid;
            try { pid = Integer.parseInt(n); } catch (Throwable t) { continue; }
            int uid = readUidByStat("/proc/" + n);
            if (uid < 0) continue;
            if (uid == 1000 && s.sfPid == 0) {
                String sc = readCmdline(pid);
                if (sc.contains("surfaceflinger")) s.sfPid = pid;
                continue;
            }
            if (uid < 10000 || pid == self) continue;
            String cmd = readCmdline(pid);
            if (cmd.isEmpty()) continue;
            String pkg = cmd;
            int colon = pkg.indexOf(':');
            if (colon > 0) pkg = pkg.substring(0, colon);
            if (pkg.isEmpty()) continue;
            if (!s.uidPkg.containsKey(uid)) s.uidPkg.put(uid, pkg);
            if (!isOverrideExemptPkg(pkg)) s.candidates.add(uid);
            List<Integer> list = tmp.get(pkg);
            if (list == null) {
                list = new ArrayList<>(2);
                tmp.put(pkg, list);
            }
            list.add(pid);
        }
        for (Map.Entry<String, List<Integer>> e : tmp.entrySet()) {
            List<Integer> l = e.getValue();
            int[] arr = new int[l.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = l.get(i);
            s.pkgPids.put(e.getKey(), arr);
        }
        return s;
    }

    private static boolean pidAlive(int pid) {
        if (pid <= 1) return false;
        try { return Os.stat("/proc/" + pid) != null; } catch (Throwable t) { return false; }
    }

    private static boolean cmdMatches(int pid, String pkg) {
        String c = readCmdline(pid);
        return !c.isEmpty() && (c.equals(pkg) || c.startsWith(pkg + ":"));
    }

    /** 从 /proc 扫描缓存取包名对应 pid，缓存失效时重扫一次；不再启动 pidof 子进程。 */
    private static int[] findPids(String pkg) {
        if (pkg == null || pkg.isEmpty()) return EMPTY_PIDS;
        ProcSnapshot s = procSnapshot;
        int[] got = s == null ? null : s.pkgPids.get(pkg);
        if (validPids(got, pkg)) return got;
        s = scanProcesses();
        procSnapshot = s;
        got = s.pkgPids.get(pkg);
        if (validPids(got, pkg)) return got;
        return EMPTY_PIDS;
    }

    private static boolean validPids(int[] pids, String pkg) {
        if (pids == null || pids.length == 0) return false;
        for (int p : pids) if (!cmdMatches(p, pkg)) return false;
        return true;
    }

    private static String readCmdline(int pid) {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] b = new byte[256];
            int n = in.read(b);
            if (n <= 0) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(n, 128); i++) {
                char ch = (char) (b[i] & 0xff);
                if (ch == 0) break;
                sb.append(ch);
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static double readUptimeSec() {
        String s = readText("/proc/uptime");
        if (s == null) return -1;
        int sp = s.indexOf(' ');
        if (sp < 0) sp = s.length();
        try { return Double.parseDouble(s.substring(0, sp).trim()); } catch (Throwable t) { return -1; }
    }

    /** /proc/<pid>/stat 第 22 字段 starttime（单位 10ms）换算成纳秒时间基准；失败返回 0。 */
    private static long procStartNanos(int pid, double uptimeSec, long nowNs) {
        if (uptimeSec <= 0) return 0;
        String stat = readText("/proc/" + pid + "/stat");
        if (stat == null) return 0;
        int close = stat.lastIndexOf(')');
        if (close < 0 || close + 2 >= stat.length()) return 0;
        String[] parts = stat.substring(close + 2).trim().split("\\s+");
        if (parts.length <= 19) return 0;
        try {
            long ticks = Long.parseLong(parts[19]);
            double ageSec = uptimeSec - ticks / 100.0;
            if (ageSec < 0) ageSec = 0;
            return nowNs - (long) (ageSec * 1_000_000_000.0);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void releaseTargets() {
        synchronized (TARGET_LOCK) {
            for (int pid : lastStopped) kill(pid, 18);
            lastStopped.clear();
            targets = new Target[0];
            targetUids = new HashSet<>();
            graceByUid = new HashMap<>();
            graceActiveUids = new HashSet<>();
            firstSeenPids.clear();
            procStartPids.clear();
            PACE_STATES.clear();
            lastTargetFile = "";
            writeText(TARGETS_FILE, "");
        }
        uidsDirty = true;
        notifySched();
    }

    // ---------- 主循环 ----------

    private static void runMainLoop() {
        long cycleStart = 0;
        while (running && !stopSeen) {
            long now = System.nanoTime();
            if (!pace) {
                cycleStart = 0;
                long seq = schedSeq;
                waitSched(seq, 5000L);
                continue;
            }
            Target[] snap = targets;
            boolean anyActive = false;
            long nextGrace = Long.MAX_VALUE;
            for (Target t : snap) {
                if (now >= t.graceUntilNs) {
                    anyActive = true;
                } else if (t.graceUntilNs < nextGrace) {
                    nextGrace = t.graceUntilNs;
                }
            }
            if (!anyActive) {
                // 没有已过宽限期的目标：长睡等事件（最多 1 秒），不再按帧周期空转
                cycleStart = 0;
                long seq = schedSeq;
                long waitMs = 1000L;
                if (nextGrace != Long.MAX_VALUE) {
                    long d = nextGrace - now;
                    waitMs = Math.max(5L, Math.min(1000L, (d + 999_999L) / 1_000_000L));
                }
                waitSched(seq, waitMs);
                continue;
            }
            if (cycleStart == 0) {
                if (!vsyncSampling) startVsyncTracker();
                cycleStart = initialAlignedStart();
            }
            long period = Math.max(1_000_000L, 1_000_000_000L / Math.max(1, fgFps));
            long late = now - cycleStart;
            if (late > 3_000_000L) {
                long wanted = cycleStart + ((late / period) + 1) * period;
                cycleStart = alignedCycleStart(wanted);
                if (cycleStart < now + 500_000L) cycleStart = alignedCycleStart(wanted + period);
            }
            boolean anyCycleActive = false;
            for (Target t : snap) {
                if (cycleStart >= t.graceUntilNs) { anyCycleActive = true; break; }
            }
            if (anyCycleActive) {
                synchronized (TARGET_LOCK) {
                    if (!running || cleaned) return;
                    lastStopped.clear();
                    for (Target t : snap) {
                        if (cycleStart >= t.graceUntilNs) {
                            lastStopped.add(t.pid);
                            kill(t.pid, 18); // SIGCONT
                        }
                    }
                }
                long[] deadlines = new long[snap.length];
                int n = 0;
                for (Target t : snap) {
                    if (cycleStart < t.graceUntilNs) continue;
                    long run = runWindowNs(t, period);
                    long d = cycleStart + run;
                    boolean seen = false;
                    for (int k = 0; k < n; k++) if (deadlines[k] == d) { seen = true; break; }
                    if (!seen) deadlines[n++] = d;
                }
                Arrays.sort(deadlines, 0, n);
                for (int k = 0; k < n; k++) {
                    if (!sleepUntil(deadlines[k])) return;
                    synchronized (TARGET_LOCK) {
                        if (!running || cleaned) return;
                        Target[] cur = targets;
                        for (Target t : snap) {
                            if (cycleStart < t.graceUntilNs) continue;
                            if (!containsTarget(cur, t.pid)) continue; // 已切走的目标不再暂停
                            if (cycleStart + runWindowNs(t, period) <= deadlines[k]) kill(t.pid, 19); // SIGSTOP
                        }
                    }
                }
            }
            long after = System.nanoTime();
            long wanted = cycleStart + period;
            if (after > wanted + 2_000_000L) {
                wanted += ((after - wanted) / period + 1) * period;
            }
            long nextStart = alignedCycleStart(wanted);
            if (nextStart < after + 500_000L) nextStart = alignedCycleStart(wanted + period);
            if (!sleepUntil(nextStart)) return;
            cycleStart = nextStart;
        }
    }

    /**
     * 低频 vsync 采样（低优先级线程）：只在存在活跃节拍目标时运行，稳定期每 1000ms 采一对连续帧（约 2 次回调/秒），
     * 发现疑似刷新率切档时改为 250ms 快速确认；没有活跃目标或退出节拍时整体停止，零回调。
     */
    private static void startVsyncTracker() {
        final int gen;
        synchronized (NfFpsDaemon.class) {
            if (vsyncSampling || !running) return;
            vsyncSampling = true;
            vsyncWanted = true;
            gen = ++vsyncGen;
        }
        Thread t = new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                Looper.prepare();
                final Looper lp = Looper.myLooper();
                synchronized (NfFpsDaemon.class) {
                    if (gen != vsyncGen) {
                        if (lp != null) lp.quit();
                        return;
                    }
                    vsyncLooper = lp;
                }
                final Choreographer ch = Choreographer.getInstance();
                ch.postFrameCallback(new Choreographer.FrameCallback() {
                    long firstTs;
                    boolean waitingSecond;
                    boolean havePeriod;
                    long candPeriod;
                    int candCount;
                    @Override
                    public void doFrame(long ts) {
                        if (!running || !pace || !vsyncWanted) {
                            if (lp != null) lp.quit();
                            return;
                        }
                        if (!waitingSecond) {
                            waitingSecond = true;
                            firstTs = ts;
                            ch.postFrameCallback(this);
                            return;
                        }
                        waitingSecond = false;
                        long d = ts - firstTs;
                        long delayMs = 1000L;
                        if (d >= 4_000_000L && d <= 40_000_000L) {
                            if (!havePeriod) {
                                vsyncPeriodNs = d;
                                havePeriod = true;
                                displayPeriodsDirty = true;
                                targetRefreshNow = true;
                            } else if (Math.abs(d - vsyncPeriodNs) > 1_000_000L) {
                                if (candCount > 0 && Math.abs(d - candPeriod) < 500_000L) candCount++;
                                else { candPeriod = d; candCount = 1; }
                                delayMs = 250L;
                                if (candCount >= 3) {
                                    vsyncPeriodNs = candPeriod;
                                    candCount = 0;
                                    displayPeriodsDirty = true;
                                    targetRefreshNow = true;
                                    delayMs = 1000L;
                                }
                            } else {
                                candCount = 0;
                            }
                        }
                        lastVsyncNs = ts;
                        vsyncSampleAt = System.nanoTime();
                        ch.postFrameCallbackDelayed(this, delayMs);
                    }
                });
                Looper.loop();
            } catch (Throwable ignored) {
            } finally {
                synchronized (NfFpsDaemon.class) {
                    if (vsyncGen == gen) {
                        vsyncSampling = false;
                        vsyncLooper = null;
                    }
                }
            }
        }, "nf-fps-vsync");
        t.setDaemon(true);
        t.start();
    }

    /** 停止 vsync 采样线程（目标全部进入宽限期/消失，或退出节拍时），避免空转唤醒。 */
    private static void stopVsyncTracker() {
        Looper lp;
        synchronized (NfFpsDaemon.class) {
            vsyncWanted = false;
            lp = vsyncLooper;
            vsyncGen++;
            vsyncSampling = false;
            vsyncLooper = null;
        }
        if (lp != null) {
            try { lp.quit(); } catch (Throwable ignored) {}
        }
    }

    private static long initialAlignedStart() {
        return alignedCycleStart(System.nanoTime() + 1_000_000L);
    }

    /**
     * 把目标时间对齐到 vsync 网格，且保证返回值一定在当前时间之后；
     * 若目标已落后，直接跳到后面的对齐点，避免每轮只加一帧仍落在过去导致空转。
     */
    private static long alignedCycleStart(long targetNs) {
        long base = lastVsyncNs;
        long frame = vsyncPeriodNs;
        long now = System.nanoTime();
        if (base <= 0 || frame < 4_000_000L || frame > 40_000_000L) {
            return Math.max(targetNs, now + 500_000L);
        }
        double k = Math.rint((double) (targetNs - VSYNC_ALIGN_OFFSET_NS - base) / (double) frame);
        long next = base + Math.round(k * (double) frame) + VSYNC_ALIGN_OFFSET_NS;
        long min = now + 500_000L;
        if (next < min) {
            long steps = (long) Math.ceil((double) (min - next) / (double) frame);
            if (steps > 0 && steps < 1_000_000L) next += steps * frame;
            else return now + 1_000_000L;
        }
        return next;
    }

    /**
     * 默认占空比：目标帧率 / 屏幕刷新率（60Hz 下 30→0.5、20→0.33、15→0.25、10→0.17）。
     * 只是自适应闭环的起点；随后由 updatePaceMeasurements 按实测呈现帧率修正。
     */
    private static double defaultDuty() {
        long vp = vsyncPeriodNs;
        double hz = (vp >= 4_000_000L && vp <= 40_000_000L) ? 1_000_000_000.0 / vp : 60.0;
        if (hz < 30.0) hz = 30.0;
        if (hz > 240.0) hz = 240.0;
        double duty = fgFps / hz;
        return Math.max(0.04, Math.min(0.92, duty));
    }

    private static long defaultRunWindowNs(long period) {
        return clampRunNs(Math.round(defaultDuty() * period), period);
    }

    private static long clampRunNs(long run, long period) {
        long min = 120_000L;
        long max = Math.max(min, period - 600_000L);
        return Math.max(min, Math.min(max, run));
    }

    /** 每个目标的放行窗口（SIGCONT 时长）：优先取自适应状态里的 runNs，否则用默认占空比。 */
    private static long runWindowNs(Target t, long period) {
        PaceState st;
        synchronized (TARGET_LOCK) { st = PACE_STATES.get(t.pid); }
        long run = (st != null && st.runNs > 0) ? st.runNs : defaultRunWindowNs(period);
        return clampRunNs(run, period);
    }

    /**
     * 自适应节拍闭环（每秒家政 tick 执行一次，只在 pace 且有已过宽限期的目标时运行）：
     * 用 `dumpsys SurfaceFlinger --latency <layer>` 读目标图层最近 1.5 秒实际呈现帧率（实测一次约 20ms CPU，很轻），
     * 按 目标/实测 比例乘性调整放行窗口。轻负载突发生产快 → 缩小窗口；重负载生产慢 → 放大窗口。
     * 稳定后每 5 秒复核一次；完全测不到图层（如版本格式差异）时退回默认占空比，不影响限帧兜底。
     */
    private static void updatePaceMeasurements() {
        if (!pace) return;
        Target[] snap = targets;
        if (snap.length == 0) return;
        long now = System.nanoTime();
        int target = Math.max(1, fgFps);
        long period = Math.max(1_000_000L, 1_000_000_000L / target);
        for (Target t : snap) {
            if (now < t.graceUntilNs) continue;
            PaceState st;
            synchronized (TARGET_LOCK) { st = PACE_STATES.get(t.pid); }
            if (st == null) continue;
            if (now < st.nextMeasureAtNs) continue;
            if (!pidAlive(t.pid)) continue;
            String layer = st.layer;
            if (layer == null) {
                layer = resolveLayerForPkg(t.pkg);
                if (layer == null) {
                    st.badLayerCount++;
                    if (st.badLayerCount == 1) log("pace nolayer pid=" + t.pid + " pkg=" + t.pkg);
                    st.nextMeasureAtNs = now + (st.badLayerCount >= 3 ? 10_000_000_000L : 2_000_000_000L);
                    continue;
                }
                st.layer = layer;
            }
            float measured = measureLayerFps(layer);
            if (measured == -2f) {
                // 图层还有历史数据但最新一帧已经过期：说明节拍窗口太小把目标饿死了（B 档 --latency 常返回冻结的历史缓冲），
                // 不能把陈旧帧当实测帧率继续压小 duty，应放大放行窗口让目标重新出帧。
                st.badLayerCount = 0;
                double baseDuty = defaultDuty();
                if (st.duty < baseDuty) st.duty = baseDuty;
                else st.duty = Math.min(0.95, st.duty * 1.35);
                st.runNs = clampRunNs(Math.round(st.duty * period), period);
                st.goodStreak = 0;
                st.nextMeasureAtNs = now + 1_200_000_000L;
                if (st.logCount++ < 8) {
                    log("pace stale pid=" + t.pid + " pkg=" + t.pkg
                            + " duty=" + fmt2(st.duty) + " run=" + (st.runNs / 1_000_000L) + "ms");
                }
                continue;
            }
            if (measured <= 0f) {
                st.layer = null;
                st.badLayerCount++;
                if (st.badLayerCount == 1) log("pace measurefail pid=" + t.pid + " layer=" + layer);
                st.nextMeasureAtNs = now + (st.badLayerCount >= 3 ? 10_000_000_000L : 1_500_000_000L);
                continue;
            }
            st.badLayerCount = 0;
            st.lastFps = measured;
            st.lastMeasureNs = System.nanoTime();
            double err = (double) target / (double) measured;
            boolean good = measured >= target * 0.88f && measured <= target * 1.12f;
            if (!good) {
                // 每步限幅，避免低帧率下离散步进来回过冲（实测会出现 40→12→29 的震荡）
                double duty = st.duty * Math.max(0.45, Math.min(1.4, err));
                duty = Math.max(0.0015, Math.min(0.95, duty));
                st.duty = duty;
                st.runNs = clampRunNs(Math.round(duty * period), period);
                st.goodStreak = 0;
                st.nextMeasureAtNs = now + 1_200_000_000L; // 等 SF 延迟窗口里旧帧滚出后再测
                if (st.logCount++ < 8) {
                    log("pace pid=" + t.pid + " pkg=" + t.pkg + " fps=" + fmt1(measured) + "/" + target
                            + " duty=" + fmt2(duty) + " run=" + (st.runNs / 1_000_000L) + "ms");
                }
            } else {
                st.goodStreak++;
                if (st.goodStreak == 1 || st.goodStreak == 3) {
                    log("pace ok pid=" + t.pid + " pkg=" + t.pkg + " fps=" + fmt1(measured) + "/" + target
                            + " duty=" + fmt2(st.duty));
                }
                st.nextMeasureAtNs = now + (st.goodStreak < 2 ? 600_000_000L : 5_000_000_000L);
            }
        }
    }

    private static String fmt1(float v) { return String.valueOf(Math.round(v * 10f) / 10f); }
    private static String fmt2(double v) { return String.valueOf(Math.round(v * 100.0) / 100.0); }

    /**
     * 从 `dumpsys SurfaceFlinger --list` 找目标包名对应的图层名：
     * 优先 SurfaceView 的 (BLAST) 图层（游戏/GL 渲染真正提交帧的 BufferQueue），
     * 其次 SurfaceView 普通层，再退回应用窗口层。兼容 Android 10~15 的两种输出格式。
     */
    private static String resolveLayerForPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        Process p = null;
        BufferedReader r = null;
        String best = null;
        int bestScore = -1;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "SurfaceFlinger", "--list")
                    .redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 256);
            String line;
            int lines = 0;
            while ((line = r.readLine()) != null && lines++ < 4000) {
                if (line.indexOf(pkg) < 0) continue;
                String raw = line.trim();
                if (raw.isEmpty()) continue;
                String name = raw;
                int brace = raw.indexOf("RequestedLayerState{");
                if (brace >= 0) {
                    int start = brace + 20;
                    int end = raw.indexOf('}', start);
                    if (end > start) name = raw.substring(start, end).trim();
                }
                // 去掉尾部属性（parentId=.. relativeParentId=.. z=..）：图层名以 #数字 结尾
                int hash = name.lastIndexOf('#');
                if (hash > 0) {
                    int j = hash + 1;
                    while (j < name.length() && Character.isDigit(name.charAt(j))) j++;
                    if (j > hash + 1) name = name.substring(0, j);
                    else {
                        int sp = name.indexOf(" parentId=");
                        if (sp > 0) name = name.substring(0, sp);
                    }
                } else {
                    int sp = name.indexOf(" parentId=");
                    if (sp > 0) name = name.substring(0, sp);
                }
                if (name.isEmpty()) continue;
                if (name.contains("ActivityRecordInputSink") || name.contains("Bounds for")
                        || name.contains("Background for") || name.contains("InputSink")
                        || name.contains("handleNotAlive")) continue;
                int score;
                boolean sv = name.contains("SurfaceView");
                if (sv && name.contains("(BLAST)")) score = 4;
                else if (sv) score = 3;
                else if (name.contains(pkg + "/")) score = 2;
                else score = 1;
                if (score > bestScore) { bestScore = score; best = name; }
            }
        } catch (Throwable ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { p.waitFor(); } catch (Throwable ignored) {}
            }
        }
        return best;
    }

    /**
     * 用 `dumpsys SurfaceFlinger --latency <layer>` 计算图层最近约 1.5 秒的实际呈现帧率。
     * 输出格式：首行刷新周期(ns)，随后每行 3 个纳秒时间戳（desired / actual / ready），
     * 取 actual（第 2 列，无效时退回第 1 列），用时间跨度换算 fps；无数据/格式不符返回 -1。
     */
    private static float measureLayerFps(String layer) {
        if (layer == null || layer.isEmpty()) return -1f;
        Process p = null;
        BufferedReader r = null;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "SurfaceFlinger", "--latency", layer)
                    .redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 256);
            String first = r.readLine();
            if (first == null) return -1f;
            first = first.trim();
            if (first.isEmpty()) return -1f;
            for (int i = 0; i < first.length(); i++) {
                char c = first.charAt(i);
                if (c < '0' || c > '9') return -1f;
            }
            long[][] cols = new long[3][160];
            int[] counts = new int[3];
            String line;
            while ((line = r.readLine()) != null) {
                if (counts[0] >= 160) break;
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+");
                if (parts.length < 2) continue;
                long c0, c1, c2 = 0;
                try {
                    c0 = Long.parseLong(parts[0]);
                    c1 = Long.parseLong(parts[1]);
                    if (parts.length >= 3) c2 = Long.parseLong(parts[2]);
                } catch (Throwable ignored) { continue; }
                if (c0 > 0 && c0 < 4_000_000_000_000_000_000L) cols[0][counts[0]++] = c0;
                if (c1 > 0 && c1 < 4_000_000_000_000_000_000L) cols[1][counts[1]++] = c1;
                if (c2 > 0 && c2 < 4_000_000_000_000_000_000L) cols[2][counts[2]++] = c2;
            }
            long nowNs = System.nanoTime();
            boolean stale = false;
            for (int ci : new int[]{1, 0, 2}) {
                float fps = fpsFromColumn(cols[ci], counts[ci], nowNs);
                if (fps > 0f) return fps;
                if (fps == -2f) stale = true;
            }
            return stale ? -2f : -1f;
        } catch (Throwable t) {
            return -1f;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { p.waitFor(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 从单列时间戳（纳秒）算最近约 2.5 秒呈现帧率；该列没有有效变化返回 -1，最新帧已过期（目标被饿死/冻结）返回 -2。 */
    private static float fpsFromColumn(long[] vals, int cnt, long nowNs) {
        if (cnt < 3) return -1f;
        long[] ts = Arrays.copyOf(vals, cnt);
        Arrays.sort(ts);
        long last = ts[cnt - 1];
        long age = nowNs - last;
        if (age > 800_000_000L && age < 86_400_000_000_000L) return -2f;
        int idx = cnt - 1;
        long winStart = last - 2_500_000_000L;
        while (idx > 0 && ts[idx - 1] >= winStart) idx--;
        int n = cnt - idx;
        long span;
        if (n >= 4) {
            span = last - ts[idx];
        } else {
            idx = 0;
            n = cnt;
            span = last - ts[0];
        }
        if (span < 150_000_000L) return -1f;
        double fps = (n - 1) * 1_000_000_000.0 / (double) span;
        if (fps <= 0.05 || fps > 300.0) return -1f;
        return (float) fps;
    }

    /** 等到绝对时间：使用 Thread.sleep(ms, ns) 真正阻塞，避免 parkNanos 异常早醒时变成忙等。 */
    private static boolean sleepUntil(long targetNs) {
        while (running && !stopSeen) {
            long rem = targetNs - System.nanoTime();
            if (rem <= 0) return true;
            try {
                if (rem >= 1_000_000L) Thread.sleep(rem / 1_000_000L, (int) (rem % 1_000_000L));
                else LockSupport.parkNanos(rem);
            } catch (InterruptedException ignored) {
            }
        }
        return false;
    }

    private static boolean appAlive() {
        if (appPid <= 1) return true;
        try {
            String cmd = readCmdline(appPid);
            return !cmd.isEmpty() && cmd.contains(ownPkg);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void kill(int pid, int sig) {
        try { Os.kill(pid, sig); } catch (Throwable ignored) {}
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    // ---------- 锁 / 清理 / 文件 ----------

    private static boolean acquireLockRetry(int attempts) {
        for (int i = 0; i < attempts; i++) {
            if (acquireLockOnce()) return true;
            try { Thread.sleep(100L); } catch (InterruptedException ignored) {}
        }
        return false;
    }

    private static boolean acquireLockOnce() {
        try {
            File lf = new File(LOCK_FILE);
            lockChannel = new RandomAccessFile(lf, "rw").getChannel();
            lock = lockChannel.tryLock();
            if (lock == null) {
                try { lockChannel.close(); } catch (Throwable ignored) {}
                lockChannel = null;
                return false;
            }
            return true;
        } catch (Throwable t) {
            if (lockChannel != null) try { lockChannel.close(); } catch (Throwable ignored) {}
            lockChannel = null;
            return false;
        }
    }

    private static void cleanup() {
        synchronized (CLEAN_LOCK) {
            if (cleaned) return;
            cleaned = true;
        }
        running = false;
        stopSeen = true;
        notifySched();
        try {
            synchronized (TARGET_LOCK) {
                for (int pid : lastStopped) kill(pid, 18);
                lastStopped.clear();
                targets = new Target[0];
                PACE_STATES.clear();
            }
        } catch (Throwable ignored) {}
        try {
            synchronized (UID_LOCK) {
                if (modeCode <= 0) modeCode = fallbackCode();
                if (modeCode > 0) {
                    for (Integer uid : new ArrayList<>(APPLIED_FPS.keySet())) setOverride(modeCode, uid, 0f);
                }
                APPLIED_FPS.clear();
            }
        } catch (Throwable ignored) {}
        new File(UIDS_FILE).delete();
        new File(TARGETS_FILE).delete();
        new File(PID_FILE).delete();
        try { if (lock != null) lock.release(); } catch (Throwable ignored) {}
        try { if (lockChannel != null) lockChannel.close(); } catch (Throwable ignored) {}
        writeState("stopped=1");
        log("exit");
    }

    private static void writeText(String path, String text) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(path, false);
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readText(String path) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[1024];
            int n;
            while ((n = in.read(b)) > 0) {
                bo.write(b, 0, n);
                if (bo.size() > 8192) break;
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static void log(String msg) {
        try {
            File f = new File(LOG_FILE);
            if (f.length() > 64 * 1024) f.delete();
            FileOutputStream out = new FileOutputStream(LOG_FILE, true);
            try {
                out.write(("[" + System.currentTimeMillis() + "] " + msg + "\n").getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {}
    }
}