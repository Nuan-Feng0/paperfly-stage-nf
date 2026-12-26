package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 系统分辨率 / DPI 读写（逻辑沿用 NF 双开挂机的 Screen.java）：
 * 物理值、当前覆盖值、快照回滚、本机下限探测。
 */
final class NfResolution {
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
     * 只动 wm size，不动 density（与 NF 一致，避免低 DPI 把桌面打崩）。
     */
    static Min probe(Context c, boolean force) {
        if (!force && minCached(c)) return cachedMin(c);
        Min m = new Min();
        State before = read();
        if (!before.ok) {
            m.src = "nobackend";
            m.dpiSrc = "rule";
            return m;
        }
        String snap = snapshot(before);
        try {
            apply(PROBE_SIZE + "x" + PROBE_SIZE, "");
            try { Thread.sleep(400L); } catch (Throwable ignored) {}
            State s = read();
            if (s.ok && s.sizeForced) {
                int side = Math.min(s.w, s.h);
                if (side > PROBE_SIZE) { m.side = side; m.src = "system"; }
                else { m.side = PROBE_SIZE; m.src = "none"; }
            }
        } catch (Throwable ignored) {
        }
        if (snap.length() > 0) restore(snap);
        m.dpi = 24;
        m.dpiSrc = "rule";
        if (m.side > 0) {
            c.getSharedPreferences(NfRoot.PREFS, 0).edit()
                    .putInt("min_side", m.side).putString("min_side_src", m.src)
                    .putInt("min_dpi", m.dpi).apply();
        }
        return m;
    }

    // ---------- 开机重下发 / 自动保持 ----------

    /** 检查已保存的分辨率/DPI 是否仍然生效，不一致就重新下发（待确认的 30 秒窗口内跳过）。 */
    static boolean ensureApplied(Context c) {
        SharedPreferences p = c.getSharedPreferences(NfRoot.PREFS, 0);
        if (p.getLong("pending_until", 0L) > 0L) return false;
        String size = p.getString("res_size", "");
        String dpi = p.getString("res_dpi", "");
        if (size.isEmpty() && dpi.isEmpty()) return false;
        State s = read();
        if (!s.ok) return false;
        boolean need = false;
        if (!size.isEmpty() && (!s.sizeForced || !(s.w + "x" + s.h).equals(size))) need = true;
        if (!dpi.isEmpty() && (!s.dpiForced || !String.valueOf(s.dpi).equals(dpi))) need = true;
        if (!need) return false;
        apply(size, dpi);
        return true;
    }

    static void reapplyBoot(Context c) {
        ensureApplied(c);
    }
}