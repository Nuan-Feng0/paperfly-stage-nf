package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.provider.Settings;
import android.widget.Switch;

/**
 * 「功耗浮标设置」菜单内容：应用内 WorkbenchDialog 与应用外悬浮窗共用同一套构建逻辑，
 * 状态统一落在 NfScreenStrategy 偏好里，两边操作即时互通。
 */
final class NfPowerMenu {
    interface Host {
        Context context();
        void toast(String message);
        void requestOverlayPermission(Switch toggle);
        void onPowerOverlayChanged(boolean enabled);
        void onOverlayOutsideChanged(boolean enabled);
        void onOverlayHeightChanged(int heightDp);
    }

    private NfPowerMenu() {}

    static WorkbenchDialog createInApp(Activity activity, Host host) {
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "功耗浮标设置", "常驻浮标、应用外显示与高度", 400);
        populate(dialog, host);
        return dialog;
    }

    static WorkbenchDialog createOutside(Context context, Host host) {
        WorkbenchDialog dialog = WorkbenchDialog.overlay(context, "功耗浮标设置", "常驻浮标、应用外显示与高度", 400);
        populate(dialog, host);
        return dialog;
    }

    private static void populate(WorkbenchDialog dialog, Host host) {
        final Context c = host.context();
        dialog.switchRowLive(WorkbenchIcon.Kind.LIVE, "常驻功耗浮标",
                "在工作台角落悬浮显示功耗与温度，支持拖动（拨动即时生效）",
                NfScreenStrategy.powerOverlayOn(c), (checked, toggle) -> {
                    NfScreenStrategy.setPowerOverlayOn(c, checked);
                    host.onPowerOverlayChanged(checked);
                    host.toast(checked ? "已开启功耗浮标" : "已关闭功耗浮标");
                });
        dialog.switchRowLive(WorkbenchIcon.Kind.PHYSICAL_SCREEN, "在工作台外显示浮标",
                "显示在其他应用上方（需悬浮窗权限，会增加耗电）",
                NfScreenStrategy.overlayOutside(c), (checked, toggle) -> {
                    if (checked && !Settings.canDrawOverlays(c)) {
                        toggle.setChecked(false);
                        host.requestOverlayPermission(toggle);
                        return;
                    }
                    NfScreenStrategy.setOverlayOutside(c, checked);
                    host.onOverlayOutsideChanged(checked);
                    host.toast(checked ? "已开启应用外悬浮球（需打开常驻功耗浮标）" : "已关闭应用外悬浮球");
                });
        WorkbenchUi.slider(c, dialog.body, "浮标高度",
                NfScreenStrategy.overlayHeightDp(c),
                NfScreenStrategy.MIN_OVERLAY_HEIGHT_DP,
                NfScreenStrategy.MAX_OVERLAY_HEIGHT_DP, "dp", value -> {
                    NfScreenStrategy.setOverlayHeightDp(c, value);
                    host.onOverlayHeightChanged(value);
                });
        dialog.action("完成", false, dialog::dismiss);
    }
}