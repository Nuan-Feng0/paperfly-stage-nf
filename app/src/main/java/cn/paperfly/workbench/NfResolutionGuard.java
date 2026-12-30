package cn.paperfly.workbench;

import android.content.Context;

/**
 * 分辨率改动保护：根 shell 守护 + 开机早启复位脚本。
 *
 * 不依赖 App 进程：
 * - 应用/探测前必须先启动守护，成功后才允许执行 wm 命令；
 * - 30 秒未确认、App 进程消失、窗口耗尽异常、按音量加/减/电源键、系统息屏/面板灭屏都会恢复默认；
 * - 守护会话期间保留 /data/local/tmp/nf_res_session，开机早启脚本检测到它就复位，保证仅本次开机生效；
 * - 每次重启不会无条件清掉其它工具/系统自己的密度设置，只有存在 NF 会话标记时才复位。
 */
final class NfResolutionGuard {
    static final String MARKER = "/data/local/tmp/nf_res_session";
    static final String PERM_FILE = "/data/local/tmp/nf_res_perm";
    static final String DONE_FILE = "/data/local/tmp/nf_res_boot_done";
    static final String PID_FILE = "/data/local/tmp/nf_res_guard.pid";
    static final String LOG_FILE = "/data/local/tmp/nf_res_guard.log";
    static final String SCRIPT_FILE = "/data/local/tmp/nf_res_guard.sh";
    static final String ESC_SCRIPT_FILE = "/data/local/tmp/nf_res_boot_escape.sh";
    static final String BOOT_SCRIPT_FILE = "/data/adb/service.d/nf_resolution_reset.sh";
    static final String RESET_ACTION = "cn.paperfly.workbench.nf.action.RES_RESET";

    private NfResolutionGuard() {}

    /** 启动（或替换）独立 root 守护；必须返回 true 才允许改 wm。 */
    static boolean start(Context c, long pendingUntilMs, int windowSec) {
        if (c == null) return false;
        installBootScript(c);
        final String pkg = c.getPackageName();
        final int win = Math.max(5, windowSec);
        String cmd = "cat > " + SCRIPT_FILE + " <<'NF_GUARD_EOF'\n"
                + GUARD_SCRIPT + "\nNF_GUARD_EOF\n"
                + "chmod 700 " + SCRIPT_FILE + "\n"
                + "if [ -f " + PID_FILE + " ]; then p=$(cat " + PID_FILE + " 2>/dev/null); "
                + "[ -n \"$p\" ] && kill \"$p\" 2>/dev/null; fi\n"
                + "pkill -f '[n]f_res_guard.sh' 2>/dev/null\n"
                + "sleep 0.25\n"
                + "nohup sh " + SCRIPT_FILE + " '" + pendingUntilMs + "' '" + win + "' '" + pkg
                + "' >/dev/null 2>&1 </dev/null &\n"
                + "sleep 0.6\n"
                + "p=$(cat " + PID_FILE + " 2>/dev/null)\n"
                + "[ -n \"$p\" ] && kill -0 \"$p\" 2>/dev/null && echo NF_GUARD_OK:$p || echo NF_GUARD_FAIL\n";
        String out = NfRoot.exec(cmd);
        boolean ok = out != null && out.contains("NF_GUARD_OK:");
        NfResolution.log(c, "guard-start pending=" + pendingUntilMs + " window=" + win
                + " ok=" + ok + " out=" + trim(out));
        return ok;
    }

    /** 停掉守护；clearMarker=true 时同时清理会话标记（默认已恢复时用）。 */
    static void stop(Context c, boolean clearMarker) {
        String cmd = "if [ -f " + PID_FILE + " ]; then p=$(cat " + PID_FILE + " 2>/dev/null); "
                + "[ -n \"$p\" ] && kill \"$p\" 2>/dev/null; fi\n"
                + "pkill -f '[n]f_res_guard.sh' 2>/dev/null\n"
                + "pkill -f '[n]f_res_boot_escape.sh' 2>/dev/null\n"
                + "rm -f /data/local/tmp/nf_res_esc.* /data/local/tmp/nf_res_esc_trig.* 2>/dev/null\n"
                + (clearMarker ? "rm -f " + MARKER + " " + PID_FILE
                + " /data/local/tmp/nf_res_ev.* /data/local/tmp/nf_res_trig.* 2>/dev/null\n" : "")
                + "echo NF_GUARD_STOP\n";
        String out = NfRoot.exec(cmd);
        if (c != null) NfResolution.log(c, "guard-stop clearMarker=" + clearMarker + " out=" + trim(out));
    }

