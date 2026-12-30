package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 系统分辨率 / DPI 读写（逻辑沿用 NF 双开挂机的 Screen.java）：
 * 物理值、当前覆盖值、快照回滚、本机下限探测。
 *
 * 约束：所有 wm 操作必须串行；进入面板只读缓存，绝不自动探测；
 * 任何改 wm 的操作前必须先有 {@link NfResolutionGuard} 守护。
 */
final class NfResolution {
    static final Object OP_LOCK = new Object();
    private static final AtomicBoolean PROBING = new AtomicBoolean(false);
    private static final Object LOG_LOCK = new Object();
    static final int MAX_SIDE = 4096;
    static final int MIN_SIDE_GUARD = 64;
    static final float BASE_DP = 393f;
    static final int N = 8;
    static final String[] PN = {"2K", "1.5K", "1080P", "720P", "480P", "360P", "240P", "144P"};
    static final int[] PS = {1620, 1440, 1080, 720, 480, 360, 240, 144};
    static final int[] PL = {2880, 2560, 1920, 1280, 854, 640, 426, 256};

    private NfResolution() {}

    static final class State {
        int physW, physH, physDpi;
        int w, h, dpi;
        boolean sizeForced, dpiForced, ok;
    }

    static final class Min {
        int side;
        String src = "";
        int dpi;
        String dpiSrc = "rule";
    }

    static State read() {
        State s = new State();
        String so = NfRoot.exec("wm size");
        if (so != null && !so.startsWith("ERR")) {
            Matcher p = Pattern.compile("Physical size:\\s*(\\d+)x(\\d+)").matcher(so);
            if (p.find()) {
                s.physW = Integer.parseInt(p.group(1));
                s.physH = Integer.parseInt(p.group(2));
            }
            Matcher o = Pattern.compile("Override size:\\s*(\\d+)x(\\d+)").matcher(so);
            if (o.find()) {
                s.w = Integer.parseInt(o.group(1));
                s.h = Integer.parseInt(o.group(2));
                s.sizeForced = true;
            } else {
                s.w = s.physW;
                s.h = s.physH;
            }
            s.ok = s.physW > 0;
        }
        String dn = NfRoot.exec("wm density");
        if (dn != null && !dn.startsWith("ERR")) {
            Matcher p = Pattern.compile("Physical density:\\s*(\\d+)").matcher(dn);
            if (p.find()) s.physDpi = Integer.parseInt(p.group(1));
            Matcher o = Pattern.compile("Override density:\\s*(\\d+)").matcher(dn);
            if (o.find()) {
                s.dpi = Integer.parseInt(o.group(1));
                s.dpiForced = true;
            } else {
                s.dpi = s.physDpi;
            }
        }
        return s;
    }

    /** 当前状态快照，形如 size=854x480;dpi=140；未覆盖写 default。 */
    static String snapshot(State s) {
        if (s == null || !s.ok) return "";
        return "size=" + (s.sizeForced ? s.w + "x" + s.h : "default")
                + ";dpi=" + (s.dpiForced ? String.valueOf(s.dpi) : "default");
    }

    /** size 形如 "720x1280"，空或 default 表示恢复物理默认；dpi 为空或 default 同理。 */
    static String apply(String size, String dpi) {
        StringBuilder err = new StringBuilder();
        String o1;
        if (size == null || size.length() == 0 || "default".equals(size)) {
            o1 = NfRoot.exec("wm size reset");
        } else {
            o1 = NfRoot.exec("wm size " + size);
        }
        if (isErr(o1)) err.append(o1.trim()).append('\n');

        String o2;
        if (dpi == null || dpi.length() == 0 || "default".equals(dpi) || "0".equals(dpi)) {
            o2 = NfRoot.exec("wm density reset");
        } else {
            o2 = NfRoot.exec("wm density " + dpi);
        }
        if (isErr(o2)) err.append(o2.trim()).append('\n');
        return err.toString().trim();
    }

    /** 按快照回滚。 */
    static String restore(String snap) {
        String size = "default", dpi = "default";
        if (snap != null) {
            for (String kv : snap.split(";")) {
                int i = kv.indexOf('=');
                if (i <= 0) continue;
                String k = kv.substring(0, i).trim();
                String v = kv.substring(i + 1).trim();
                if ("size".equals(k)) size = v;
                if ("dpi".equals(k)) dpi = v;
            }
        }
        return apply(size, dpi);
    }

