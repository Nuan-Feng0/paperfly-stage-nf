package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「省电模式」二级面板：选择省电档位（关/轻度/均衡/极致）+ CPU/GPU/总线/boost/Scene 开关，
 * 修改后立即通过 NfPowerSave 下发并显示回读状态。
 */
final class NfPowerSavePanel {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int WIDTH = 420;
    private static java.lang.ref.WeakReference<WorkbenchDialog> panelDialog;
    private static java.lang.ref.WeakReference<NfPowerSavePanel> panelRef;
    private static java.lang.ref.WeakReference<Activity> panelHost;

    private final Context context;
    private final Activity activity;
    private final boolean overlay;
    private final WorkbenchDialog dialog;
    private final TextView levelState, levelDesc, capSummary, statusView;
    private final LevelChoices choices;
    private Runnable exitCallback;

    private NfPowerSavePanel(Context context, boolean overlay) {
        this.context = context;
        this.activity = context instanceof Activity ? (Activity) context : null;
        this.overlay = overlay || this.activity == null;
        this.dialog = this.overlay
                ? WorkbenchDialog.overlay(context, "省电模式", "CPU / GPU / 内存总线限频组合 · 立即生效", WIDTH)
                : new WorkbenchDialog(this.activity, "省电模式", "CPU / GPU / 内存总线限频组合 · 立即生效", WIDTH);
        LinearLayout body = dialog.body;

        LinearLayout card = WorkbenchUi.column(context);
        card.setBackground(WorkbenchUi.groupCard(context, 14));
        card.setPadding(dp(9), dp(8), dp(9), dp(8));

        LinearLayout head = new LinearLayout(context);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(3), 0, dp(3), 0);
        TextView title = WorkbenchUi.text(context, "省电档位", 13, WorkbenchUi.INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        levelState = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
        levelState.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        head.addView(levelState, new LinearLayout.LayoutParams(-2, -2));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        levelDesc = WorkbenchUi.text(context, "读取中…", 10, WorkbenchUi.MUTED);
        levelDesc.setLineSpacing(dp(2), 1f);
        levelDesc.setPadding(dp(3), dp(3), dp(3), dp(1));
        levelDesc.setMinHeight(dp(26));
        card.addView(levelDesc, new LinearLayout.LayoutParams(-1, -2));

        int init = NfScreenStrategy.powerSaveOn(context) ? NfScreenStrategy.powerSaveLevel(context) : 0;
        choices = new LevelChoices(context, init, this::pickLevel);
        choices.setContentDescription("省电档位");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.setMargins(dp(2), dp(6), dp(2), dp(4));
        card.addView(choices, clp);

        capSummary = WorkbenchUi.text(context, "能力探测中…", 9, WorkbenchUi.MUTED);
        capSummary.setLineSpacing(dp(1), 1f);
        capSummary.setPadding(dp(3), dp(4), dp(3), 0);
        card.addView(capSummary, new LinearLayout.LayoutParams(-1, -2));

        statusView = WorkbenchUi.text(context, "状态读取中…", 9, WorkbenchUi.MUTED);
        statusView.setLineSpacing(dp(1), 1f);
        statusView.setPadding(dp(3), dp(4), dp(3), 0);
        card.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 0, 0, dp(4));
        body.addView(card, lp);

        dialog.switchRowLive(WorkbenchIcon.Kind.FPS, "限制 CPU 最高频率", null,
                NfScreenStrategy.powerSaveCpu(context), (checked, sw) -> {
                    NfScreenStrategy.setPowerSaveFlag(context, "power_save_cpu", checked);
                    refreshSoon();
                });
        dialog.switchRowLive(WorkbenchIcon.Kind.LIVE, "限制 GPU 最高频率", null,
                NfScreenStrategy.powerSaveGpu(context), (checked, sw) -> {
                    NfScreenStrategy.setPowerSaveFlag(context, "power_save_gpu", checked);
                    refreshSoon();
                });
        dialog.switchRowLive(WorkbenchIcon.Kind.PHYSICAL_SCREEN, "限制内存总线频率", "没有可调总线节点时此项无效",
                NfScreenStrategy.powerSaveBus(context), (checked, sw) -> {
                    NfScreenStrategy.setPowerSaveFlag(context, "power_save_bus", checked);
                    refreshSoon();
                });
        dialog.switchRowLive(WorkbenchIcon.Kind.SHORTCUT, "关闭输入 boost", "部分机型支持",
                NfScreenStrategy.powerSaveBoost(context), (checked, sw) -> {
                    NfScreenStrategy.setPowerSaveFlag(context, "power_save_boost", checked);
                    refreshSoon();
                });
        dialog.switchRowLive(WorkbenchIcon.Kind.LIVE, "暂停 Scene 动态调频", "检测到 scene-daemon 会覆盖 CPU 上限；关闭省电模式时恢复",
                NfScreenStrategy.powerSaveScenePause(context), (checked, sw) -> {
                    NfScreenStrategy.setPowerSaveFlag(context, "power_save_scene_pause", checked);
                    refreshSoon();
                });

        TextView note = WorkbenchUi.text(context,
                "开启后先保存原频率快照，关闭或开机还原时恢复；自动保持开启时由守护定期复检并恢复被改掉的上限。",
                9, WorkbenchUi.MUTED);
        note.setLineSpacing(dp(1), 1f);
        note.setPadding(dp(5), dp(4), dp(5), dp(2));
        body.addView(note, new LinearLayout.LayoutParams(-1, -2));

