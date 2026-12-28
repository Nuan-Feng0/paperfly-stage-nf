package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** 帮助与设置里的「N: NF设置」：模块连接状态 + Escrcpy 键盘兼容、三导航栏常驻、横竖屏无障碍优化。 */
final class NfSettingsPanel {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private NfSettingsPanel() {}

    static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context app = activity.getApplicationContext();
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "N: NF设置",
                "系统级兼容性与显示增强（需要 Root）", 420);

        final TextView dot = new TextView(activity);
        final TextView name = WorkbenchUi.text(activity, "LSPosed / Xposed", 14, WorkbenchUi.INK);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setSingleLine(true);
        final TextView pill = WorkbenchUi.text(activity, "检测中…", 11, WorkbenchUi.MUTED_READABLE);
        pill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pill.setPadding(WorkbenchUi.dp(activity, 8), WorkbenchUi.dp(activity, 3),
                WorkbenchUi.dp(activity, 8), WorkbenchUi.dp(activity, 3));
        final TextView desc = WorkbenchUi.text(activity, "正在检查 LSPosed / Xposed 与 NF工作台扩展补丁…", 12, WorkbenchUi.MUTED_READABLE);
        desc.setLineSpacing(WorkbenchUi.dp(activity, 2), 1.08f);
        final TextView ver = WorkbenchUi.text(activity, "", 11, WorkbenchUi.MUTED_READABLE);
        ver.setLineSpacing(WorkbenchUi.dp(activity, 1.5f), 1.06f);

        LinearLayout card = WorkbenchUi.column(activity);
        card.setBackground(WorkbenchUi.groupCard(activity, 16));
        card.setPadding(WorkbenchUi.dp(activity, 12), WorkbenchUi.dp(activity, 11),
                WorkbenchUi.dp(activity, 12), WorkbenchUi.dp(activity, 10));
        card.setClickable(true);
        card.setFocusable(true);
        card.setContentDescription("重新检测模块连接状态");

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(WorkbenchUi.dp(activity, 9), WorkbenchUi.dp(activity, 9));
        dotLp.rightMargin = WorkbenchUi.dp(activity, 8);
        top.addView(dot, dotLp);
        top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(pill, new LinearLayout.LayoutParams(-2, -2));
        card.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(-1, -2);
        descLp.topMargin = WorkbenchUi.dp(activity, 7);
        card.addView(desc, descLp);
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(-1, -2);
        verLp.topMargin = WorkbenchUi.dp(activity, 2);
        card.addView(ver, verLp);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.setMargins(WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 4),
                WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 8));
        dialog.body.addView(card, cardLp);

        final Runnable[] load = new Runnable[1];
        load[0] = () -> new Thread(() -> {
            NfModuleStatus.Status st = NfModuleStatus.detect();
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                boolean on = st.ready();
                dot.setBackground(circle(on ? WorkbenchUi.SUCCESS : 0xff8a92a0));
                name.setText(st.displayName());
                pill.setText(st.pillText());
                pill.setTextColor(on ? WorkbenchUi.SUCCESS : WorkbenchUi.MUTED_READABLE);
                pill.setBackground(WorkbenchUi.shape(activity, on ? WorkbenchUi.STATUS_ON_BG : WorkbenchUi.STATUS_OFF_BG, 99));
                desc.setText(st.description());
                ver.setText(st.versionLine());
            });
        }, "nf-module-state").start();
        card.setOnClickListener(v -> {
            pill.setText("检测中…");
            desc.setText("正在检查 LSPosed / Xposed 与 NF工作台扩展补丁…");
            ver.setText("");
            load[0].run();
        });
        load[0].run();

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

    private static GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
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