    /** 开机复位：由 NfBootReceiver 在主系统启动后调用（早启脚本之外的兜底）。 */
    static boolean resetOnBootFiles() {
        String out = NfRoot.exec("[ -f " + MARKER + " ] && echo NF_MARK_YES || echo NF_MARK_NO; "
                + "rm -f " + PID_FILE + " /data/local/tmp/nf_res_ev.* /data/local/tmp/nf_res_trig.* 2>/dev/null");
        return out != null && out.contains("NF_MARK_YES");
    }

    /** 写入跨开机永久标记并确保早启复位脚本已安装；失败时不允许启用永久生效。 */
    static boolean enablePermanent(Context c, String size, String dpi) {
        if (c == null) return false;
        installBootScript(c);
        String ss = safeToken(size);
        String sd = safeToken(dpi);
        String boot = safeToken(NfResolution.bootId());
        String cmd = "printf '%s\\n' 'size=" + ss + ";dpi=" + sd + ";boot=" + boot + "' > "
                + PERM_FILE + " && chmod 600 " + PERM_FILE
                + " && [ -f " + PERM_FILE + " ] && echo NF_PERM_OK || echo NF_PERM_FAIL";
        String out = NfRoot.exec(cmd);
        boolean ok = out != null && out.contains("NF_PERM_OK");
        NfResolution.log(c, "perm-marker-write ok=" + ok + " size=" + ss + " dpi=" + sd);
        return ok;
    }

    static void clearPermanentMarker(Context c) {
        String out = NfRoot.exec("rm -f " + PERM_FILE + " 2>/dev/null; "
                + "pkill -f '[n]f_res_boot_escape.sh' 2>/dev/null; "
                + "rm -f /data/local/tmp/nf_res_esc.* /data/local/tmp/nf_res_esc_trig.* 2>/dev/null; "
                + "echo NF_PERM_CLEAR");
        if (c != null) NfResolution.log(c, "perm-marker-clear out=" + trim(out));
    }

    /** 永久生效开机下发成功后的 10 秒紧急退出窗口：只监听音量减，其它按键/息屏不影响永久生效。 */
    static void startPermanentEscape(Context c, int seconds) {
        if (c == null) return;
        final String pkg = c.getPackageName();
        final int sec = Math.max(3, seconds);
        String cmd = "cat > " + ESC_SCRIPT_FILE + " <<'NF_ESC_EOF'\n"
                + ESCAPE_SCRIPT + "\nNF_ESC_EOF\n"
                + "chmod 700 " + ESC_SCRIPT_FILE + "\n"
                + "pkill -f '[n]f_res_boot_escape.sh' 2>/dev/null\n"
                + "nohup sh " + ESC_SCRIPT_FILE + " '" + sec + "' '" + pkg
                + "' >/dev/null 2>&1 </dev/null &\n"
                + "sleep 0.3; pgrep -f '[n]f_res_boot_escape.sh' >/dev/null && echo NF_ESC_OK || echo NF_ESC_FAIL\n";
        String out = NfRoot.exec(cmd);
        NfResolution.log(c, "perm-escape-start sec=" + sec + " out=" + trim(out));
    }

