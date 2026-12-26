package cn.paperfly.workbench;

import android.content.Context;
import android.os.PowerManager;

/**
 * 「自动保持」运行期守护：由 NfKeepService 低频调用，只在需要时恢复被系统/其它应用改掉的状态。
 * 亮屏时检查悬浮球、分辨率/方向；挂机策略与帧数限制做静态的“服务/守护是否在跑”检查，不额外轮询 root。
 */
final class NfAutoKeep {
    /** 守护检查间隔：60 秒；息屏时暂停，亮屏立即检查一次。 */
    static final long CHECK_INTERVAL_MS = 60_000L;

    private NfAutoKeep() {}

    /** 是否有开启了自动保持且当前实际生效的项目（没配分辨率/方向时不会为一个空目标常驻）。 */
    static boolean needed(Context c) {
        if (NfScreenStrategy.bootFloating(c) && NfPowerOverlayService.wanted(c)) return true;
        if (NfScreenStrategy.bootOrientation(c) && NfScreenStrategy.hasOrientationTarget(c)) return true;
        if (NfScreenStrategy.bootHang(c) && NfScreenStrategy.enabled(c)) return true;
        if (NfScreenStrategy.bootFps(c) && NfScreenStrategy.fpsLimitEnabled(c)) return true;
        if (NfScreenStrategy.bootPower(c) && NfScreenStrategy.powerSaveOn(c)) return true;
        return false;
    }

    static void enforce(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        boolean interactive = pm == null || pm.isInteractive();
        if (interactive) {
            if (NfScreenStrategy.bootFloating(c) && NfPowerOverlayService.wanted(c)
                    && !NfPowerOverlayService.isActive()) {
                NfPowerOverlayService.sync(c);
            }
            if (NfScreenStrategy.bootOrientation(c)) {
                NfResolution.ensureApplied(c);
                NfScreenStrategy.enforceOrientation(c);
            }
        }
        if (NfScreenStrategy.bootHang(c) && NfScreenStrategy.enabled(c) && !NfHangService.isRunning()) {
            NfHangService.start(c);
        }
        if (NfScreenStrategy.bootFps(c) && NfScreenStrategy.fpsLimitEnabled(c)) {
            NfFpsLimit.ensure(c);
        }
        if (NfScreenStrategy.bootPower(c) && NfScreenStrategy.powerSaveOn(c)) {
            NfPowerSave.ensure(c);
        }
        if (NfScreenStrategy.hasPendingRestore(c)) {
            NfScreenStrategy.restoreHangSettings(c);
        }
    }
}