    private static boolean isErr(String o) {
        if (o == null) return false;
        String t = o.trim();
        return t.startsWith("ERR") || t.startsWith("Error") || t.startsWith("error");
    }

    static String describe(State s) {
        if (!s.ok) return "无法读取（需要先激活 Root 或 ADB）";
        StringBuilder b = new StringBuilder();
        b.append("物理 ").append(s.physW).append("×").append(s.physH).append(" @").append(s.physDpi).append("dpi");
        if (s.sizeForced || s.dpiForced) {
            b.append(" · 当前 ").append(s.w).append("×").append(s.h).append(" @").append(s.dpi).append("dpi");
        } else {
            b.append(" · 当前为设备默认");
        }
        return b.toString();
    }

    // ---------- 本机下限探测 ----------

    private static final int PROBE_SIZE = 144;

    static boolean minCached(Context c) {
        return c.getSharedPreferences(NfRoot.PREFS, 0).getInt("min_side", 0) > 0;
    }

    static Min cachedMin(Context c) {
        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        Min m = new Min();
        m.side = p.getInt("min_side", 0);
        m.src = p.getString("min_side_src", "");
        m.dpi = p.getInt("min_dpi", 24);
        m.dpiSrc = "rule";
        return m;
    }

    /**
     * 探测本机最低短边：设 144×144 读回被夹上去的值，再还原快照。
     * 仅允许用户手动触发；必须先在独立 root 守护就绪后才改 wm，全程串行，
     * 快照写回后回读校验，失败则强制回默认，绝不在面板打开时自动调用。
     */
    static Min probe(Context c, boolean force) {
        if (!force && minCached(c)) return cachedMin(c);
        Min m = new Min();
        m.dpi = 24;
        m.dpiSrc = "rule";
        if (c == null) { m.src = "nobackend"; return m; }
        if (!PROBING.compareAndSet(false, true)) {
            m.src = "busy";
            return m;
        }
        synchronized (OP_LOCK) {
            try {
                if (!force && minCached(c)) return cachedMin(c);
                State before = read();
                if (!before.ok) {
                    m.src = "nobackend";
                    log(c, "probe-abort nobackend");
                    return m;
                }
                String snap = snapshot(before);
                // 探测窗口 30 秒：即使 App 中途死掉/黑屏，守护也会恢复默认
                boolean guardOk = NfResolutionGuard.start(c,
                        System.currentTimeMillis() + 15_000L, 30);
                if (!guardOk) {
                    m.src = "noguard";
                    log(c, "probe-abort guard-start-failed snap=" + snap);
                    return m;
                }
                boolean restored = false;
                try {
                    log(c, "probe-start snap=" + snap);
                    apply(PROBE_SIZE + "x" + PROBE_SIZE, "");
                    try { Thread.sleep(450L); } catch (Throwable ignored) {}
                    State s = read();
                    if (s.ok && s.sizeForced) {
                        int side = Math.min(s.w, s.h);
                        if (side > PROBE_SIZE) { m.side = side; m.src = "system"; }
                        else { m.side = PROBE_SIZE; m.src = "none"; }
                    }
                } catch (Throwable t) {
                    log(c, "probe-exception " + t);
                } finally {
                    restored = restoreAndVerifyLocked(snap);
                    if (!restored) {
                        log(c, "probe-restore-failed snap=" + snap + " -> force default");
                        resetDefaultAndVerifyLocked(c, "probe-restore-failed");
                        m.side = 0;
                        m.src = "restorefail";
                    }
                    NfResolutionGuard.stop(c, true);
                }
                if (restored && m.side > 0) {
                    SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
                    p.edit().putInt("min_side", m.side).putString("min_side_src", m.src)
                            .putInt("min_dpi", m.dpi).apply();
                }
                log(c, "probe-done side=" + m.side + " src=" + m.src + " restored=" + restored);
                return m;
            } finally {
                PROBING.set(false);
            }
        }
    }

    /** 回滚到快照并回读校验；最多尝试 3 次。 */
    private static boolean restoreAndVerifyLocked(String snap) {
        if (snap == null || snap.isEmpty()) return false;
        for (int i = 0; i < 3; i++) {
            restore(snap);
            try { Thread.sleep(700L); } catch (Throwable ignored) {}
            State s = read();
            if (s.ok && snap.equals(snapshot(s))) return true;
        }
        return false;
    }

