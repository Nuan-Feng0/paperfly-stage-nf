package cn.paperfly.workbench;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.UUID;

/** Loaded from the installed APK by an authorized ADB shell or Root manager. */
@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
public final class StandaloneServer {
    private static final String APP = BuildConfig.APPLICATION_ID;
    private static final String ROOT_TAG = "WorkbenchRoot";
    private static final long ROOT_ATTACH_LIMIT_MS = 35000;
    private static final long HELPER_HEARTBEAT_INTERVAL_MS = 2500L;
    private static final long HELPER_STALE_MS = 12000L;
    private static final long HELPER_METADATA_WAIT_MS = 1600L;
    private static RandomAccessFile helperLockFile;
    private static FileChannel helperLockChannel;
    private static FileLock helperLock;
    public static void main(String[] args) {
        int uid = android.os.Process.myUid();
        boolean root = uid == 0;
        try {
            if (uid != 2000 && !root) throw new SecurityException("Start this helper from an authorized session");
            if (root && (Build.VERSION.SDK_INT < 30 || args.length != 1))
                throw new SecurityException("Root helper requires Android 11+ and an in-app activation request");
            String request = root ? UUID.fromString(args[0]).toString() : null;
            long rootDeadline = SystemClock.elapsedRealtime() + ROOT_ATTACH_LIMIT_MS;
            // Leave the bootstrap shell's session before starting the helper's worker threads.
            try { android.system.Os.setsid(); }
            catch(android.system.ErrnoException alreadyLeader) { System.out.println("Session detach: "+alreadyLeader.errno); }
            android.os.Process.class.getMethod("setArgV0", String.class)
                    .invoke(null, root ? "paperfly_workbench_root" : "paperfly_workbench_server");
            Looper.prepareMainLooper();
            Context context = PrivilegedServiceContext.create(true);
            boolean acquired = acquireSingleInstance(context, root);
            if (!acquired && root && recoverStaleRootHelper(context)) {
                for (int i = 0; i < 12 && !acquired; i++) {
                    try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
                    acquired = acquireSingleInstance(context, true);
                }
            }
            if (!acquired) {
                if (root) Log.i(ROOT_TAG, "Another helper is already running; exiting.");
                else System.out.println("Another workbench helper is already running; exiting.");
                System.exit(0);
                return;
            }
            if (root) startHelperHeartbeat(context);
            killOtherHelpers();
            if (!root) ServerValidation.attach(context);
            PackageInfo initial = context.getPackageManager().getPackageInfo(APP, 0);
            ApplicationInfo info = initial.applicationInfo;
            WorkbenchService service = new WorkbenchService(info.uid, context, !root);
            service.recoverLocal();
            String started = "OpenWorkbench " + BuildConfig.VERSION_NAME + " helper UID=" + uid;
            if (root) Log.i(ROOT_TAG, started); else System.out.println(started);
            Runtime.getRuntime().addShutdownHook(new Thread(service::cleanupLocal));
            new Thread(() -> watch(context, service, info.uid, initial.lastUpdateTime, uid, request, rootDeadline),
                    "workbench-client-watch").start();
            Looper.loop();
        } catch (Throwable error) {
            if (root) Log.e(ROOT_TAG, "Root helper startup failed", error); else error.printStackTrace();
            System.exit(1);
        }
    }

