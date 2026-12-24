package cn.paperfly.workbench;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Debug;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 应用外功耗胶囊点开后的主面板：内容对齐应用内「内存与功耗」那一套
 * （N: 屏幕策略 / N: 常驻功耗浮标 / N: 全局自启动 + 实时功耗、系统内存）。
 * 应用内、外共用 NfScreenStrategy 偏好，状态实时同步；子页仍复用 NfPowerMenu 的设置页。
 */
final class NfOutsidePowerPanel {
    interface Host {
        Context context();
        void toast(String message);
        void openSettings();
        void openAutoStart();
        void openStrategy();
        void onOverlayStateChanged();
    }

    private interface SplitToggle { void onToggle(boolean checked, Switch sw); }

    final WorkbenchDialog dialog;
    private final Host host;
    private final Context context;
    private final LinearLayout powerRows;
    private final LinearLayout memoryRows;

    private NfOutsidePowerPanel(Context context, Host host) {
        this.context = context;
        this.host = host;
        this.dialog = WorkbenchDialog.overlay(context, "内存与功耗", "功耗每 2 秒 · 内存每 15 秒更新", 480);
        this.powerRows = WorkbenchUi.column(context);
        this.memoryRows = WorkbenchUi.column(context);
        dialog.body.addView(powerRows);

        final boolean[] syncing = {false};
        View strategyRow = splitRow("N: 屏幕策略", "打开以应用挂机策略", NfScreenStrategy.enabled(context),
                host::openStrategy, (checked, sw) -> {
                    if (syncing[0]) return;
                    String mode = NfScreenStrategy.mode(context);
                    if (checked && NfScreenStrategy.A.equals(mode) && !Settings.canDrawOverlays(context)) {
                        syncing[0] = true;
                        try { sw.setChecked(false); } finally { syncing[0] = false; }
                        host.toast("A 黑幕假息屏需要悬浮窗权限，请先在应用内授权");
                        return;
                    }
                    NfScreenStrategy.setEnabled(context, checked);
                    host.toast(checked ? "已开启屏幕策略：" + NfScreenStrategy.modeLabel(mode) : "已关闭屏幕策略");
                });
        dialog.body.addView(strategyRow);

        View overlayRow = splitRow("N: 常驻功耗浮标", "长按浮标清理内存", NfScreenStrategy.powerOverlayOn(context),
                host::openSettings, (checked, sw) -> {
                    NfScreenStrategy.setPowerOverlayOn(context, checked);
                    host.onOverlayStateChanged();
                    host.toast(checked ? "已开启功耗浮标" : "已关闭功耗浮标");
                });
        dialog.body.addView(overlayRow);

        View bootRow = splitRow("N: 全局自启动", null, NfScreenStrategy.allAutoStart(context),
                host::openAutoStart, (checked, sw) -> {
                    NfScreenStrategy.setAllAutoStart(context, checked);
                    host.toast(checked ? "已开启全局自启动（三项全开）" : "已关闭全局自启动（三项全关）");
                });
        dialog.body.addView(bootRow);

        dialog.divider();
        dialog.body.addView(memoryRows);
        dialog.divider();
        TextView note = WorkbenchUi.text(context,
                "功耗为整机电池端估算（含屏幕与系统）；应用外仅统计系统内存与悬浮球服务本身，应用内会额外显示工作台与各应用。",
                12, WorkbenchUi.MUTED);
        note.setPadding(dp(12), 0, dp(12), dp(8));
        dialog.body.addView(note);
        dialog.action("完成", false, dialog::dismiss);
    }

    static NfOutsidePowerPanel create(Context context, Host host) {
        return new NfOutsidePowerPanel(context, host);
    }

    void refreshPower(PowerMonitorPolicy.Snapshot snap) {
        powerRows.removeAllViews();
        addMetricRow(powerRows, "实时整机功耗", PowerMonitorPolicy.detailPowerValue(snap),
                snap != null && snap.powerState == PowerMonitorPolicy.PowerState.CHARGING
                        ? PowerOverlayView.COLOR_CHARGING : WorkbenchUi.ACCENT);
        addMetricRow(powerRows, "电池温度", PowerMonitorPolicy.detailTemperatureValue(snap),
                PowerOverlayView.textColorFor(snap));
        if (snap != null && snap.hasCurrentAndVoltage()) {
            addMetricRow(powerRows, "电流 / 电压", PowerMonitorPolicy.detailElectricalValue(snap), WorkbenchUi.MUTED);
        }
    }