    /** 强制回默认并回读校验；最多尝试 3 次。 */
    static boolean resetDefaultAndVerify(Context c, String reason) {
        synchronized (OP_LOCK) {
            return resetDefaultAndVerifyLocked(c, reason);
        }
    }

    private static boolean resetDefaultAndVerifyLocked(Context c, String reason) {
        log(c, "reset-default-start reason=" + reason);
        for (int i = 0; i < 3; i++) {
            String err = apply("", "");
            try { Thread.sleep(800L); } catch (Throwable ignored) {}
            State s = read();
            if (s.ok && !s.sizeForced && !s.dpiForced) {
                log(c, "reset-default-ok reason=" + reason + " attempt=" + (i + 1));
                return true;
            }
            log(c, "reset-default-retry reason=" + reason + " attempt=" + (i + 1)
                    + " err=" + err.replace('\n', ' '));
        }
        log(c, "reset-default-failed reason=" + reason);
        return false;
    }

    // ---------- 会话 / 永久生效状态 ----------

    static boolean isPermanentEnabled(Context c) {
        if (c == null) return false;
        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        return p.getBoolean("res_perm_enabled", false)
                && (!p.getString("res_perm_size", "").isEmpty()
                || !p.getString("res_perm_dpi", "").isEmpty());
    }

    /** 已应用并点击过保留的本次开机会话（永久生效入口只有此时才允许出现）。 */
    static boolean isRetainedSession(Context c) {
        if (c == null) return false;
        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        return p.getBoolean("res_session_active", false)
                && p.getLong("res_session_until", 0L) > 0L
                && (!p.getString("res_active_size", "").isEmpty()
                || !p.getString("res_active_dpi", "").isEmpty());
    }

    static String specText(String size, String dpi) {
        String s = size == null ? "" : size.trim();
        String d = dpi == null ? "" : dpi.trim();
        if (s.isEmpty()) {
            return (d.isEmpty() ? "设备默认" : d + " dpi");
        }
        String sizeTxt = s.replace("x", "×");
        return sizeTxt + " / " + (d.isEmpty() || "0".equals(d) || "default".equals(d) ? "设备默认" : d + " dpi");
    }

    /** 旧版遗留的持久分辨率/待确认/会话字段，决定启动或开机时是否需要强制复位。 */
    static boolean hasResolutionSession(Context c) {
        if (c == null) return false;
        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        return p.getBoolean("res_session_active", false)
                || !p.getString("res_size", "").isEmpty()
                || !p.getString("res_dpi", "").isEmpty()
                || p.getLong("pending_until", 0L) > 0L
                || p.contains("prev_wm");
    }

    static String bootId() {
        String out = NfRoot.exec("cat /proc/sys/kernel/random/boot_id 2>/dev/null");
        if (out == null || out.startsWith("ERR")) return "";
        return out.trim();
    }

