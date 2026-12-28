package cn.paperfly.workbench;

/** 读取 LSPosed / Xposed 框架与「NF分身多开补丁」Hook 的真实连接状态（只读，需要 Root）。 */
final class NfModuleStatus {
    static final class Status {
        final boolean frameworkOn;
        final String frameworkType; // lsp / xp / none
        final String label;         // LSPosed / Xposed / Vector / ''
        final boolean hookEffective;
        final String hookVersion;

        Status(boolean frameworkOn, String frameworkType, String label,
               boolean hookEffective, String hookVersion) {
            this.frameworkOn = frameworkOn;
            this.frameworkType = frameworkType == null ? "none" : frameworkType;
            this.label = label == null ? "" : label;
            this.hookEffective = hookEffective;
            this.hookVersion = hookVersion == null ? "" : hookVersion;
        }

        boolean ready() {
            return frameworkOn && hookEffective;
        }

        String displayName() {
            if (frameworkOn) {
                if (!label.isEmpty()) return label;
                return "xp".equals(frameworkType) ? "Xposed" : "LSPosed";
            }
            return "LSPosed / Xposed";
        }

        String pillText() {
            if (!frameworkOn) return "未连接 · Hook 未生效";
            return hookEffective ? "已连接 · Hook 已生效" : "已连接 · Hook 未生效";
        }

        String description() {
            if (hookEffective) return displayName() + " 已连接 · NF工作台扩展补丁已生效";
            if (frameworkOn) return displayName() + " 已连接 · NF工作台扩展补丁未生效";
            return "未检测到 LSPosed / Xposed 模块 · Hook 未生效";
        }

        String versionLine() {
            if (hookEffective) {
                String v = hookVersion.isEmpty() ? "?" : hookVersion;
                return "v" + v + "（新建分身空间 / 虚拟屏前台调度 Hook 可用）";
            }
            if (frameworkOn) return "请启用「NF分身多开补丁」并勾选系统框架后重启";
            return "连接模块后可用于新建分身空间等扩展能力";
        }
    }

    private static final Status OFF = new Status(false, "none", "", false, "");

    private NfModuleStatus() {}

    static Status detect() {
        String out;
        try {
            out = NfRoot.exec(buildCommand());
        } catch (Throwable error) {
            return OFF;
        }
        if (out == null) return OFF;
        String best = "";
        for (String raw : out.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("ERR")) continue;
            if (line.indexOf('\t') > 0) best = line;
        }
        if (best.isEmpty()) return OFF;
        String[] parts = best.split("\t");
        if (parts.length < 2) return OFF;
        String type = parts[0].trim().toLowerCase(java.util.Locale.ROOT);
        boolean on = "1".equals(parts[1].trim());
        String label = parts.length > 2 ? parts[2].trim() : "";
        if (label.isEmpty()) label = "xp".equals(type) ? "Xposed" : ("lsp".equals(type) ? "LSPosed" : "");
        String hook = parts.length > 3 ? parts[3].trim() : "";
        boolean hookOn = hook.startsWith("hook=1");
        String ver = "";
        if (hookOn) {
            for (String kv : hook.split(";")) {
                if (kv.startsWith("ver=")) {
                    ver = kv.substring(4).trim();
                    break;
                }
            }
        }
        return new Status(on, type, label, hookOn, ver);
    }

    private static String buildCommand() {
        return "if [ -r /data/adb/modules/appmgr/appmgr.sh ]; then\n"
                + "  sh /data/adb/modules/appmgr/appmgr.sh modulestate 2>/dev/null\n"
                + "else\n"
                + "  lsp=0; xp=0; lab=''\n"
                + "  for d in /proc/[0-9]*; do\n"
                + "    c=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null)\n"
                + "    [ -n \"$c\" ] || continue\n"
                + "    case \"$c\" in *appmgr*) continue ;; esac\n"
                + "    case \"$c\" in lspd|lspd\\ *|*/lspd|*/lspd\\ *|*zygisk_lsposed*|*org.lsposed.lspd*) lsp=1 ;; "
                + "*zygisk_vector*|*org.matrix.vector*) xp=1; [ -n \"$lab\" ] || lab=Vector ;; "
                + "*de.robv.android.xposed*|*XposedBridge*) xp=1; [ -n \"$lab\" ] || lab=Xposed ;; esac\n"
                + "  done\n"
                + "  [ -r /system/framework/XposedBridge.jar ] && xp=1\n"
                + "  hk='hook=0'\n"
                + "  if [ -r /data/system/nf_hook.state ]; then\n"
                + "    s=$(tr -d '\\r\\n' < /data/system/nf_hook.state 2>/dev/null)\n"
                + "    p=$(printf '%s' \"$s\" | tr ';' '\\n' | sed -n 's/^pid=//p' | head -1)\n"
                + "    v=$(printf '%s' \"$s\" | tr ';' '\\n' | sed -n 's/^ver=//p' | head -1)\n"
                + "    if [ -n \"$p\" ] && [ -d \"/proc/$p\" ] && tr '\\0' ' ' < \"/proc/$p/cmdline\" 2>/dev/null | grep -q system_server; then hk=\"hook=1;ver=${v:-?}\"; fi\n"
                + "  fi\n"
                + "  if [ \"$lsp\" = 1 ]; then printf 'lsp\\t1\\tLSPosed\\t%s\\n' \"$hk\"; "
                + "elif [ \"$xp\" = 1 ]; then printf 'xp\\t1\\t%s\\t%s\\n' \"${lab:-Xposed}\" \"$hk\"; "
                + "else printf 'none\\t0\\t\\t%s\\n' \"$hk\"; fi\n"
                + "fi";
    }
}