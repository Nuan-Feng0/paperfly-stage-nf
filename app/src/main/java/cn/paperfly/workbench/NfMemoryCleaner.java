package cn.paperfly.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 悬浮球长按清理内存：只清理可回收的后台缓存进程，保护前台应用、侧边栏应用与工作台自身。 */
final class NfMemoryCleaner {
    interface Callback { void done(String message); }

    private static final String KEY_KEEP = "clean_keep_packages";
    private static final Pattern PKG_IN_FOCUS = Pattern.compile("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/");
    private static final Pattern SAFE_PACKAGE = Pattern.compile("[A-Za-z0-9_.]+");
    private static final Pattern RESULT = Pattern.compile("NFM_KILLED=(\\d+)\\s+NFM_FREED=(-?\\d+)(?:\\s+NFM_RSS=(\\d+))?");

    private NfMemoryCleaner() {}

    /** 记录当前工作台里的应用包名（含侧边栏应用），清理后台进程时整包跳过。 */
    static void rememberPackages(Context context, Collection<String> packages) {
        if (context == null) return;
        TreeSet<String> clean = new TreeSet<>();
        if (packages != null) {
            for (String p : packages) if (valid(p)) clean.add(p);
        }
        StringBuilder joined = new StringBuilder();
        for (String p : clean) {
            if (joined.length() > 0) joined.append(',');
            joined.append(p);
        }
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(NfRoot.PREFS, 0);
        if (!joined.toString().equals(sp.getString(KEY_KEEP, ""))) {
            sp.edit().putString(KEY_KEEP, joined.toString()).apply();
        }
    }

    static void cleanAsync(Context context, Callback callback) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            String message;
            try {
                message = cleanNow(app);
            } catch (Throwable error) {
                message = "清理内存失败：" + error.getClass().getSimpleName();
            }
            final String result = message;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (callback != null) callback.done(result);
            });
        }, "nf-mem-clean");
        worker.setDaemon(true);
        worker.start();
    }

    private static String cleanNow(Context context) {
        if (!NfRoot.available()) return "清理内存需要 Root 权限";
        TreeSet<String> keep = new TreeSet<>();
        keep.add("cn.paperfly.workbench.nf");
        keep.add("com.android.systemui");
        SharedPreferences sp = context.getSharedPreferences(NfRoot.PREFS, 0);
        String saved = sp.getString(KEY_KEEP, "");
        if (saved != null) {
            for (String p : saved.split(",")) if (valid(p)) keep.add(p);
        }
        String focus = NfRoot.exec("{ dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity|mFocusedApp' | head -n 8; "
                + "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -n 8; } 2>/dev/null");
        if (focus != null && !focus.startsWith("ERR")) {
            Matcher matcher = PKG_IN_FOCUS.matcher(focus);
            while (matcher.find()) {
                String p = matcher.group(1);
                if (valid(p)) keep.add(p);
            }
        }
        StringBuilder keepArg = new StringBuilder();
        for (String p : keep) {
            if (keepArg.length() > 0) keepArg.append(' ');
            keepArg.append(p);
        }
        // 不要对每个 /proc 进程 fork cat/tr：那会跑 20 秒以上，超过 NfRoot.exec 的 20 秒超时，
        // 导致清理失败并强制重建 root shell（重新触发 root 授权提示）。oom_score_adj 用 shell 内建 read，
        // 只有真正候选进程才读 cmdline。
        String script = "before=$(grep -m1 '^MemAvailable:' /proc/meminfo 2>/dev/null | tr -dc '0-9'); before=${before:-0}\n"
                + "keep=\"" + keepArg + "\"\n"
                + "killed=0; rss=0\n"
                + "for p in /proc/[0-9]*; do\n"
                + "  d=${p#/proc/}; [ \"$d\" = \"$$\" ] && continue\n"
                + "  adj=\n"
                + "  read -r adj < \"$p/oom_score_adj\" 2>/dev/null || continue\n"
                + "  case \"$adj\" in ''|*[!0-9-]*) continue ;; esac\n"
                + "  [ \"$adj\" -lt 900 ] 2>/dev/null && continue\n"
                + "  cmd=$(tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null) || continue\n"
                + "  [ -z \"$cmd\" ] && continue\n"
                + "  case \"$cmd\" in *paperfly_workbench*) continue ;; esac\n"
                + "  base=${cmd%% *}; base=${base%%:*}\n"
                + "  skip=0; for k in $keep; do [ \"$base\" = \"$k\" ] && skip=1 && break; done\n"
                + "  [ \"$skip\" = \"1\" ] && continue\n"
                + "  rss_pid=0\n"
                + "  while read -r rk rv rest; do [ \"$rk\" = \"VmRSS:\" ] && { rss_pid=${rv:-0}; break; }; done < \"$p/status\" 2>/dev/null\n"
                + "  if kill -9 \"$d\" 2>/dev/null; then killed=$((killed+1)); rss=$((rss+rss_pid)); fi\n"
                + "done\n"
                + "after=$(grep -m1 '^MemAvailable:' /proc/meminfo 2>/dev/null | tr -dc '0-9'); after=${after:-0}\n"
                + "echo \"NFM_KILLED=$killed NFM_FREED=$((after-before)) NFM_RSS=$rss\"\n";
        String out = NfRoot.exec(script);
        if (out == null || out.startsWith("ERR")) return "清理内存失败";
        Matcher result = RESULT.matcher(out);
        if (!result.find()) return "已清理后台内存";
        int killed = 0;
        long freedKb = 0;
        long rssKb = 0;
        try {
            killed = Integer.parseInt(result.group(1));
            freedKb = Math.max(0L, Long.parseLong(result.group(2)));
            if (result.group(3) != null) rssKb = Math.max(0L, Long.parseLong(result.group(3)));
        } catch (NumberFormatException ignored) {}
        if (killed <= 0) return "没有可清理的后台内存";
        // 杀进程后内存可能立即被内核缓存复用，MemAvailable 变化会偏小甚至为 0；
        // 变化不足 0.5 MB 时用被清理进程的 RSS 兜底，保证每次都给出释放量。
        long reportedKb = freedKb >= 512L ? freedKb : Math.max(freedKb, rssKb);
        return "已清理 " + killed + " 个后台进程，释放约 " + formatMemory(reportedKb);
    }

    private static String formatMemory(long kb) {
        if (kb >= 1024L) return Math.round(kb / 1024d) + " MB";
        if (kb > 0L) return "不足 1 MB";
        return "0 MB";
    }

    private static boolean valid(String p) {
        return p != null && SAFE_PACKAGE.matcher(p).matches();
    }
}