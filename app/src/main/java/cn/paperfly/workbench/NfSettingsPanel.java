package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Switch;
import android.widget.Toast;

/** 帮助与设置里的「N: NF设置」：Escrcpy 键盘兼容、三导航栏常驻、横竖屏无障碍优化。 */
final class NfSettingsPanel {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private NfSettingsPanel() {}

    static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context app = activity.getApplicationContext();
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "N: NF设置",
                "系统级兼容性与显示增强（需要 Root）", 420);

        final Switch[] swUhid = new Switch[1], swNav = new Switch[1], swOrient = new Switch[1];
        final boolean[] busyUhid = {false}, busyNav = {false}, busyOrient = {false};

        swUhid[0] = dialog.switchRowLive(WorkbenchIcon.Kind.KEYBOARD, "Escrcpy 键盘兼容性修复",
                "写入 scrcpy.idc，把 UHID 键盘识别为外接键盘；修改后需重连 Escrcpy", false,
                (checked, toggle) -> {
                    if (busyUhid[0]) {
                        toggle.setChecked(!checked);
                        return;
                    }
                    busyUhid[0] = true;
                    toggle.setEnabled(false);
                    new Thread(() -> {
                        String err = NfRoot.setUhidCompat(checked);
                        MAIN.post(() -> {
                            busyUhid[0] = false;
                            toggle.setEnabled(true);
                            if (!err.isEmpty()) {
                                toggle.setChecked(!checked);
                                toast(app, "设置失败：" + firstLine(err));
                            } else {
                                toast(app, checked ? "已开启，重连 Escrcpy 后生效" : "已关闭，重连 Escrcpy 后恢复");
                            }
                        });
                    }, "nf-uhid").start();
                });

        swNav[0] = dialog.switchRowLive(WorkbenchIcon.Kind.SIDEBAR, "三导航栏常驻",
                "通过系统设置常显三导航键；关闭后恢复系统默认行为", false,
                (checked, toggle) -> {
                    if (busyNav[0]) {
                        toggle.setChecked(!checked);
                        return;
                    }
                    busyNav[0] = true;
                    toggle.setEnabled(false);
                    new Thread(() -> {
                        boolean ok = NfRoot.setNavBarForceVisible(checked);
                        MAIN.post(() -> {
                            busyNav[0] = false;
                            toggle.setEnabled(true);
                            if (!ok) {
                                toggle.setChecked(!checked);
                                toast(app, "设置失败，请确认已授予 Root");
                            } else {
                                toast(app, checked ? "已开启三导航栏常驻" : "已恢复系统导航栏显示");
                            }
                        });
                    }, "nf-navbar").start();
                });

        swOrient[0] = dialog.switchRowLive(WorkbenchIcon.Kind.PHYSICAL_SCREEN, "强制横竖屏无障碍优化",
                "用无障碍锚点强制方向，兼容固定方向应用；关闭后改回系统方向锁", false,
                (checked, toggle) -> {
                    if (busyOrient[0]) {
                        toggle.setChecked(!checked);
                        return;
                    }
                    busyOrient[0] = true;
                    toggle.setEnabled(false);
                    new Thread(() -> {
                        boolean ok = NfScreenStrategy.setA11yOrient(app, checked);
                        MAIN.post(() -> {
                            busyOrient[0] = false;
                            toggle.setEnabled(true);
                            if (!ok) {
                                toggle.setChecked(!checked);
                                toast(app, "开启失败：无法连接无障碍服务（需要 Root）");
                            } else {
                                toast(app, checked ? "已开启无障碍方向优化" : "已关闭，恢复系统方向锁");
                            }
                        });
                    }, "nf-a11y-orient").start();
                });

        swOrient[0].setChecked(NfScreenStrategy.a11yOrient(app));
        dialog.action("完成", false, dialog::dismiss);
        dialog.show();

        // 文件/系统设置状态以设备真实值为准，后台读回来再刷新开关。
        new Thread(() -> {
            boolean uhid = NfRoot.uhidCompatEnabled();
            boolean nav = NfRoot.navBarForceVisible();
            boolean a11y = NfScreenStrategy.a11yOrient(app) && NfOrientService.isEnabledInSettings(app);
            MAIN.post(() -> {
                if (!busyUhid[0]) swUhid[0].setChecked(uhid);
                if (!busyNav[0]) swNav[0].setChecked(nav);
                if (!busyOrient[0]) swOrient[0].setChecked(a11y);
            });
        }, "nf-settings-read").start();
    }

    private static String firstLine(String value) {
        if (value == null) return "";
        int cut = value.indexOf('\n');
        return (cut >= 0 ? value.substring(0, cut) : value).trim();
    }

    private static void toast(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    }
}