        dialog.action("完成", false, dialog::dismiss);
        dialog.setOnDismissListener(d -> {
            Runnable exit = exitCallback;
            exitCallback = null;
            if (exit != null) MAIN.post(exit);
        });
        updateHeader();
        refreshAsync();
    }

    static boolean isShowing() {
        WorkbenchDialog d = panelDialog == null ? null : panelDialog.get();
        try { return d != null && d.isShowing(); } catch (Throwable t) { return false; }
    }

    static void show(Activity activity, Runnable onExit) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        NfPowerSavePanel old = panelRef == null ? null : panelRef.get();
        Activity host = panelHost == null ? null : panelHost.get();
        if (existing != null && existing.isShowing()) {
            if (host == activity) return;
            if (old != null) old.exitCallback = null;
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        NfPowerSavePanel panel = new NfPowerSavePanel(activity, false);
        panel.exitCallback = onExit;
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelRef = new java.lang.ref.WeakReference<>(panel);
        panelHost = new java.lang.ref.WeakReference<>(activity);
        panel.dialog.show();
    }

    static void showOverlay(Context context, java.util.function.Consumer<WorkbenchDialog> presenter, Runnable onExit) {
        if (context == null) return;
        Context ui = context instanceof Activity ? context.getApplicationContext() : context;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        NfPowerSavePanel old = panelRef == null ? null : panelRef.get();
        if (existing != null && existing.isShowing()) {
            if (old != null) old.exitCallback = null;
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        NfPowerSavePanel panel = new NfPowerSavePanel(ui, true);
        panel.exitCallback = onExit;
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelRef = new java.lang.ref.WeakReference<>(panel);
        panelHost = null;
        if (presenter != null) {
            presenter.accept(panel.dialog);
            if (!panel.dialog.isShowing()) {
                try { panel.dialog.show(); } catch (Throwable ignored) {}
            }
        } else {
            panel.dialog.show();
        }
    }

    private void pickLevel(int idx) {
        if (idx <= 0) NfScreenStrategy.setPowerSaveLevel(context, 0);
        else NfScreenStrategy.setPowerSaveLevel(context, idx);
        updateHeader();
        refreshSoon();
    }

    private void refreshSoon() {
        refreshAsync();
        MAIN.postDelayed(this::refreshAsync, 1500);
    }

    private void updateHeader() {
        boolean on = NfScreenStrategy.powerSaveOn(context);
        int lv = on ? NfScreenStrategy.powerSaveLevel(context) : 0;
        choices.setSelected(lv);
        levelState.setText(lv == 0 ? "未开启" : (NfPowerSave.LEVEL_NAMES[lv] + "档"));
    }

    private void refreshAsync() {
        final int lv = NfScreenStrategy.powerSaveOn(context) ? NfScreenStrategy.powerSaveLevel(context) : NfPowerSave.BALANCED;
        new Thread(() -> {
            final String cap = NfPowerSave.capability(context);
            final String desc = NfPowerSave.describe(context, lv);
            final String st = NfPowerSave.statusNow(context);
            final boolean on = NfScreenStrategy.powerSaveOn(context);
            MAIN.post(() -> {
                if (!alive()) return;
                capSummary.setText(cap);
                levelDesc.setText(on ? desc : "未开启 · 选择档位后立即生效");
                statusView.setText(st);
            });
        }, "nf-power-panel").start();
    }

    private boolean alive() {
        if (overlay) {
            try { return dialog != null && dialog.isShowing(); } catch (Throwable t) { return false; }
        }
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private int dp(int v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }

    private final class LevelChoices extends LinearLayout {
        private final Button[] btns = new Button[4];
        private final java.util.function.IntConsumer onPick;
        private int selected;

        LevelChoices(Context c, int initial, java.util.function.IntConsumer onPick) {
            super(c);
            this.onPick = onPick;
            setOrientation(HORIZONTAL);
            setBackground(WorkbenchUi.field(c, 12));
            setPadding(dp(3), dp(3), dp(3), dp(3));
            String[] labels = {"关闭", "轻度", "均衡", "极致"};
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                Button b = new Button(c);
                b.setAllCaps(false);
                b.setText(labels[i]);
                b.setTextSize(11f);
                b.setIncludeFontPadding(false);
                b.setGravity(Gravity.CENTER);
                b.setPadding(dp(2), dp(2), dp(2), dp(2));
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setMinHeight(0);
                b.setMinimumHeight(0);
                b.setStateListAnimator(null);
                b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                b.setOnClickListener(v -> pick(idx));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1);
                if (i > 0) lp.leftMargin = dp(3);
                addView(b, lp);
                btns[i] = b;
            }
            setSelected(initial);
        }

        void pick(int idx) {
            if (idx < 0 || idx > 3) return;
            setSelected(idx);
            if (onPick != null) onPick.accept(idx);
        }

        void setSelected(int idx) {
            if (idx < 0 || idx > 3) idx = 0;
            selected = idx;
            for (int i = 0; i < 4; i++) {
                btns[i].setTextColor(i == idx ? WorkbenchUi.ON_ACCENT : WorkbenchUi.MUTED);
                btns[i].setBackground(i == idx
                        ? WorkbenchUi.touchBorder(context, WorkbenchUi.ACCENT, WorkbenchUi.ACCENT, 9)
                        : null);
            }
        }
    }
}