    private static boolean acquireSingleInstance(Context context, boolean root) {
        String path = helperLockPath(context, root);
        try {
            File file = new File(path);
            RandomAccessFile raf = new RandomAccessFile(file, "rw");
            FileChannel channel = raf.getChannel();
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException busy) {
                lock = null;
            }
            if (lock == null) {
                try { channel.close(); } catch (Throwable ignored) {}
                try { raf.close(); } catch (Throwable ignored) {}
                return false;
            }
            helperLockFile = raf;
            helperLockChannel = channel;
            helperLock = lock;
            return true;
        } catch (Throwable error) {
            if (root) Log.w(ROOT_TAG, "Helper lock unavailable", error);
            else System.err.println("Helper lock unavailable: " + error.getMessage());
            return true;
        }
    }

    private static String helperLockPath(Context context, boolean root) {
        if (!root) return "/data/local/tmp/paperfly_workbench_server.lock";
        File dir;
        try {
            ApplicationInfo info = context.getPackageManager().getPackageInfo(APP, 0).applicationInfo;
            dir = info != null && info.dataDir != null
                    ? new File(info.dataDir, "files")
                    : new File("/data/user/0/" + APP + "/files");
        } catch (Throwable ignored) {
            dir = new File("/data/user/0/" + APP + "/files");
        }
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "nf_root_helper.lock").getAbsolutePath();
    }

    private static String currentApkPath(Context context) {
        try {
            ApplicationInfo info = context.getPackageManager().getPackageInfo(APP, 0).applicationInfo;
            if (info != null && info.sourceDir != null) return info.sourceDir;
        } catch (Throwable ignored) {}
        return "";
    }

    /**
     * 仅让新助手在拿不到锁时判断旧助手是否异常并清理；旧助手自身不因系统连接异常退出。
     * 心跳只在能正常访问系统 PackageManager 时刷新，因此卡在 DeadSystemException 的旧助手会自然停跳。
     */
    private static void startHelperHeartbeat(final Context context) {
        final String apk = currentApkPath(context);
        writeHelperMetadata(apk);
        Thread heartbeat = new Thread(() -> {
            while (true) {
                try { Thread.sleep(HELPER_HEARTBEAT_INTERVAL_MS); }
                catch (InterruptedException stopped) { return; }
                boolean healthy;
                try {
                    healthy = context.getPackageManager().getPackageInfo(APP, 0) != null;
                } catch (Throwable error) {
                    healthy = false;
                }
                if (healthy) writeHelperMetadata(apk);
            }
        }, "workbench-helper-heartbeat");
        heartbeat.setDaemon(true);
        heartbeat.start();
    }

    private static synchronized void writeHelperMetadata(String apkPath) {
        if (helperLockFile == null) return;
        String body = "pid=" + android.os.Process.myPid()
                + "\napk=" + (apkPath == null ? "" : apkPath)
                + "\nheartbeat=" + System.currentTimeMillis() + "\n";
        try {
            helperLockFile.seek(0);
            helperLockFile.setLength(0);
            helperLockFile.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static final int APK_UNKNOWN = 0;
    private static final int APK_MATCH = 1;
    private static final int APK_MISMATCH = 2;

    private static boolean recoverStaleRootHelper(Context context) {
        int self = android.os.Process.myPid();
        java.util.List<Integer> helpers = findRootHelperPids(self);
        if (helpers.isEmpty()) {
            // 旧助手可能刚退出，等内核释放文件锁后让 main 重试
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            return true;
        }
        String apk = currentApkPath(context);
        String lockPath = helperLockPath(context, true);
        String lockText = readTextFile(lockPath);
        long metaPid = parseLongField(lockText, "pid");
        long heartbeat = parseLongField(lockText, "heartbeat");
        int target = -1;
        for (int pid : helpers) {
            if (pid == metaPid) { target = pid; break; }
        }
        if (target < 0) target = helpers.get(0);
        String reason = null;
        int apkState = compareHelperApk(target, apk);
        if (apkState == APK_MISMATCH) {
            reason = "running old APK";
        } else {
            long now = System.currentTimeMillis();
            if (metaPid == target && heartbeat > 0 && now - heartbeat <= HELPER_STALE_MS) {
                Log.i(ROOT_TAG, "Existing root helper " + target + " is healthy; leaving it in place.");
                return false;
            }
            if (metaPid == target && heartbeat > 0) {
                reason = "heartbeat stale " + Math.max(0, now - heartbeat) + "ms";
            } else {
                long deadline = System.currentTimeMillis() + HELPER_METADATA_WAIT_MS;
                while (System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
                    lockText = readTextFile(lockPath);
                    metaPid = parseLongField(lockText, "pid");
                    heartbeat = parseLongField(lockText, "heartbeat");
                    now = System.currentTimeMillis();
                    if (metaPid == target && heartbeat > 0) {
                        if (now - heartbeat <= HELPER_STALE_MS) {
                            Log.i(ROOT_TAG, "Existing root helper " + target + " reported a fresh heartbeat; leaving it in place.");
                            return false;
                        }
                        reason = "heartbeat stale " + Math.max(0, now - heartbeat) + "ms";
                        break;
                    }
                }
                if (reason == null) reason = "missing heartbeat metadata";
            }
        }
        Log.w(ROOT_TAG, "Stale root helper " + target + " detected (" + reason + "); cleaning up.");
        try {
            android.system.Os.kill(target, 9);
        } catch (Throwable error) {
            Log.w(ROOT_TAG, "Unable to clean stale root helper " + target, error);
            return false;
        }
        long deadline = System.currentTimeMillis() + 1500L;
        while (System.currentTimeMillis() < deadline) {
            if (!new File("/proc/" + target).exists()) return true;
            try { Thread.sleep(80); } catch (InterruptedException ignored) { break; }
        }
        return !new File("/proc/" + target).exists();
    }

    private static java.util.List<Integer> findRootHelperPids(int self) {
        java.util.List<Integer> result = new java.util.ArrayList<>();
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return result;
        for (File dir : procs) {
            String name = dir.getName();
            if (name.isEmpty()) continue;
            boolean digits = true;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c < '0' || c > '9') { digits = false; break; }
            }
            if (!digits) continue;
            int pid;
            try { pid = Integer.parseInt(name); } catch (NumberFormatException ignored) { continue; }
            if (pid == self || pid <= 1) continue;
            String cmd = readCmdline(pid);
            if (cmd == null || !cmd.startsWith("paperfly_workbench_root")) continue;
            try {
                if (android.system.Os.stat("/proc/" + pid).st_uid != 0) continue;
            } catch (Throwable ignored) { continue; }
            result.add(pid);
        }
        return result;
    }

    /** 比较旧助手进程映射的 APK 与当前版本是否同一安装目录。 */
    private static int compareHelperApk(int pid, String apkPath) {
        if (apkPath == null || apkPath.isEmpty()) return APK_UNKNOWN;
        File parent = new File(apkPath).getParentFile();
        String parentPath = parent == null ? "" : parent.getAbsolutePath();
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/" + pid + "/maps")) {
            byte[] buf = new byte[65536];
            StringBuilder pending = new StringBuilder();
            boolean sawDataApp = false;
            int n;
            while ((n = in.read(buf)) >= 0) {
                pending.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1));
                int start = 0;
                int nl;
                while ((nl = pending.indexOf("\n", start)) >= 0) {
                    String line = pending.substring(start, nl);
                    if (line.contains(apkPath) || (!parentPath.isEmpty() && line.contains(parentPath))) {
                        return APK_MATCH;
                    }
                    if (line.contains("/data/app/")) sawDataApp = true;
                    start = nl + 1;
                }
                pending.delete(0, start);
            }
            String rest = pending.toString();
            if (rest.contains(apkPath) || (!parentPath.isEmpty() && rest.contains(parentPath))) return APK_MATCH;
            if (rest.contains("/data/app/")) sawDataApp = true;
            return sawDataApp ? APK_MISMATCH : APK_UNKNOWN;
        } catch (Throwable ignored) {
            return APK_UNKNOWN;
        }
    }

    private static String readTextFile(String path) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            byte[] data = new byte[1024];
            int n = in.read(data);
            if (n <= 0) return "";
            return new String(data, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long parseLongField(String text, String key) {
        if (text == null || text.isEmpty()) return -1L;
        for (String line : text.split("\\n")) {
            if (!line.startsWith(key + "=")) continue;
            try { return Long.parseLong(line.substring(key.length() + 1).trim()); }
            catch (NumberFormatException ignored) { return -1L; }
        }
        return -1L;
    }

    /** 清理旧版本或异常残留的同包 helper，避免多个 root 助手同时常驻。 */
    private static void killOtherHelpers() {
        int self = android.os.Process.myPid();
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return;
        for (File dir : procs) {
            String name = dir.getName();
            if (name.isEmpty()) continue;
            boolean digits = true;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c < '0' || c > '9') { digits = false; break; }
            }
            if (!digits) continue;
            int pid;
            try { pid = Integer.parseInt(name); } catch (NumberFormatException ignored) { continue; }
            if (pid == self || pid <= 1) continue;
            String cmd = readCmdline(pid);
            if (cmd == null) continue;
            boolean ours = cmd.contains("cn.paperfly.workbench.StandaloneServer")
                    || cmd.startsWith("paperfly_workbench_root")
                    || cmd.startsWith("paperfly_workbench_server");
            if (!ours) continue;
            try { android.system.Os.kill(pid, 9); } catch (Throwable ignored) {}
        }
    }

    private static String readCmdline(int pid) {
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) return null;
            int len = 0;
            while (len < n && buf[len] != 0) len++;
            return new String(buf, 0, len, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void watch(Context context, WorkbenchService service, int ownerUid, long installedAt,
                              int uid, String request, long rootDeadline) {
        int deliveredPid = -1;
        long detachedSince = 0;
        StandaloneWatchPolicy policy = new StandaloneWatchPolicy();
        java.lang.reflect.Method getPidsMethod = null;
        android.os.PowerManager powerManager = context.getSystemService(android.os.PowerManager.class);
        while (true) {
            if (request != null && SystemClock.elapsedRealtime() >= rootDeadline) System.exit(0);
            long delayMs;
            try {
                PackageInfo pkg = context.getPackageManager().getPackageInfo(APP, 0);
                if (pkg.getLongVersionCode() != BuildConfig.VERSION_CODE || pkg.applicationInfo.uid != ownerUid
                        || pkg.lastUpdateTime != installedAt) {
                    service.cleanupLocal();
                    System.out.println("APK updated; activation is required for the new version.");
                    System.exit(0);
                }
                int pid;
                if (deliveredPid >= 0 && isOwnerProcessAlive(deliveredPid, ownerUid)) {
                    pid = deliveredPid;
                } else {
                    if (getPidsMethod == null) {
                        getPidsMethod = android.os.Process.class.getMethod("getPidsForCommands", String[].class);
                    }
                    int[] pids = (int[]) getPidsMethod.invoke(null, (Object) new String[]{APP});
                    pid = resolveOwnerPid(pids, ownerUid);
                }
                if (pid < 0) {
                    if (deliveredPid >= 0) service.cleanupLocal();
                    deliveredPid = -1;
                } else if (pid != deliveredPid && (pkg.applicationInfo.flags & ApplicationInfo.FLAG_STOPPED) == 0) {
                    Bundle extras = new Bundle();
                    extras.putInt("version", BuildConfig.VERSION_CODE);
                    extras.putBinder("service", service.asBinder());
                    if (uid == 2000) extras.putBinder("canvas", new ExternalCanvasCalibration(context, service));
                    if (request != null) extras.putString("root_request", request);
                    Bundle response = deliver(extras, uid, ownerUid / 100000);
                    if (response != null && response.getBoolean("attached")) {
                        deliveredPid = pid;
                        request = null;
                        if (uid == 0) Log.i(ROOT_TAG, "Attached to app process " + pid);
                        else System.out.println("Attached to app process " + pid);
                    } else if (response != null && response.getBoolean("in_use")) {
                        System.out.println("Another workbench helper is already attached.");
                        System.exit(0);
                    } else if (request != null && response != null && !response.getBoolean("pending")) {
                        System.exit(0);
                    }
                }
                boolean attached = pid >= 0 && pid == deliveredPid;
                long now = SystemClock.elapsedRealtime();
                if (attached) {
                    detachedSince = 0;
                } else if (deliveredPid < 0) {
                    if (detachedSince == 0) detachedSince = now;
                    if (request == null && now - detachedSince >= StandaloneWatchPolicy.DETACHED_IDLE_EXIT_MS) {
                        service.cleanupLocal();
                        if (uid == 0) Log.i(ROOT_TAG, "Idle helper exit.");
                        else System.out.println("Idle helper exit.");
                        System.exit(0);
                        return;
                    }
                }
                boolean interactive = true;
                if (powerManager != null) {
                    try { interactive = powerManager.isInteractive(); } catch (RuntimeException ignored) {}
                }
                delayMs = policy.onSuccess(attached, interactive);
            } catch (PackageManager.NameNotFoundException removed) {
                System.exit(0);
                return;
            } catch (Throwable error) {
                delayMs = policy.onFailure();
                if (policy.shouldLogFailure(android.os.SystemClock.elapsedRealtime())) {
                    if (uid == 0) Log.w(ROOT_TAG, "Waiting for app", error);
                    else System.err.println("Waiting for app: " + error.getClass().getSimpleName() + ": " + error.getMessage());
                }
            }
            if (request != null) delayMs = Math.min(delayMs, Math.max(1, rootDeadline - SystemClock.elapsedRealtime()));
            try { Thread.sleep(delayMs); }
            catch (InterruptedException stopped) { return; }
        }
    }

    private static boolean isOwnerProcessAlive(int pid, int ownerUid) {
        try {
            if (android.system.Os.stat("/proc/" + pid).st_uid != ownerUid) return false;
            try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/" + pid + "/cmdline")) {
                byte[] buf = new byte[APP.length() + 1];
                int read = in.read(buf);
                if (read < APP.length()) return false;
                for (int i = 0; i < APP.length(); i++) {
                    if (buf[i] != APP.charAt(i)) return false;
                }
                return read == APP.length() || buf[APP.length()] == 0;
            }
        } catch (android.system.ErrnoException | java.io.IOException ignored) {
            return false;
        }
    }

    private static int resolveOwnerPid(int[] pids, int ownerUid) {
        if (pids == null || pids.length == 0) return -1;
        if (pids.length == 1) return pids[0];
        int match = -1;
        for (int candidate : pids) {
            try {
                if (android.system.Os.stat("/proc/" + candidate).st_uid == ownerUid) {
                    if (match >= 0) return -1;
                    match = candidate;
                }
            } catch (android.system.ErrnoException ignored) { }
        }
        return match;
    }

    private static Bundle deliver(Bundle extras, int uid, int user) throws Exception {
        return callProvider(APP + ".bridge", "attach", null, extras, uid, user);
    }

    // The system context's ContentResolver attributes a standalone process to "android".
    // Use the same explicit shell attribution as activation. No setting parameters cross Binder.
    static final class GestureSettings implements ThreeFingerLease.Switch {
        @Override public String read(String key) {
            try {
                Bundle result = callProvider("settings", "GET_system", key, new Bundle(), 2000, 0);
                if (result != null) return result.getString("value");
            } catch (Exception | LinkageError unavailable) {
                throw new IllegalStateException(unavailable);
            }
            throw new IllegalStateException("Settings provider unavailable");
        }

        @Override public void writeMaster(String value) {
            Bundle data = new Bundle();
            data.putString("value", value);
            try {
                callProvider("settings", "PUT_system", ThreeFingerLease.MASTER, data, 2000, 0);
            } catch (Exception | LinkageError unavailable) {
                throw new IllegalStateException(unavailable);
            }
        }
    }

    /** Same external-provider acquisition as Android's shell `content` command. */
    private static Bundle callProvider(String authority, String method, String argument,
                                       Bundle extras, int uid, int user) throws Exception {
        Object manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        android.os.IBinder token = new android.os.Binder();
        Object holder;
        try {
            holder = manager.getClass().getMethod("getContentProviderExternal", String.class,
                    int.class, android.os.IBinder.class, String.class)
                    .invoke(manager, authority, user, token, "workbench-activation");
        } catch (NoSuchMethodException legacySignature) {
            holder = manager.getClass().getMethod("getContentProviderExternal", String.class,
                    int.class, android.os.IBinder.class)
                    .invoke(manager, authority, user, token);
        }
        if (holder == null) return null;
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                // Match the system content command's attribution for privileged callers.
                android.content.AttributionSource source = new android.content.AttributionSource.Builder(uid)
                        .setPackageName(uid == 0 ? "root" : "com.android.shell").build();
                return (Bundle) provider.getClass().getMethod("call", android.content.AttributionSource.class,
                        String.class, String.class, String.class, Bundle.class)
                        .invoke(provider, source, authority, method, argument, extras);
            }
            if (PlatformCapabilities.supportsProviderAttributionTag(android.os.Build.VERSION.SDK_INT)) {
                return (Bundle) provider.getClass().getMethod("call", String.class, String.class,
                        String.class, String.class, String.class, Bundle.class)
                        .invoke(provider, "com.android.shell", null, authority, method, argument, extras);
            }
            return (Bundle) provider.getClass().getMethod("call", String.class,
                    String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, "com.android.shell", authority, method, argument, extras);
        } finally {
            try {
                manager.getClass().getMethod("removeContentProviderExternalAsUser", String.class,
                        android.os.IBinder.class, int.class).invoke(manager, authority, token, user);
            } catch (NoSuchMethodException legacyRemove) {
                manager.getClass().getMethod("removeContentProviderExternal", String.class,
                        android.os.IBinder.class).invoke(manager, authority, token);
            }
        }
    }
}
