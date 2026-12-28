package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NF 衍生版的 root 能力层：统一走 su -c，不依赖工作台是否已激活。
 * 只做三件事：执行命令、管理分身用户、系统级显示/息屏设置。
 */
final class NfRoot {
    static final String PREFS = "nf_tools";
    private static final Pattern USER_LINE = Pattern.compile("UserInfo\\{(\\d+):([^:]*):([^}]*)\\}");
    private static Process rootProc;
    private static DataOutputStream rootIn;
    private static volatile BufferedReader rootOut;
    private static Thread rootReaderThread;
    private static volatile String rootMarker;
    private static final Object ROOT_READER_LOCK = new Object();
    private static final StringBuilder rootBuf = new StringBuilder();
    private static volatile boolean rootDone;
    private static volatile boolean rootEof;
    private static long rootSeq;

    private NfRoot() {}

    static final class User {
        final int id;
        final String name;
        User(int id, String name) {
            this.id = id;
            this.name = name;
        }
        @Override public String toString() {
            return id == 0 ? name + "（主空间）" : name + "（分身 " + id + "）";
        }
    }

    /** 执行一条 root 命令，返回合并后的输出；失败返回 ERR 开头。复用同一个 root shell，避免每条命令都新建 su 反复触发 Magisk/KernelSU 授权提示。 */
    static synchronized String exec(final String cmd) {
        try {
            ensureRootLocked();
            final String marker = "__NF_DONE_" + (++rootSeq) + "__";
            synchronized (ROOT_READER_LOCK) {
                rootMarker = marker;
                rootBuf.setLength(0);
                rootDone = false;
                rootEof = false;
            }
            String script = "{\n" + cmd + "\n}\n__nf_rc=$?\n"
                    + "printf '\\n" + marker + "%s\\n' \"$__nf_rc\"\n";
            rootIn.write(script.getBytes(StandardCharsets.UTF_8));
            rootIn.flush();
            long deadlineNs = System.nanoTime() + 20_000_000_000L;
            String out = "";
            boolean done = false;
            boolean timedOut = false;
            boolean interrupted = false;
            synchronized (ROOT_READER_LOCK) {
                while (!rootDone && !rootEof) {
                    long remainNs = deadlineNs - System.nanoTime();
                    if (remainNs <= 0) {
                        timedOut = true;
                        break;
                    }
                    long waitMs = Math.max(1L, remainNs / 1_000_000L);
                    try {
                        ROOT_READER_LOCK.wait(waitMs);
                    } catch (InterruptedException ie) {
                        interrupted = true;
                        break;
                    }
                }
                if (!timedOut && !interrupted) {
                    done = rootDone;
                    out = rootBuf.toString().trim();
                }
                rootMarker = null;
            }
            if (timedOut) {
                closeRootLocked();
                return "ERR timeout";
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
                closeRootLocked();
                return "ERR interrupted";
            }
            if (!done) {
                closeRootLocked();
                return out.isEmpty() ? "ERR Root shell 已退出" : "ERR Root shell 已退出：" + out;
            }
            return out;
        } catch (Throwable e) {
            rootMarker = null;
            closeRootLocked();
            return "ERR " + e.getMessage();
        }
    }