    /**
     * 开机完成后兜底：
     * - 普通会话/旧配置：强制复位并清状态；
     * - 永久生效：早启脚本先复位到安全默认（DONE 文件按 boot_id 确认），再下发已保留的永久规格并回读校验，
     *   任一步失败都恢复默认并关闭永久生效。
     */
    static void onBootCompleted(Context c) {
        if (c == null) return;
        boolean marker = NfResolutionGuard.resetOnBootFiles();
        if (!isPermanentEnabled(c)) {
            boolean dirty = marker || hasResolutionSession(c);
            NfResolutionGuard.clearPermanentMarker(c);
            if (!dirty) {
                log(c, "boot-clean skip (no session)");
                return;
            }
            resetDefaultAndVerify(c, marker ? "boot-marker" : "boot-legacy");
            NfResolutionGuard.stop(c, true);
            clearResolutionPrefs(c);
            log(c, "boot-clean done marker=" + marker);
            return;
        }

        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        final String size = p.getString("res_perm_size", "");
        final String dpi = p.getString("res_perm_dpi", "");
        final String boot = bootId();
        log(c, "boot-perm-start size=" + size + " dpi=" + dpi + " marker=" + marker);
        NfResolutionGuard.stop(c, true);
        if (!NfResolutionGuard.waitBootReset(c, 15000, boot)) {
            log(c, "boot-perm-abort boot-reset-handshake-timeout");
            failBootPermanent(c, "perm-boot-handshake-failed");
            return;
        }
        final NfResolution.State before = read();
        if (before.ok && (before.sizeForced || before.dpiForced)) {
            resetDefaultAndVerify(c, "perm-boot-preclean");
        }
        if (!NfResolutionGuard.start(c, 0L, 600)) {
            log(c, "boot-perm-abort guard-start-failed");
            failBootPermanent(c, "perm-boot-guard-failed");
            return;
        }
        String err = apply(size, dpi);
        try { Thread.sleep(900L); } catch (Throwable ignored) {}
        NfResolution.State after = read();
        boolean ok = after != null && after.ok && matches(after, size, dpi);
        log(c, "boot-perm-apply ok=" + ok + " err=" + (err == null ? "" : err.replace('\n', ' '))
                + " actual=" + (after == null ? "null" : (after.w + "x" + after.h + "@" + after.dpi
                + " forced=" + after.sizeForced + "/" + after.dpiForced)));
        if (!ok) {
            failBootPermanent(c, "perm-boot-apply-failed");
            return;
        }
        NfResolutionGuard.stop(c, true); // 只清本次守护标记，保留永久标记供下次开机先复位
        NfResolutionGuard.startPermanentEscape(c, 10);
        p.edit().remove("res_session_active").remove("res_session_until").remove("res_boot_id")
                .remove("pending_until").remove("pending_size").remove("pending_dpi").remove("prev_wm")
                .apply();
        log(c, "boot-perm-applied size=" + size + " dpi=" + dpi);
    }

    static boolean matches(State s, String size, String dpi) {
        if (s == null || !s.ok) return false;
        String sz = size == null ? "" : size.trim();
        if (sz.isEmpty()) {
            if (s.sizeForced) return false;
        } else {
            Matcher m = Pattern.compile("^(\\d+)x(\\d+)$").matcher(sz);
            if (!m.matches()) return false;
            int w = Integer.parseInt(m.group(1));
            int h = Integer.parseInt(m.group(2));
            if (!s.sizeForced || s.w != w || s.h != h) return false;
        }
        String dp = dpi == null ? "" : dpi.trim();
        if (dp.isEmpty() || "0".equals(dp) || "default".equals(dp)) {
            if (s.dpiForced) return false;
        } else {
            int d;
            try { d = Integer.parseInt(dp); } catch (Throwable t) { return false; }
            if (!s.dpiForced || s.dpi != d) return false;
        }
        return true;
    }

    private static void failBootPermanent(Context c, String reason) {
        resetDefaultAndVerify(c, reason);
        NfResolutionGuard.stop(c, true);
        clearResolutionPrefs(c);
        NfResolutionGuard.clearPermanentMarker(c);
        log(c, "boot-perm-disabled reason=" + reason);
    }

    /** 清本次会话/旧字段，保留永久生效配置（用于永久模式自身状态切换）。 */
    static void clearSessionPrefs(Context c) {
        if (c == null) return;
        c.getSharedPreferences(NfRoot.PREFS, 0).edit()
                .remove("res_size").remove("res_dpi")
                .remove("pending_until").remove("prev_wm")
                .remove("pending_size").remove("pending_dpi")
                .remove("res_session_active").remove("res_session_until")
                .remove("res_boot_id").remove("res_session_size").remove("res_session_dpi")
                .apply();
    }

    static void clearResolutionPrefs(Context c) {
        clearSessionPrefs(c);
        if (c == null) return;
        c.getSharedPreferences(NfRoot.PREFS, 0).edit()
                .remove("res_active_size").remove("res_active_dpi")
                .remove("res_perm_enabled").remove("res_perm_size").remove("res_perm_dpi")
                .apply();
    }

    static void reapplyBoot(Context c) {
        onBootCompleted(c);
    }

    // ---------- 持久日志（App 私有 files/nf_res.log） ----------

    static void log(Context c, String msg) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date())
                + " " + (msg == null ? "" : msg);
        try { android.util.Log.i("NfRes", line); } catch (Throwable ignored) {}
        if (c == null) return;
        synchronized (LOG_LOCK) {
            File f = new File(c.getFilesDir(), "nf_res.log");
            try {
                if (f.length() > 256 * 1024) {
                    File old = new File(c.getFilesDir(), "nf_res.old.log");
                    if (old.exists()) old.delete();
                    f.renameTo(old);
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {}
        }
    }
}