    void refreshMemory() {
        memoryRows.removeAllViews();
        long availableKb = -1, totalKb = -1, selfKb = -1;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(info);
                availableKb = info.availMem / 1024L;
                totalKb = info.totalMem / 1024L;
            }
        } catch (Throwable ignored) {}
        try {
            Debug.MemoryInfo info = new Debug.MemoryInfo();
            Debug.getMemoryInfo(info);
            selfKb = info.getTotalPss();
        } catch (Throwable ignored) {}
        addMetricRow(memoryRows, "系统可用 / 总内存",
                availableKb >= 0 && totalKb > 0 ? memorySize(availableKb) + " / " + memorySize(totalKb) : "暂不可用",
                WorkbenchUi.ACCENT);
        addMetricRow(memoryRows, "功耗悬浮球服务", selfKb >= 0 ? memorySize(selfKb) : "暂不可用", WorkbenchUi.ACCENT);
    }

    private View splitRow(String label, String detail, boolean checked, Runnable onMenu, SplitToggle onToggle) {
        Context c = context;
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        LinearLayout left = new LinearLayout(c);
        left.setGravity(Gravity.CENTER_VERTICAL);
        left.setPadding(dp(14), dp(12), dp(8), dp(12));
        left.setBackground(WorkbenchUi.touch(c, 0, 14));
        LinearLayout words = WorkbenchUi.column(c);
        TextView title = WorkbenchUi.text(c, label, 15, WorkbenchUi.INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        words.addView(title);
        if (detail != null && !detail.isEmpty()) {
            TextView subtitle = WorkbenchUi.text(c, detail, 12, WorkbenchUi.MUTED);
            subtitle.setPadding(0, dp(4), 0, 0);
            subtitle.setMaxLines(2);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            words.addView(subtitle);
        }
        left.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        left.addView(WorkbenchUi.icon(c, WorkbenchIcon.Kind.NEXT, WorkbenchUi.MUTED),
                new LinearLayout.LayoutParams(dp(16), dp(16)));
        left.setOnClickListener(v -> {
            if (onMenu != null) onMenu.run();
        });
        row.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        View line = new View(c);
        line.setBackgroundColor(WorkbenchUi.LINE);
        row.addView(line, new LinearLayout.LayoutParams(dp(1), dp(38)));
        LinearLayout right = new LinearLayout(c);
        right.setGravity(Gravity.CENTER);
        right.setPadding(dp(10), dp(8), dp(12), dp(8));
        right.setBackground(WorkbenchUi.touch(c, 0, 14));
        Switch sw = new Switch(c);
        sw.setShowText(false);
        sw.setContentDescription(label);
        sw.setChecked(checked);
        WorkbenchUi.styleSwitch(sw);
        right.addView(sw);
        sw.setOnCheckedChangeListener((b, isChecked) -> onToggle.onToggle(isChecked, sw));
        right.setOnClickListener(v -> {
            if (sw.isEnabled()) sw.setChecked(!sw.isChecked());
        });
        row.addView(right, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    private void addMetricRow(LinearLayout container, String name, String value, int valueColor) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(14), dp(12), dp(14));
        TextView label = WorkbenchUi.text(context, name, 14, WorkbenchUi.INK);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        TextView amount = WorkbenchUi.text(context, value, 14, valueColor);
        amount.setFontFeatureSettings("tnum");
        amount.setPadding(dp(12), 0, 0, 0);
        row.addView(amount);
        container.addView(row);
    }

    private static String memorySize(long kb) {
        if (kb < 0) return "暂不可用";
        if (kb < 1024) return kb + " KB";
        double mb = kb / 1024d;
        if (mb < 1024) return String.format(java.util.Locale.US, "%.1f MB", mb);
        return String.format(java.util.Locale.US, "%.2f GB", mb / 1024d);
    }

    private int dp(float value) {
        return WorkbenchUi.dp(context, value);
    }
}