    private static void ensureRootLocked() throws Exception {
        if (rootProc != null && rootProc.isAlive() && rootIn != null && rootOut != null
                && rootReaderThread != null && rootReaderThread.isAlive()) return;
        closeRootLocked();
        ProcessBuilder pb = new ProcessBuilder("su");
        pb.redirectErrorStream(true);
        rootProc = pb.start();
        rootIn = new DataOutputStream(rootProc.getOutputStream());
        rootOut = new BufferedReader(new InputStreamReader(rootProc.getInputStream(), StandardCharsets.UTF_8));
        synchronized (ROOT_READER_LOCK) {
            rootMarker = null;
            rootBuf.setLength(0);
            rootDone = false;
            rootEof = false;
        }
        final BufferedReader reader = rootOut;
        Thread readerThread = new Thread(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (ROOT_READER_LOCK) {
                        if (reader != rootOut) return;
                        String marker = rootMarker;
                        if (marker != null && !rootDone) {
                            if (line.startsWith(marker)) {
                                rootDone = true;
                                ROOT_READER_LOCK.notifyAll();
                            } else {
                                rootBuf.append(line).append('\n');
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            synchronized (ROOT_READER_LOCK) {
                if (reader == rootOut) {
                    rootEof = true;
                    ROOT_READER_LOCK.notifyAll();
                }
            }
        }, "nf-su-reader");
        readerThread.setDaemon(true);
        rootReaderThread = readerThread;
        readerThread.start();
    }

    private static void closeRootLocked() {
        synchronized (ROOT_READER_LOCK) {
            rootMarker = null;
            rootDone = false;
            rootEof = true;
            rootBuf.setLength(0);
            ROOT_READER_LOCK.notifyAll();
        }
        DataOutputStream oldIn = rootIn;
        BufferedReader oldOut = rootOut;
        Process oldProc = rootProc;
        rootIn = null;
        rootOut = null;
        rootProc = null;
        rootReaderThread = null;
        if (oldIn != null) try { oldIn.close(); } catch (Throwable ignored) {}
        if (oldOut != null) try { oldOut.close(); } catch (Throwable ignored) {}
        if (oldProc != null) {
            try { oldProc.destroy(); } catch (Throwable ignored) {}
            try { oldProc.destroyForcibly(); } catch (Throwable ignored) {}
        }
    }

    static boolean available() {
        return "0".equals(exec("id -u").trim());
    }

    /** 进程启动后提前拉起并复用常驻 root shell，避免用户长按清理时才首次触发 su 授权提示。 */
    static void prewarm() {
        Thread t = new Thread(() -> {
            try { available(); } catch (Throwable ignored) {}
        }, "nf-root-warm");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 分身用户 ----------

    static List<User> users() {
        List<User> list = new ArrayList<>();
        String out = exec("pm list users");
        Matcher m = USER_LINE.matcher(out);
        while (m.find()) {
            try {
                int id = Integer.parseInt(m.group(1));
                String name = m.group(2) == null ? "" : m.group(2).trim();
                list.add(new User(id, name.isEmpty() ? ("用户 " + id) : name));
            } catch (NumberFormatException ignored) {
            }
        }
        return list;
    }

    static List<User> clones() {
        List<User> list = new ArrayList<>();
        for (User u : users()) if (u.id != 0) list.add(u);
        return list;
    }

    static String createClone(String name) {
        ensureUserCapacity();
        String safe = name == null ? "" : name.replace("\"", "").trim();
        if (safe.isEmpty()) safe = "user";
        String out = exec("pm create-user --profileOf 0 --user-type "
                + CloneUserPolicy.USER_TYPE_PROFILE_CLONE + " \"" + safe + "\"");
        if (outputFailed(out)) {
            String fallback = exec("pm create-user --profileOf 0 \"" + safe + "\"");
            if (!outputFailed(fallback)) return fallback;
        }
        return out;
    }

    /** 只在当前用户数已达系统上限时提高 fw.max_users，还有空位时不动。 */
    private static void ensureUserCapacity() {
        int max = maxSupportedUsers();
        int count = users().size();
        if (max > 0 && count < max) return;
        int target = Math.max(16, count + 1);
        exec("setprop fw.max_users " + target);
    }

    private static int maxSupportedUsers() {
        String out = exec("pm get-max-users");
        Matcher m = Pattern.compile("(\\d+)").matcher(out == null ? "" : out);
        int value = -1;
        while (m.find()) {
            try {
                value = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return value;
    }

    private static final String PREF_PRIMARY_CLONE = "primary_clone_user_id";
    private static final int OEM_XSPACE_USER_ID = 999;

    static final class SpaceResult {
        final int userId;
        final boolean created;
        final String error;

        SpaceResult(int userId, boolean created, String error) {
            this.userId = userId;
            this.created = created;
            this.error = error;
        }
    }

    static final class ClearResult {
        final int removed;
        final List<String> failed;

        ClearResult(int removed, List<String> failed) {
            this.removed = removed;
            this.failed = failed == null ? new ArrayList<>() : failed;
        }

        boolean ok() { return failed.isEmpty(); }
    }

    static final class DeleteUserResult {
        final boolean ok;
        final String error;

        DeleteUserResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error;
        }
    }

    private static int storedPrimaryUserId(Context context) {
        if (context == null) return -1;
        return context.getApplicationContext().getSharedPreferences(PREFS, 0)
                .getInt(PREF_PRIMARY_CLONE, -1);
    }

    private static void storePrimaryUserId(Context context, int userId) {
        if (context == null || userId <= 0) return;
        context.getApplicationContext().getSharedPreferences(PREFS, 0)
                .edit().putInt(PREF_PRIMARY_CLONE, userId).apply();
    }

    private static boolean isUsableCloneUser(List<User> users, int userId) {
        if (userId <= 0) return false;
        for (User user : users) {
            if (user.id == userId) return true;
        }
        return false;
    }

    /** 旧版本 NF 会把自建空间改名为 user<编号>；只认这种明确标记，不碰 XSpace 等系统空间。 */
    private static int findLegacyPrimaryCloneUser(List<User> users) {
        int best = -1;
        for (User user : users) {
            if (user.id <= 0 || user.id == OEM_XSPACE_USER_ID) continue;
            String name = user.name == null ? "" : user.name.trim();
            if (!name.equalsIgnoreCase("user" + user.id)) continue;
            if (best < 0 || user.id < best) best = user.id;
        }
        return best;
    }

    private static final class UserDetail {
        final int id;
        final String name, userType;
        final int flags;

        UserDetail(int id, String name, int flags, String userType) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.flags = flags;
            this.userType = userType == null ? "" : userType;
        }
    }

    /** 从 dumpsys user 读取系统分身用户；用于“系统自带双开先建好唯一 user”的识别。 */
    private static List<UserDetail> userDetails() {
        List<UserDetail> details = new ArrayList<>();
        String out = exec("dumpsys user");
        int id = -1;
        String name = "";
        int flags = 0;
        String type = "";
        for (String raw : out.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("UserInfo{")) {
                if (id > 0) details.add(new UserDetail(id, name, flags, type));
                Matcher m = USER_LINE.matcher(line);
                if (m.find()) {
                    try {
                        id = Integer.parseInt(m.group(1));
                        name = m.group(2) == null ? "" : m.group(2).trim();
                        flags = Integer.parseInt(m.group(3).trim(), 16);
                        type = "";
                    } catch (NumberFormatException bad) {
                        id = -1;
                    }
                } else {
                    id = -1;
                }
            } else if (id > 0 && line.startsWith("Type:")) {
                type = line.substring(5).trim();
            }
        }
        if (id > 0) details.add(new UserDetail(id, name, flags, type));
        return details;
    }

    private static int findSystemCloneUser() {
        int best = -1;
        for (UserDetail detail : userDetails()) {
            if (!CloneUserPolicy.isSystemCloneUser(0, detail.id, detail.flags, detail.userType, detail.name)) {
                continue;
            }
            if (best < 0 || detail.id < best) best = detail.id;
        }
        return best;
    }

    private static boolean startUser(int userId) {
        String out = exec("am start-user -w " + userId);
        String s = out == null ? "" : out.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return true;
        return !(s.contains("error") || s.contains("does not exist") || s.contains("not found")
                || s.contains("failure") || s.contains("not allowed") || s.contains("unknown user"));
    }

    private static int knownPrimaryUserId(Context context, List<User> all) {
        int stored = storedPrimaryUserId(context);
        if (isUsableCloneUser(all, stored)) return stored;
        if (stored > 0) {
            context.getApplicationContext().getSharedPreferences(PREFS, 0)
                    .edit().remove(PREF_PRIMARY_CLONE).apply();
        }
        int legacy = findLegacyPrimaryCloneUser(all);
        if (legacy > 0) {
            storePrimaryUserId(context, legacy);
            return legacy;
        }
        int system = findSystemCloneUser();
        if (system > 0) {
            storePrimaryUserId(context, system);
            return system;
        }
        return -1;
    }

    /**
     * 只解析已有的主分身空间，不创建新用户。顺序：已记录 ID → 旧版本 user<编号> →
     * 已由系统自带双开/分身创建好的系统分身 user。找不到返回 -1，由调用方先确认是否忽略风险。
     */
    static synchronized int resolvePrimaryCloneUserId(Context context) {
        return knownPrimaryUserId(context, users());
    }

    /** 保证只存在一个主分身空间：有就复用，没有才优先原生 CLONE、失败再建普通完整用户并记录 ID。 */
    static synchronized SpaceResult ensurePrimaryCloneSpace(Context context) {
        List<User> all = users();
        int existing = knownPrimaryUserId(context, all);
        if (existing > 0) {
            if (startUser(existing)) return new SpaceResult(existing, false, null);
            return new SpaceResult(existing, false, "无法启动主分身空间 user" + existing);
        }

        ensureUserCapacity();
        Set<Integer> before = new HashSet<>();
        for (User user : all) before.add(user.id);

        String out = exec("pm create-user --profileOf 0 --user-type "
                + CloneUserPolicy.USER_TYPE_PROFILE_CLONE + " \"主分身空间\"");
        int id = parseCreatedUserId(out);
        if (id <= 0) id = newUserId(before);

        if (id <= 0) {
            String fallback = exec("pm create-user --profileOf 0 \"主分身空间\"");
            int fallbackId = parseCreatedUserId(fallback);
            if (fallbackId <= 0) fallbackId = newUserId(before);
            if (fallbackId <= 0) {
                return new SpaceResult(-1, false, outputFailed(fallback)
                        ? firstLine(fallback) : "无法解析新建用户编号");
            }
            id = fallbackId;
        }
        if (id <= 0) return new SpaceResult(-1, false, "无法解析新建用户编号");

        exec("pm rename-user " + id + " \"主分身空间\"");
        exec("am start-user -w " + id);
        storePrimaryUserId(context, id);
        return new SpaceResult(id, true, null);
    }

    /** 分身空间摘要：编号、显示名（主分身空间 / 系统分身名）与是否主分身。 */
    static final class SpaceInfo {
        final int userId;
        final String name;
        final boolean primary;

        SpaceInfo(int userId, String name, boolean primary) {
            this.userId = userId;
            this.name = name;
            this.primary = primary;
        }
    }

    /** 读取所有分身空间（跳过 999 多开占位），主分身空间固定排最前。 */
    static List<SpaceInfo> cloneSpaces(Context context) {
        List<User> all = users();
        int primary = knownPrimaryUserId(context, all);
        if (primary <= 0) {
            for (User user : all) {
                if (user.id > 0 && user.id != OEM_XSPACE_USER_ID && (primary <= 0 || user.id < primary)) {
                    primary = user.id;
                }
            }
        }
        List<SpaceInfo> out = new ArrayList<>();
        for (User user : all) {
            if (user.id <= 0 || user.id == OEM_XSPACE_USER_ID) continue;
            String name = NfOverrides.spaceLabel(context, user.id, user.name);
            out.add(new SpaceInfo(user.id, name, user.id == primary));
        }
        out.sort((a, b) -> a.primary == b.primary
                ? Integer.compare(a.userId, b.userId)
                : (a.primary ? -1 : 1));
        return out;
    }

    static int spaceAppCount(int userId) {
        if (userId <= 0) return 0;
        return thirdParty(userId).size();
    }

    /**
     * 新建分身空间：还没有主分身空间时创建「主分身空间」；
     * 已有主分身空间时必须已连接 LSPosed/Xposed 与「NF分身多开补丁」Hook，才允许继续新建。
     */
    static SpaceResult createCloneSpace(Context context, String requestedName) {
        List<User> all = users();
        int primary = knownPrimaryUserId(context, all);
        if (primary > 0) {
            NfModuleStatus.Status module = NfModuleStatus.detect();
            if (!module.ready()) {
                return new SpaceResult(-1, false, "必须连接模块");
            }
        }
        ensureUserCapacity();
        String wanted = requestedName == null ? "" : requestedName.replace("\"", "").trim();
        if (wanted.isEmpty()) wanted = primary <= 0 ? "主分身空间" : "分身空间";
        Set<Integer> before = new HashSet<>();
        for (User user : users()) before.add(user.id);

        String out = exec("pm create-user --profileOf 0 --user-type "
                + CloneUserPolicy.USER_TYPE_PROFILE_CLONE + " \"" + wanted + "\"");
        int id = parseCreatedUserId(out);
        if (id <= 0) id = newUserId(before);
        if (id <= 0) {
            String fallback = exec("pm create-user --profileOf 0 \"" + wanted + "\"");
            int fallbackId = parseCreatedUserId(fallback);
            if (fallbackId <= 0) fallbackId = newUserId(before);
            if (fallbackId <= 0) {
                return new SpaceResult(-1, false, outputFailed(fallback)
                        ? firstLine(fallback) : "无法解析新建用户编号");
            }
            id = fallbackId;
        }
        if (id <= 0) return new SpaceResult(-1, false, "无法解析新建用户编号");

        if (primary <= 0) {
            exec("pm rename-user " + id + " \"主分身空间\"");
            storePrimaryUserId(context, id);
        } else if (requestedName == null || requestedName.trim().isEmpty()) {
            exec("pm rename-user " + id + " \"分身空间" + id + "\"");
        } else {
            exec("pm rename-user " + id + " \"" + wanted + "\"");
        }
        NfOverrides.rememberSpaceName(id, primary <= 0 ? "主分身空间"
                : ((requestedName == null || requestedName.trim().isEmpty()) ? ("分身空间" + id) : wanted));
        if (!startUser(id)) {
            // 用户已经创建成功，启动失败时仍返回编号，让 UI 能展示并由系统后续拉起。
            return new SpaceResult(id, true, null);
        }
        return new SpaceResult(id, true, null);
    }

    /** 把主空间已有应用挂载到指定分身空间（install-existing，不重复下载 APK）。 */
    static String addAppToSpace(Context context, int userId, String pkg) {
        if (userId <= 0 || pkg == null || pkg.isEmpty()) return "空间或应用无效";
        if (installed(userId, pkg)) return "已在「" + NfOverrides.spaceLabel(context, userId, null) + "」中";
        String out = installTo(userId, pkg);
        if (outputFailed(out)) return "添加失败：" + firstLine(out);
        return "已添加到「" + NfOverrides.spaceLabel(context, userId, null) + "」";
    }

    private static int newUserId(Set<Integer> before) {
        for (User user : users()) {
            if (user.id > 0 && !before.contains(user.id)) return user.id;
        }
        return -1;
    }

    /** 给主空间里的应用挂一份分身；永远只装到同一个主分身空间，不再每加一个应用建一个用户。 */
    static String addCloneWithApp(Context context, String pkg) {
        SpaceResult space = ensurePrimaryCloneSpace(context);
        if (space.error != null || space.userId <= 0) {
            return "添加分身失败：" + (space.error == null ? "未知错误" : space.error);
        }
        if (installed(space.userId, pkg)) {
            return "已在主分身空间 user" + space.userId + " 中";
        }
        String installed = installTo(space.userId, pkg);
        if (outputFailed(installed)) {
            return "安装到主分身空间 user" + space.userId + " 失败：" + firstLine(installed);
        }
        return "已添加到主分身空间 user" + space.userId;
    }

    /** 删除整个分身用户及其所有应用数据；成功后清掉主分身 user 记录。 */
    static synchronized DeleteUserResult deleteCloneUser(Context context, int userId) {
        if (userId <= 0) return new DeleteUserResult(false, "不能删除主空间");
        String out = exec("pm remove-user " + userId);
        if (!waitUserGone(userId, 1500)) {
            exec("am stop-user -w " + userId);
            out = exec("pm remove-user " + userId);
        }
        if (!waitUserGone(userId, 1500)) {
            String error = firstLine(out);
            if (error.isEmpty() || error.equalsIgnoreCase("Success")) error = "系统拒绝删除该用户";
            return new DeleteUserResult(false, error);
        }
        if (context != null) {
            SharedPreferences p = context.getApplicationContext().getSharedPreferences(PREFS, 0);
            if (p.getInt(PREF_PRIMARY_CLONE, -1) == userId) {
                p.edit().remove(PREF_PRIMARY_CLONE).apply();
            }
        }
        return new DeleteUserResult(true, null);
    }

    private static boolean waitUserGone(int userId, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (true) {
            if (!userExists(userId)) return true;
            if (System.nanoTime() >= deadline) return false;
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !userExists(userId);
            }
        }
    }

    private static boolean userExists(int userId) {
        for (User user : users()) {
            if (user.id == userId) return true;
        }
        return false;
    }

    /** 清空主分身空间里的所有第三方应用与数据，但保留这个空用户本身。 */
    static ClearResult clearCloneApps(int userId) {
        List<String> failed = new ArrayList<>();
        if (userId <= 0) {
            failed.add("无效用户");
            return new ClearResult(0, failed);
        }
        List<String> pkgs = thirdParty(userId);
        int removed = 0;
        for (String pkg : pkgs) {
            String out = exec("pm uninstall --user " + userId + " " + pkg);
            String s = out == null ? "" : out.trim().toLowerCase(Locale.ROOT);
            boolean ok = s.contains("success") || s.contains("deleted") || s.contains("removed");
            if (!ok) ok = !installed(userId, pkg);
            if (ok) removed++;
            else failed.add(pkg);
        }
        return new ClearResult(removed, failed);
    }

    private static int parseCreatedUserId(String out) {
        if (out == null) return -1;
        try {
            Matcher m = Pattern.compile("(?i)created\\s+user\\s+id\\s*[:=]?\\s*(\\d+)").matcher(out);
            if (m.find()) return Integer.parseInt(m.group(1));
            m = Pattern.compile("(?i)user\\s+(\\d+)\\s+created").matcher(out);
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
        }
        return -1;
    }

    private static boolean outputFailed(String out) {
        String s = out == null ? "" : out.trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() || s.startsWith("err ") || s.contains("error") || s.contains("exception")
                || s.contains("unknown") || s.contains("failure") || s.contains("not allowed")
                || s.contains("permission denied");
    }

    private static String firstLine(String out) {
        String value = out == null ? "" : out.trim();
        if (value.isEmpty()) return "未知错误";
        int nl = value.indexOf('\n');
        return nl >= 0 ? value.substring(0, nl).trim() : value;
    }

    static String removeClone(int userId) {
        return exec("pm remove-user " + userId);
    }

    static String installTo(int userId, String pkg) {
        String out = exec("cmd package install-existing --user " + userId + " " + pkg);
        if (out.contains("Error") || out.contains("Exception")) {
            out += "\n（若提示未安装，请先在主空间装好该应用再执行）";
        }
        return out;
    }

    static String uninstallFrom(int userId, String pkg) {
        return exec("pm uninstall --user " + userId + " " + pkg);
    }

    /** 该用户（分身）里有没有装这个包。 */
    static boolean installed(int userId, String pkg) {
        String out = exec("pm list packages --user " + userId + " " + pkg);
        for (String line : out.split("\n")) {
            if (line.trim().equals("package:" + pkg)) return true;
        }
        return false;
    }

    /** 主空间里这个应用是不是系统应用（系统应用不给「卸载」入口，只卸分身副本）。 */
    static boolean systemApp(String pkg) {
        String out = exec("cmd package list packages -s " + pkg);
        for (String line : out.split("\n")) {
            if (line.trim().equals("package:" + pkg)) return true;
        }
        return false;
    }

    // ---------- NF设置里的系统兼容项 ----------

    private static final String IDC_DIR = "/data/system/devices/idc";
    private static final String IDC_FILE = IDC_DIR + "/scrcpy.idc";

    /** Escrcpy UHID 键盘兼容：scrcpy.idc 是否存在且写了 device.internal = 0。 */
    static boolean uhidCompatEnabled() {
        String out = exec("[ -f " + IDC_FILE + " ] && grep -q 'device.internal *= *0' " + IDC_FILE
                + " && echo __NF_YES__ || echo __NF_NO__");
        return out.contains("__NF_YES__");
    }

    /** 写入/移除 scrcpy.idc；成功返回空串，失败返回原因。需要重连 Escrcpy 才会重新枚举输入设备。 */
    static String setUhidCompat(boolean on) {
        String cmd;
        if (on) {
            cmd = "mkdir -p " + IDC_DIR
                    + "; printf 'device.internal = 0\\n' > " + IDC_FILE
                    + "; chown root:root " + IDC_FILE
                    + "; chmod 644 " + IDC_FILE
                    + "; restorecon -R " + IDC_DIR + " 2>/dev/null"
                    + "; cat " + IDC_FILE;
        } else {
            cmd = "rm -f " + IDC_FILE + "; echo __NF_REMOVED__";
        }
        String out = exec(cmd);
        if (on) return out.contains("device.internal = 0") ? "" : (out.isEmpty() ? "写入失败" : out);
        return out.contains("__NF_REMOVED__") ? "" : (out.isEmpty() ? "删除失败" : out);
    }

    /** 读取三导航栏常驻开关：1=开，其它按关处理。 */
    static boolean navBarForceVisible() {
        String out = exec("settings get secure nav_bar_force_visible");
        return "1".equals(out.trim());
    }

    static boolean setNavBarForceVisible(boolean on) {
        String out = exec("settings put secure nav_bar_force_visible " + (on ? "1" : "0")).trim().toLowerCase(java.util.Locale.US);
        return !(out.contains("error") || out.contains("exception") || out.contains("denial") || out.startsWith("err"));
    }

    // ---------- 系统级显示 ----------

    static String sizeInfo() {
        return exec("wm size") + "\n" + exec("wm density");
    }

    static int[] physicalSize() {
        String out = exec("wm size");
        Matcher m = Pattern.compile("Physical size: (\\d+)x(\\d+)").matcher(out);
        if (m.find()) {
            try {
                int a = Integer.parseInt(m.group(1));
                int b = Integer.parseInt(m.group(2));
                return new int[]{Math.min(a, b), Math.max(a, b)};
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    static int physicalDensity() {
        String out = exec("wm density");
        Matcher m = Pattern.compile("Physical density: (\\d+)").matcher(out);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    /** 短边 shortSide 像素，长边按物理比例推算；density 按短边等比缩放。 */
    static String applyShortSide(int shortSide) {
        int[] phys = physicalSize();
        if (phys == null) return "ERR 读取物理分辨率失败";
        int pw = phys[0];
        int ph = phys[1];
        long longSide = Math.round((double) shortSide * ph / pw);
        int density = physicalDensity();
        int targetDensity = density > 0 ? Math.max(72, Math.min(640, Math.round(density * (float) shortSide / pw))) : 0;
        StringBuilder sb = new StringBuilder();
        sb.append(exec("wm size " + shortSide + "x" + longSide)).append('\n');
        if (targetDensity > 0) sb.append(exec("wm density " + targetDensity)).append('\n');
        sb.append(exec("wm size")).append(' ').append(exec("wm density"));
        return sb.toString().trim();
    }

    static String resetSize() {
        return (exec("wm size reset") + "\n" + exec("wm density reset")).trim();
    }

    /** 记录当前 override（"WxH|density"），空串表示当时没有 override。 */
    static String captureOverride() {
        String out = exec("wm size") + "\n" + exec("wm density");
        String size = "";
        String density = "";
        Matcher m = Pattern.compile("Override size: (\\d+x\\d+)").matcher(out);
        if (m.find()) size = m.group(1);
        Matcher d = Pattern.compile("Override density: (\\d+)").matcher(out);
        if (d.find()) density = d.group(1);
        return size + "|" + density;
    }

    /** 撤销到 captureOverride() 记下的状态。 */
    static String restoreOverride(String snapshot) {
        String[] parts = snapshot == null ? new String[0] : snapshot.split("\\|", -1);
        StringBuilder sb = new StringBuilder();
        if (parts.length > 0 && !parts[0].isEmpty()) sb.append(exec("wm size " + parts[0]));
        else sb.append(exec("wm size reset"));
        sb.append('\n');
        if (parts.length > 1 && !parts[1].isEmpty()) sb.append(exec("wm density " + parts[1]));
        else sb.append(exec("wm density reset"));
        return sb.toString().trim() + "\n" + exec("wm size") + "\n" + exec("wm density");
    }

    // ---------- 系统级旋转 ----------

    static void lockRotation(int rotation) {
        exec("settings put system accelerometer_rotation 0");
        exec("settings put system user_rotation " + rotation);
    }

    static void autoRotation() {
        exec("settings put system accelerometer_rotation 1");
    }

    // ---------- 息屏挂机 ----------

    static boolean hangEnabled(Context c) {
        return c.getSharedPreferences(PREFS, 0).getBoolean("hang_on", false);
    }

    static void setHang(Context c, boolean on) {
        SharedPreferences p = c.getSharedPreferences(PREFS, 0);
        if (on) {
            if (!p.getBoolean("hang_saved", false)) {
                p.edit()
                        .putString("orig_timeout", get("screen_off_timeout"))
                        .putString("orig_stayon", get("stay_on_while_plugged_in"))
                        .putString("orig_bright", get("screen_brightness"))
                        .putString("orig_brightmode", get("screen_brightness_mode"))
                        .putBoolean("hang_saved", true)
                        .apply();
            }
            put("screen_off_timeout", "2147483647");
            put("stay_on_while_plugged_in", "7");
            put("screen_brightness_mode", "0");
            put("screen_brightness", "0");
            p.edit().putBoolean("hang_on", true).apply();
        } else {
            String timeout = p.getString("orig_timeout", "null");
            String stay = p.getString("orig_stayon", "null");
            String bright = p.getString("orig_bright", "null");
            String mode = p.getString("orig_brightmode", "null");
            put("screen_off_timeout", isNum(timeout) ? timeout : "60000");
            put("stay_on_while_plugged_in", isNum(stay) ? stay : "0");
            if (isNum(bright)) put("screen_brightness", bright);
            if (isNum(mode)) put("screen_brightness_mode", mode);
            p.edit().putBoolean("hang_on", false).putBoolean("hang_saved", false).apply();
        }
    }

    /** 开机后重下发（不动已保存的原值）。 */
    static void reapplyHang(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, 0);
        if (!p.getBoolean("hang_on", false)) return;
        put("screen_off_timeout", "2147483647");
        put("stay_on_while_plugged_in", "7");
        put("screen_brightness_mode", "0");
        put("screen_brightness", "0");
    }

    private static boolean isNum(String value) {
        if (value == null) return false;
        try {
            Integer.parseInt(value.trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static String get(String key) {
        return exec("settings get system " + key).trim();
    }

    static void put(String key, String value) {
        exec("settings put system " + key + " " + value);
    }

    // ---------- 跨用户自由窗口启动 ----------

    /** 打开系统的自由窗口支持，幂等。 */
    static void ensureFreeform() {
        exec("settings put global enable_freeform_support 1");
        exec("settings put global development_force_resizable_activities 1");
    }

    /** 在该用户里把应用以自由窗口拉起：当前用户不变，主空间的热点与网络不受影响。 */
    static String launchFreeform(int userId, String pkg) {
        String comp = resolve(pkg, userId);
        if (comp == null) return "用户 " + userId + " 里没有装 " + pkg;
        ensureFreeform();
        String out = exec("am start --user " + userId + " --windowingMode 5 -n " + comp);
        if (out.contains("Error") || out.contains("Exception")) return out;
        return "已在窗口里拉起（用户 " + userId + "）";
    }

    /** 该分身里已安装的第三方应用包名。 */
    static List<String> thirdParty(int userId) {
        List<String> list = new ArrayList<>();
        for (String line : exec("cmd package list packages -3 --user " + userId).split("\n")) {
            String t = line.trim();
            if (t.startsWith("package:")) list.add(t.substring(8));
        }
        return list;
    }

    // ---------- 一键启动全部 ----------

    static String launchAll(String pkg) {
        StringBuilder sb = new StringBuilder();
        for (User u : users()) {
            String comp = resolve(pkg, u.id);
            if (comp == null) {
                sb.append("用户 ").append(u.id).append("：未装\n");
                continue;
            }
            ensureFreeform();
            String out = exec("am start --user " + u.id + " --windowingMode 5 -n " + comp);
            boolean ok = !out.contains("Error") && !out.contains("Exception");
            sb.append("用户 ").append(u.id).append(ok ? "：已开窗" : "：" + out.replace('\n', ' ')).append('\n');
        }
        return sb.toString().trim();
    }

    static String resolve(String pkg, int userId) {
        String out = exec("cmd package resolve-activity --brief --user " + userId + " " + pkg);
        String found = null;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith(pkg + "/")) found = t;
        }
        return found;
    }
}