    /** 等待早启脚本完成本次开机的安全复位（按 boot_id 匹配，避免误认上次残留文件）。 */
    static boolean waitBootReset(Context c, int timeoutMs, String bootId) {
        long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            String done = NfRoot.exec("cat " + DONE_FILE + " 2>/dev/null");
            if (done != null && !done.startsWith("ERR")
                    && (bootId == null || bootId.isEmpty() ? !done.trim().isEmpty() : done.contains(bootId))) {
                return true;
            }
            try { Thread.sleep(400L); } catch (Throwable ignored) {}
        }
        return false;
    }

    private static String safeToken(String v) {
        if (v == null) return "";
        return v.replaceAll("[^0-9A-Za-zx;-]", "");
    }

    private static void installBootScript(Context c) {
        // 早启脚本：本次会话标记或永久生效标记存在时，先强制复位默认，保证每次开机都从安全默认启动；
        // 永久生效由 App 在收到 BOOT_COMPLETED 且确认本脚本已完成复位后再重下发并校验。
        // 平时无标记时立即退出，不干扰系统/其它工具的显示设置。
        String cmd = "mkdir -p /data/adb/service.d 2>/dev/null\n"
                + "cat > " + BOOT_SCRIPT_FILE + " <<'NF_BOOT_EOF'\n"
                + BOOT_SCRIPT + "\nNF_BOOT_EOF\n"
                + "chmod 755 " + BOOT_SCRIPT_FILE + " 2>/dev/null\n"
                + "[ -x " + BOOT_SCRIPT_FILE + " ] && echo NF_BOOT_OK || echo NF_BOOT_FAIL\n";
        String out = NfRoot.exec(cmd);
        NfResolution.log(c, "install-boot-script ok=" + (out != null && out.contains("NF_BOOT_OK"))
                + " out=" + trim(out));
    }

    private static String trim(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 240 ? s.substring(0, 240) : s;
    }

    private static final String BOOT_SCRIPT = ""
            + "#!/system/bin/sh\n"
            + "MARK=/data/local/tmp/nf_res_session\n"
            + "PERM=/data/local/tmp/nf_res_perm\n"
            + "DONE=/data/local/tmp/nf_res_boot_done\n"
            + "LOG=/data/local/tmp/nf_res_guard.log\n"
            + "[ -f \"$MARK\" ] || [ -f \"$PERM\" ] || exit 0\n"
            + "(\n"
            + "  i=0\n"
            + "  while [ \"$i\" -lt 45 ]; do\n"
            + "    s=$(wm size 2>/dev/null)\n"
            + "    case \"$s\" in *\"Physical size\"*) break ;; esac\n"
            + "    i=$((i + 1))\n"
            + "    sleep 1\n"
            + "  done\n"
            + "  echo \"$(date '+%Y-%m-%d %H:%M:%S') [boot] reset-start marker=$(cat \"$MARK\" 2>/dev/null) perm=$([ -f \"$PERM\" ] && echo yes || echo no)\" >> \"$LOG\"\n"
            + "  ok=0\n"
            + "  i=0\n"
            + "  while [ \"$i\" -lt 4 ]; do\n"
            + "    wm size reset >/dev/null 2>&1\n"
            + "    wm density reset >/dev/null 2>&1\n"
            + "    sleep 1\n"
            + "    sz=$(wm size 2>/dev/null)\n"
            + "    dn=$(wm density 2>/dev/null)\n"
            + "    if [ -n \"$sz\" ] && ! echo \"$sz\" | grep -q 'Override size' && ! echo \"$dn\" | grep -q 'Override density'; then\n"
            + "      ok=1\n"
            + "      break\n"
            + "    fi\n"
            + "    i=$((i + 1))\n"
            + "  done\n"
            + "  if [ \"$ok\" -eq 1 ]; then\n"
            + "    rm -f \"$MARK\"\n"
            + "    echo \"$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) $(date +%s)\" > \"$DONE\"\n"
            + "  fi\n"
            + "  echo \"$(date '+%Y-%m-%d %H:%M:%S') [boot] reset-done ok=$ok size=$(echo \"$sz\" | tr '\\n' ' ') density=$(echo \"$dn\" | tr '\\n' ' ')\" >> \"$LOG\"\n"
            + ") >/dev/null 2>&1 &\n";

    private static final String ESCAPE_SCRIPT = ""
            + "#!/system/bin/sh\n"
            + "DUR=\"$1\"\n"
            + "PKG=\"$2\"\n"
            + "PERM=\"" + PERM_FILE + "\"\n"
            + "LOG=\"" + LOG_FILE + "\"\n"
            + "FIFO=\"/data/local/tmp/nf_res_esc.$$\"\n"
            + "TRIG=\"/data/local/tmp/nf_res_esc_trig.$$\"\n"
            + "log() { echo \"$(date '+%Y-%m-%d %H:%M:%S') [boot-escape $$] $*\" >> \"$LOG\" 2>/dev/null; }\n"
            + "GE=\n"
            + "KR=\n"
            + "cleanup_only() { kill \"$GE\" \"$KR\" 2>/dev/null; rm -f \"$FIFO\" \"$TRIG\"; }\n"
            + "do_reset() {\n"
            + "  trap - TERM INT\n"
            + "  cleanup_only\n"
            + "  ok=0; i=0\n"
            + "  while [ \"$i\" -lt 4 ]; do\n"
            + "    wm size reset >/dev/null 2>&1\n"
            + "    wm density reset >/dev/null 2>&1\n"
            + "    sleep 1\n"
            + "    sz=$(wm size 2>/dev/null); dn=$(wm density 2>/dev/null)\n"
            + "    if [ -n \"$sz\" ] && ! echo \"$sz\" | grep -q 'Override size' && ! echo \"$dn\" | grep -q 'Override density'; then ok=1; break; fi\n"
            + "    i=$((i + 1))\n"
            + "  done\n"
            + "  [ \"$ok\" -eq 1 ] && rm -f \"$PERM\"\n"
            + "  log \"reset-done ok=$ok size=$(echo \"$sz\" | tr '\\n' ' ') density=$(echo \"$dn\" | tr '\\n' ' ')\"\n"
            + "  am broadcast -a " + RESET_ACTION + " --es reason boot-escape --es ok \"$ok\" "
            + "-n " + "cn.paperfly.workbench.nf/cn.paperfly.workbench.NfVolResetReceiver --user 0 "
            + ">/dev/null 2>&1\n"
            + "  exit 0\n"
            + "}\n"
            + "trap '' HUP\n"
            + "trap 'cleanup_only; exit 0' TERM INT\n"
            + "rm -f \"$FIFO\" \"$TRIG\"\n"
            + "mkfifo \"$FIFO\" 2>/dev/null || exit 0\n"
            + "getevent -l > \"$FIFO\" 2>/dev/null &\n"
            + "GE=$!\n"
            + "(\n"
            + "  while IFS= read -r line; do\n"
            + "    case \"$line\" in\n"
            + "      *KEY_VOLUMEDOWN*DOWN*) echo boot-escape > \"$TRIG\"; break ;;\n"
            + "    esac\n"
            + "  done < \"$FIFO\"\n"
            + ") &\n"
            + "KR=$!\n"
            + "START=$(date +%s); END=$((START + DUR))\n"
            + "log \"start dur=$DUR\"\n"
            + "while :; do\n"
            + "  if [ -f \"$TRIG\" ]; then do_reset; fi\n"
            + "  [ \"$(date +%s)\" -ge \"$END\" ] && { log window-expire; cleanup_only; exit 0; }\n"
            + "  sleep 1\n"
            + "done\n";

    private static final String GUARD_SCRIPT = ""
            + "#!/system/bin/sh\n"
            + "PEND=\"$1\"\n"
            + "WIN=\"$2\"\n"
            + "PKG=\"$3\"\n"
            + "MARK=\"" + MARKER + "\"\n"
            + "PERM=\"" + PERM_FILE + "\"\n"
            + "PIDF=\"" + PID_FILE + "\"\n"
            + "LOG=\"" + LOG_FILE + "\"\n"
            + "FIFO=\"/data/local/tmp/nf_res_ev.$$\"\n"
            + "TRIG=\"/data/local/tmp/nf_res_trig.$$\"\n"
            + "log() { echo \"$(date '+%Y-%m-%d %H:%M:%S') [guard $$] $*\" >> \"$LOG\" 2>/dev/null; }\n"
            + "GE=\n"
            + "KR=\n"
            + "cleanup_only() {\n"
            + "  kill \"$GE\" \"$KR\" 2>/dev/null\n"
            + "  rm -f \"$FIFO\" \"$TRIG\"\n"
            + "  if [ \"$(cat \"$PIDF\" 2>/dev/null)\" = \"$$\" ]; then rm -f \"$PIDF\"; fi\n"
            + "}\n"
            + "do_reset() {\n"
            + "  reason=\"$1\"\n"
            + "  trap - TERM INT\n"
            + "  log \"trigger=$reason resetting default\"\n"
            + "  cleanup_only\n"
            + "  ok=0\n"
            + "  i=0\n"
            + "  while [ \"$i\" -lt 4 ]; do\n"
            + "    wm size reset >/dev/null 2>&1\n"
            + "    wm density reset >/dev/null 2>&1\n"
            + "    sleep 1\n"
            + "    sz=$(wm size 2>/dev/null)\n"
            + "    dn=$(wm density 2>/dev/null)\n"
            + "    if [ -n \"$sz\" ] && ! echo \"$sz\" | grep -q 'Override size' && ! echo \"$dn\" | grep -q 'Override density'; then\n"
            + "      ok=1\n"
            + "      break\n"
            + "    fi\n"
            + "    i=$((i + 1))\n"
            + "  done\n"
            + "  [ \"$ok\" -eq 1 ] && rm -f \"$MARK\"\n"
            + "  rm -f \"$PERM\"\n"
            + "  rm -f \"$PIDF\"\n"
            + "  log \"reset-done ok=$ok size=$(echo \"$sz\" | tr '\\n' ' ') density=$(echo \"$dn\" | tr '\\n' ' ')\"\n"
            + "  am broadcast -a " + RESET_ACTION + " --es reason \"$reason\" --es ok \"$ok\" "
            + "-n " + "cn.paperfly.workbench.nf/cn.paperfly.workbench.NfVolResetReceiver --user 0 "
            + ">/dev/null 2>&1\n"
            + "  exit 0\n"
            + "}\n"
            + "trap '' HUP\n"
            + "trap 'cleanup_only; exit 0' TERM INT\n"
            + "log \"start pend=$PEND win=$WIN pkg=$PKG\"\n"
            + "echo \"$$\" > \"$PIDF\"\n"
            + "echo \"$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) $(date +%s) $PKG\" > \"$MARK\"\n"
            + "rm -f \"$FIFO\" \"$TRIG\"\n"
            + "mkfifo \"$FIFO\" 2>/dev/null || { log fifo-fail; rm -f \"$MARK\"; exit 0; }\n"
            + "getevent -l > \"$FIFO\" 2>/dev/null &\n"
            + "GE=$!\n"
            + "(\n"
            + "  while IFS= read -r line; do\n"
            + "    case \"$line\" in\n"
            + "      *KEY_VOLUMEDOWN*DOWN*) echo key-vol-down > \"$TRIG\"; break ;;\n"
            + "      *KEY_VOLUMEUP*DOWN*) echo key-vol-up > \"$TRIG\"; break ;;\n"
            + "      *KEY_POWER*DOWN*) echo key-power > \"$TRIG\"; break ;;\n"
            + "    esac\n"
            + "  done < \"$FIFO\"\n"
            + ") &\n"
            + "KR=$!\n"
            + "START=$(date +%s)\n"
            + "END=$((START + WIN))\n"
            + "MISS=0\n"
            + "TICK=0\n"
            + "SEEN_ON=0\n"
            + "PEND_S=$((PEND / 1000))\n"
            + "while :; do\n"
            + "  NOW=$(date +%s)\n"
            + "  if [ -f \"$TRIG\" ]; then do_reset \"$(cat \"$TRIG\")\"; fi\n"
            + "  if [ \"$PEND_S\" -gt 0 ] && [ \"$NOW\" -ge \"$PEND_S\" ]; then do_reset pending-timeout; fi\n"
            + "  if [ \"$NOW\" -ge \"$END\" ]; then log window-expire keep-marker; cleanup_only; exit 0; fi\n"
            + "  if ! pidof \"$PKG\" >/dev/null 2>&1; then\n"
            + "    MISS=$((MISS + 1))\n"
            + "    if [ \"$MISS\" -ge 3 ]; then do_reset app-gone; fi\n"
            + "  else\n"
            + "    MISS=0\n"
            + "  fi\n"
            + "  TICK=$((TICK + 1))\n"
            + "  if [ $((TICK % 2)) -eq 0 ]; then\n"
            + "    pm=$(dumpsys SurfaceFlinger 2>/dev/null | grep -m1 'powerMode=' | tr -d '\\r')\n"
            + "    case \"$pm\" in\n"
            + "      *powerMode=On*|*powerMode=ON*) SEEN_ON=1 ;;\n"
            + "      \"\") : ;;\n"
            + "      *) [ \"$SEEN_ON\" -eq 1 ] && do_reset \"display-off($pm)\" ;;\n"
            + "    esac\n"
            + "  fi\n"
            + "  sleep 1\n"
            + "done\n";
}