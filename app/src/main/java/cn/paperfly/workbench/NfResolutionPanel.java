package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 「修改系统分辨率」二级面板：逻辑与布局沿用 NF 双开挂机的「分辨率与 DPI」，
 * 外观统一为工作台自带的 WorkbenchDialog / WorkbenchUi 风格。
 */
final class NfResolutionPanel {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int WIDTH = 420;
    private static long shownUntil;
    private static java.lang.ref.WeakReference<Activity> reopenTarget;
    private static java.lang.ref.WeakReference<android.app.Dialog> pendingDialog;
    private static long pendingDialogUntil;
    // 分辨率/密度下发后，Activity 的 Resources/窗口配置是异步更新的；新面板与确认框必须等配置真正落到目标值再创建，
    // 否则会按旧密度（如 586dpi）绘制在新尺寸（如 360×640）的屏幕上，导致「界面放大截断」。
    private static int configSeq;
    private static int appliedSeq = -1;
    private static int targetW, targetH, targetDpi;
    private static java.lang.ref.WeakReference<WorkbenchDialog> panelDialog;
    private static java.lang.ref.WeakReference<NfResolutionPanel> panelRef;
    private static java.lang.ref.WeakReference<Activity> panelHost;
    private static java.lang.ref.WeakReference<Activity> pendingHost;
    private Runnable exitCallback;

    private final Context context;
    private final Activity activity;
    private final boolean overlay;
    private final WorkbenchDialog dialog;
    private final EditText edW, edH, edDpi;
    private final CheckBox cbAuto, cbLand;
    private TextView tvRecommend;
    private final TextView curState, tvMin;
    private TextView policyState, policyDesc;
    private PolicyChoices policyChoices;
    private LinearLayout resCard, permanentCard;
    private ImageView resChevron;
    private TextView permanentTitle, permanentDetail;
    private Button permanentButton;
    private final EditText fpsGlobalInput;
    private final EditText fpsForegroundInput;
    private final TextView fpsError;
    private final TextView fpsStatus;
    private final Switch fpsSmartSwitch;
    private GradientDrawable fpsGlobalWrapBg;
    private GradientDrawable fpsForegroundWrapBg;
    private int savedFpsGlobal;
    private int savedFpsForeground;
    private boolean savedFpsSmart;
    private boolean syncingFps; // 程序回填 FPS 文本时抑制监听
    private Runnable fpsCommitTask;
    private final View[] cells = new View[NfResolution.N];
    private final TextView[] names = new TextView[NfResolution.N];
    private final TextView[] sizes = new TextView[NfResolution.N];
    private final TextView[] dpis = new TextView[NfResolution.N];

    private int minSide, minDpi = 24;
    private String minSideSrc = "rule";
    private int maxDpi = 1000;
    private double ratio;
    private int physW, physH, physDpi, physShort, physLong;
    private boolean dpiAuto = true, filled, applying, checking, probing;
    private int syncDepth;
    private boolean resOpen;
    private String resStateText = "读取中…";

    static boolean isShowing() {
        WorkbenchDialog d = panelDialog == null ? null : panelDialog.get();
        return d != null && d.isShowing();
    }

    /** 当前显示的是否为应用外悬浮窗面板（不是 Activity 内面板）。 */
    static boolean isOverlayShowing() {
        WorkbenchDialog d = panelDialog == null ? null : panelDialog.get();
        if (d == null || !d.isShowing()) return false;
        Activity host = panelHost == null ? null : panelHost.get();
        return host == null;
    }

    /** 应用外待确认弹窗是否正在显示（用于避免配置变化时重建面板盖到弹窗上面）。 */
    static boolean isPendingOverlayShowing() {
        android.app.Dialog d = pendingDialog == null ? null : pendingDialog.get();
        Activity host = pendingHost == null ? null : pendingHost.get();
        return host == null && d != null && d.isShowing();
    }

    static void show(Activity activity) {
        show(activity, null);
    }

    static void show(Activity activity, Runnable onExit) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        NfResolutionPanel oldPanel = panelRef == null ? null : panelRef.get();
        Activity host = panelHost == null ? null : panelHost.get();
        if (existing != null && existing.isShowing()) {
            if (host == activity) return;
            if (oldPanel != null) oldPanel.exitCallback = null;
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        NfResolutionPanel panel = new NfResolutionPanel(activity, false);
        panel.exitCallback = onExit;
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelRef = new java.lang.ref.WeakReference<>(panel);
        panelHost = new java.lang.ref.WeakReference<>(activity);
        panel.dialog.show();
        // 只读缓存下限；绝不在打开面板时跑 wm 探测（旧版自动探测会在 K90 Max 触发 200×200 覆盖且无法恢复）
        panel.applyMin(NfResolution.cachedMin(activity.getApplicationContext()));
        panel.loadState();
    }

    /** 应用外复用同一套「屏幕策略」完整面板（系统悬浮窗形式），由服务决定挂到菜单队列。 */
    static void showOverlay(Context context, java.util.function.Consumer<WorkbenchDialog> presenter) {
        showOverlay(context, presenter, null);
    }

    static void showOverlay(Context context, java.util.function.Consumer<WorkbenchDialog> presenter, Runnable onExit) {
        if (context == null) return;
        Context ui = context instanceof Activity ? context.getApplicationContext() : context;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        NfResolutionPanel oldPanel = panelRef == null ? null : panelRef.get();
        if (oldPanel != null) oldPanel.exitCallback = null;
        NfResolutionPanel panel = new NfResolutionPanel(ui, true);
        panel.exitCallback = onExit;
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelRef = new java.lang.ref.WeakReference<>(panel);
        panelHost = null;
        if (presenter != null) {
            // 先把新面板交给宿主换页，宿主会安全替换旧窗口；避免旧面板 dismiss 回调先把旧配置根面板拉出来
            presenter.accept(panel.dialog);
            if (!panel.dialog.isShowing()) {
                try { panel.dialog.show(); } catch (Throwable ignored) {}
            }
        } else {
            panel.dialog.show();
        }
        if (existing != null && existing != panel.dialog && existing.isShowing()) {
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        panel.applyMin(NfResolution.cachedMin(context.getApplicationContext()));
        panel.loadState();
    }

private NfResolutionPanel(Context context, boolean overlay) {
        this.context = context;
        this.activity = context instanceof Activity ? (Activity) context : null;
        this.overlay = overlay || this.activity == null;
        String initSubtitle = NfResolution.isPermanentEnabled(context) ? "已永久生效" : "仅本次开机生效";
        dialog = this.overlay
                ? WorkbenchDialog.overlay(context, "屏幕策略", initSubtitle, WIDTH)
                : new WorkbenchDialog(this.activity, "屏幕策略", initSubtitle, WIDTH);
        LinearLayout body = dialog.body;
        final SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);

        // ===== 顶部盒子：系统级挂机策略（A/B/C/D 四档 + 档位说明 + 帧数限制） =====
        LinearLayout policyCard = WorkbenchUi.column(context);
        policyCard.setBackground(WorkbenchUi.groupCard(context, 14));
        policyCard.setPadding(dp(9), dp(8), dp(9), dp(8));

        LinearLayout policyHead = new LinearLayout(context);
        policyHead.setGravity(Gravity.CENTER_VERTICAL);
        policyHead.setPadding(dp(3), 0, dp(3), 0);
        TextView policyTitle = WorkbenchUi.text(context, "系统级挂机策略", 13, WorkbenchUi.INK);
        policyTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        policyHead.addView(policyTitle, new LinearLayout.LayoutParams(0, -2, 1));
        policyState = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
        policyState.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        policyHead.addView(policyState, new LinearLayout.LayoutParams(-2, -2));
        policyCard.addView(policyHead, new LinearLayout.LayoutParams(-1, -2));

        String initialMode = NfScreenStrategy.mode(context);
        policyDesc = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
        policyDesc.setLineSpacing(dp(2), 1f);
        policyDesc.setPadding(dp(3), 0, dp(3), dp(1));
        policyDesc.setMinHeight(dp(28));

        policyChoices = new PolicyChoices(context, modeIndex(initialMode), this::applyPolicySelection);
        policyChoices.setContentDescription("挂机模式");
        LinearLayout.LayoutParams policyChoiceLp = new LinearLayout.LayoutParams(-1, -2);
        policyChoiceLp.setMargins(dp(2), dp(8), dp(2), dp(6));
        policyCard.addView(policyChoices, policyChoiceLp);
        policyCard.addView(policyDesc, new LinearLayout.LayoutParams(-1, -2));

        View policyLine = new View(context);
        policyLine.setBackgroundColor(0x14ffffff);
        LinearLayout.LayoutParams policyLineLp = new LinearLayout.LayoutParams(-1, dp(1));
        policyLineLp.setMargins(dp(3), dp(6), dp(3), dp(7));
        policyCard.addView(policyLine, policyLineLp);

        // 帧数限制：全局 + 前台（含虚拟屏）+ 智能限制；留空分别表示「不限」和「跟随全局」
        savedFpsGlobal = NfScreenStrategy.fpsGlobal(context);
        savedFpsForeground = NfScreenStrategy.fpsForeground(context);
        savedFpsSmart = NfScreenStrategy.fpsSmartEnabled(context);
        fpsGlobalWrapBg = WorkbenchUi.field(context, 10);
        fpsForegroundWrapBg = WorkbenchUi.field(context, 10);
        fpsGlobalInput = newFpsEdit("全局帧数限制", String.valueOf(NfScreenStrategy.systemDefaultFps(context)));
        fpsForegroundInput = newFpsEdit("前台帧数限制", "跟随全局");
        syncingFps = true;
        fpsGlobalInput.setText(savedFpsGlobal > 0 ? String.valueOf(savedFpsGlobal) : "");
        fpsForegroundInput.setText(savedFpsForeground > 0 ? String.valueOf(savedFpsForeground) : "");
        syncingFps = false;
        policyCard.addView(fpsFieldRow("全局限帧", fpsGlobalInput, fpsGlobalWrapBg, 1));
        policyCard.addView(fpsFieldRow("前台限帧", fpsForegroundInput, fpsForegroundWrapBg, 5));

        LinearLayout smartRow = new LinearLayout(context);
        smartRow.setOrientation(LinearLayout.HORIZONTAL);
        smartRow.setGravity(Gravity.CENTER_VERTICAL);
        smartRow.setPadding(dp(3), dp(2), dp(3), 0);
        TextView smartLabel = WorkbenchUi.text(context, "智能限帧", 12, WorkbenchUi.INK);
        smartLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        smartRow.addView(smartLabel, new LinearLayout.LayoutParams(0, -2, 1));
        fpsSmartSwitch = new Switch(context);
        fpsSmartSwitch.setShowText(false);
        WorkbenchUi.styleSwitch(fpsSmartSwitch);
        fpsSmartSwitch.setContentDescription("智能限帧：应用启动，前台切换不限制");
        fpsSmartSwitch.setChecked(savedFpsSmart);
        fpsSmartSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingFps) return;
            if (checked == savedFpsSmart) return;
            savedFpsSmart = checked;
            NfScreenStrategy.setFpsSmartEnabled(context, checked);
            toast(checked ? "智能限帧：已开启，应用启动、前台切换不限制" : "智能限帧：已关闭");
            refreshFpsStatus();
        });
        smartRow.addView(fpsSmartSwitch, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams smartRowLp = new LinearLayout.LayoutParams(-1, -2);
        smartRowLp.topMargin = dp(6);
        policyCard.addView(smartRow, smartRowLp);
        TextView smartDesc = WorkbenchUi.text(context,
                "应用启动，前台切换不限制", 9, WorkbenchUi.MUTED);
        smartDesc.setLineSpacing(dp(1), 1f);
        smartDesc.setPadding(dp(3), dp(2), dp(3), 0);
        policyCard.addView(smartDesc, new LinearLayout.LayoutParams(-1, -2));

        fpsStatus = WorkbenchUi.text(context, "状态读取中…", 9, WorkbenchUi.MUTED);
        fpsStatus.setPadding(dp(3), dp(5), dp(3), 0);
        policyCard.addView(fpsStatus, new LinearLayout.LayoutParams(-1, -2));

        fpsError = WorkbenchUi.text(context, "请输入 1–1200 的整数 FPS", 9, WorkbenchUi.DANGER);
        fpsError.setVisibility(View.GONE);
        LinearLayout.LayoutParams fpsErrLp = new LinearLayout.LayoutParams(-1, -2);
        fpsErrLp.setMargins(dp(3), dp(3), dp(3), 0);
        policyCard.addView(fpsError, fpsErrLp);

        LinearLayout.LayoutParams policyLp = new LinearLayout.LayoutParams(-1, -2);
        policyLp.setMargins(0, 0, 0, dp(8));
        body.addView(policyCard, policyLp);

        fpsCommitTask = this::commitAllFps;
        bindFpsInput(fpsGlobalInput, true);
        bindFpsInput(fpsForegroundInput, false);
        dialog.setOnDismissListener(d -> {
            // 关闭面板时把防抖中的最后一次输入立即落盘
            if (fpsCommitTask != null) MAIN.removeCallbacks(fpsCommitTask);
            boolean g = commitFps(true, false);
            boolean f = commitFps(false, false);
            if (g || f) {
                if (NfScreenStrategy.fpsLimitEnabled(context)) NfFpsLimit.applyAsync(context);
                try { StageActivity.refreshHostRefreshRate(); } catch (Throwable ignored) {}
            }
            Runnable exit = exitCallback;
            exitCallback = null;
            if (exit != null) MAIN.post(exit);
        });
        updatePolicyUi();

        // ===== 分辨率与屏幕方向（抽屉，默认收起） =====
        LinearLayout resDrawer = WorkbenchUi.column(context);
        resDrawer.setBackground(WorkbenchUi.groupCard(context, 16));
        resDrawer.setClipToOutline(true);
        curState = WorkbenchUi.text(context, "读取中… · 点击展开（默认收起）", 11, WorkbenchUi.MUTED);
        curState.setSingleLine(true);
        curState.setEllipsize(TextUtils.TruncateAt.END);
        final ImageView resChevron = WorkbenchUi.icon(context, WorkbenchIcon.Kind.NEXT, WorkbenchUi.MUTED);
        this.resChevron = resChevron;
        resChevron.setRotation(90f);
        LinearLayout resHead = new LinearLayout(context);
        resHead.setGravity(Gravity.CENTER_VERTICAL);
        resHead.setPadding(dp(11), dp(10), dp(11), dp(10));
        resHead.setBackground(WorkbenchUi.touch(context, 0, 14));
        resHead.setClickable(true);
        resHead.setFocusable(true);
        FrameLayout resBadge = new FrameLayout(context);
        resBadge.setBackground(WorkbenchUi.shape(context, 0x24ffffff, 11));
        resBadge.addView(WorkbenchUi.icon(context, WorkbenchIcon.Kind.PHYSICAL_SCREEN, WorkbenchUi.ACCENT),
                new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        LinearLayout.LayoutParams resIcLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        resIcLp.rightMargin = dp(10);
        resHead.addView(resBadge, resIcLp);
        LinearLayout resWords = WorkbenchUi.column(context);
        TextView resTitle = WorkbenchUi.text(context, "分辨率与屏幕方向", 14, WorkbenchUi.INK);
        resTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        resWords.addView(resTitle, new LinearLayout.LayoutParams(-1, -2));
        curState.setPadding(0, dp(3), 0, 0);
        resWords.addView(curState, new LinearLayout.LayoutParams(-1, -2));
        resHead.addView(resWords, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams resChLp = new LinearLayout.LayoutParams(dp(17), dp(17));
        resChLp.leftMargin = dp(8);
        resHead.addView(resChevron, resChLp);
        resDrawer.addView(resHead, new LinearLayout.LayoutParams(-1, -2));
        resCard = WorkbenchUi.column(context);
        resCard.setPadding(dp(10), 0, dp(10), dp(10));
        resOpen = NfResolution.isPermanentEnabled(context) || NfResolution.isRetainedSession(context);
        resCard.setVisibility(resOpen ? View.VISIBLE : View.GONE);
        resChevron.setRotation(resOpen ? 270f : 90f);
        resDrawer.addView(resCard, new LinearLayout.LayoutParams(-1, -2));
        resHead.setOnClickListener(v -> {
            resOpen = !resOpen;
            resCard.setVisibility(resOpen ? View.VISIBLE : View.GONE);
            resChevron.setRotation(resOpen ? 270f : 90f);
            refreshResSummary();
        });

        LinearLayout minRow = new LinearLayout(context);
        minRow.setGravity(Gravity.CENTER_VERTICAL);
        minRow.setPadding(dp(3), dp(4), dp(3), 0);
        tvMin = WorkbenchUi.text(context, "min: —", 10, WorkbenchUi.MUTED);
        minRow.addView(tvMin, new LinearLayout.LayoutParams(0, -2, 1));
        TextView btnProbe = WorkbenchUi.text(context, "试探下限", 10, WorkbenchUi.INK);
        btnProbe.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btnProbe.setPadding(dp(8), dp(3), dp(8), dp(3));
        btnProbe.setBackground(WorkbenchUi.touchBorder(context, WorkbenchUi.TILE, WorkbenchUi.LINE, 8));
        btnProbe.setContentDescription("试探下限");
        btnProbe.setOnClickListener(v -> probeLowest(true));
        minRow.addView(btnProbe);
        resCard.addView(minRow, new LinearLayout.LayoutParams(-1, -2));

        View hintLine = new View(context);
        hintLine.setBackgroundColor(0x12ffffff);
        LinearLayout.LayoutParams hintLineLp = new LinearLayout.LayoutParams(-1, dp(1));
        hintLineLp.setMargins(dp(4), dp(5), dp(4), 0);
        resCard.addView(hintLine, hintLineLp);

        String h1 = "降低分辨率可省电，设置不当可能影响触控";
        String h2 = "30 秒未确认自动恢复；确认后 10 分钟内，音量加/减、电源键或息屏都会恢复默认";
        SpannableStringBuilder hintText = new SpannableStringBuilder(h1 + "\n" + h2);
        int warnAt = h1.indexOf("设置不当可能影响触控");
        if (warnAt >= 0) {
            hintText.setSpan(new ForegroundColorSpan(0xffff453a), warnAt,
                    warnAt + "设置不当可能影响触控".length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        TextView hint = new TextView(context);
        hint.setText(hintText);
        hint.setTextSize(10);
        hint.setTextColor(WorkbenchUi.MUTED);
        hint.setIncludeFontPadding(false);
        hint.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-1, -2);
        hintLp.setMargins(dp(4), dp(4), dp(4), dp(3));
        resCard.addView(hint, hintLp);

        // 推荐（16:9）+ 自动比例 / 横屏比例
        LinearLayout caption = new LinearLayout(context);
        caption.setGravity(Gravity.CENTER_VERTICAL);
        caption.setPadding(dp(4), dp(4), dp(4), dp(4));
        tvRecommend = WorkbenchUi.text(context, "推荐（16:9）", 10, WorkbenchUi.MUTED);
        caption.addView(tvRecommend, new LinearLayout.LayoutParams(0, -2, 1));
        cbAuto = check("自动比例");
        cbAuto.setChecked(prefs.getBoolean("res_auto_ratio", true));
        caption.addView(cbAuto);
        cbLand = check("横屏比例");
        cbLand.setChecked(prefs.getBoolean("res_land_ratio", false));
        LinearLayout.LayoutParams landLp = new LinearLayout.LayoutParams(-2, -2);
        landLp.leftMargin = dp(8);
        caption.addView(cbLand, landLp);
        resCard.addView(caption, new LinearLayout.LayoutParams(-1, -2));

        // 4×2 推荐档位
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
            if (r > 0) rowLp.topMargin = dp(4);
            for (int col = 0; col < 4; col++) {
                final int idx = r * 4 + col;
                LinearLayout tile = new LinearLayout(context);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(2), dp(5), dp(2), dp(4));
                tile.setContentDescription(NfResolution.PN[idx] + " " + NfResolution.PS[idx] + "x" + NfResolution.PL[idx]);
                names[idx] = WorkbenchUi.text(context, NfResolution.PN[idx], 10, WorkbenchUi.INK);
                names[idx].setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                names[idx].setGravity(Gravity.CENTER);
                tile.addView(names[idx]);
                sizes[idx] = WorkbenchUi.text(context, "", 8, WorkbenchUi.MUTED);
                sizes[idx].setGravity(Gravity.CENTER);
                sizes[idx].setPadding(0, dp(2), 0, 0);
                tile.addView(sizes[idx]);
                dpis[idx] = WorkbenchUi.text(context, "", 8, WorkbenchUi.MUTED);
                dpis[idx].setGravity(Gravity.CENTER);
                dpis[idx].setPadding(0, dp(1), 0, 0);
                tile.addView(dpis[idx]);
                tile.setOnClickListener(v -> pick(idx));
                cells[idx] = tile;
                LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0, -2, 1);
                if (col > 0) tileLp.leftMargin = dp(4);
                row.addView(tile, tileLp);
            }
            resCard.addView(row, rowLp);
        }

        // 自定义 宽 / 高 / DPI
        LinearLayout customGrid = new LinearLayout(context);
        customGrid.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(-1, -2);
        gridLp.topMargin = dp(5);
        edW = numInput("宽", 5);
        edH = numInput("高", 5);
        edDpi = numInput("留空", 4);
        addResField(customGrid, "宽", edW, 0);
        addResField(customGrid, "高", edH, dp(4));
        addResField(customGrid, "DPI", edDpi, dp(4));
        resCard.addView(customGrid, gridLp);

        // 恢复默认 / 应用
        LinearLayout actionRow = new LinearLayout(context);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(-1, -2);
        actionRowLp.topMargin = dp(6);
        Button btnReset = smallButton("恢复默认", false);
        Button btnApply = smallButton("应用", true);
        actionRow.addView(btnReset, new LinearLayout.LayoutParams(0, dp(34), 1));
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, dp(34), 1);
        applyLp.leftMargin = dp(6);
        actionRow.addView(btnApply, applyLp);
        btnReset.setOnClickListener(v -> resetDefault());
        btnApply.setOnClickListener(v -> confirmAndApply());
        resCard.addView(actionRow, actionRowLp);

        // 永久生效入口：默认隐藏，只有已应用并点击「保留」后才显示
        permanentCard = WorkbenchUi.column(context);
        permanentCard.setBackground(WorkbenchUi.field(context, 10));
        permanentCard.setPadding(dp(9), dp(7), dp(9), dp(7));
        permanentTitle = WorkbenchUi.text(context, "", 11, WorkbenchUi.INK);
        permanentTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        permanentDetail = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
        permanentDetail.setPadding(0, dp(2), 0, 0);
        permanentDetail.setLineSpacing(dp(2), 1f);
        permanentButton = smallButton("设为永久生效", true);
        permanentButton.setOnClickListener(v -> onPermanentButton());
        permanentCard.addView(permanentTitle, new LinearLayout.LayoutParams(-1, -2));
        permanentCard.addView(permanentDetail, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams permBtnLp = new LinearLayout.LayoutParams(-1, dp(34));
        permBtnLp.topMargin = dp(6);
        permanentCard.addView(permanentButton, permBtnLp);
        LinearLayout.LayoutParams permLp = new LinearLayout.LayoutParams(-1, -2);
        permLp.topMargin = dp(6);
        resCard.addView(permanentCard, permLp);

        View split = new View(context);
        split.setBackgroundColor(0x14ffffff);
        LinearLayout.LayoutParams splitLp = new LinearLayout.LayoutParams(-1, dp(1));
        splitLp.setMargins(dp(4), dp(6), dp(4), dp(5));
        resCard.addView(split, splitLp);

        // 屏幕方向：标题 + 右侧无障碍权限入口 + 三档
        LinearLayout orientHeader = new LinearLayout(context);
        orientHeader.setGravity(Gravity.CENTER_VERTICAL);
        orientHeader.setPadding(dp(3), 0, dp(3), dp(4));
        TextView orientTitle = WorkbenchUi.text(context, "屏幕方向", 11, WorkbenchUi.INK);
        orientTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        orientHeader.addView(orientTitle, new LinearLayout.LayoutParams(0, -2, 1));
        String oPre = "强制横竖屏需 ";
        String oLink = "无障碍权限";
        SpannableStringBuilder osText = new SpannableStringBuilder(oPre + oLink);
        osText.setSpan(new ClickableSpan() {
            @Override public void onClick(View widget) { openAccessibilitySettings(); }
            @Override public void updateDrawState(TextPaint ds) {
                super.updateDrawState(ds);
                ds.setColor(WorkbenchUi.ACCENT);
                ds.setUnderlineText(true);
            }
        }, oPre.length(), oPre.length() + oLink.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView orientHint = new TextView(context);
        orientHint.setText(osText);
        orientHint.setTextSize(9);
        orientHint.setTextColor(WorkbenchUi.MUTED);
        orientHint.setIncludeFontPadding(false);
        orientHint.setMovementMethod(LinkMovementMethod.getInstance());
        orientHint.setHighlightColor(0x00000000);
        orientHint.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        orientHeader.addView(orientHint, new LinearLayout.LayoutParams(-2, -2));
        resCard.addView(orientHeader, new LinearLayout.LayoutParams(-1, -2));

        int initialOrient = NfScreenStrategy.orientMode(context);
        if (initialOrient < 0 || initialOrient > 2) initialOrient = 0;
        final WorkbenchUi.Choices orient =
                new WorkbenchUi.Choices(context, new String[]{"系统默认", "强制横屏", "强制竖屏"}, initialOrient,
                        this::applyOrientation);
        orient.setContentDescription("屏幕方向");
        try {
            orient.setPadding(dp(3), dp(3), dp(3), dp(3));
            for (int i = 0; i < orient.getChildCount(); i++) {
                View child = orient.getChildAt(i);
                if (child instanceof Button) {
                    Button ob = (Button) child;
                    ob.setTextSize(10);
                    ob.setMinHeight(dp(34));
                    ob.setMinimumHeight(dp(34));
                    ob.setPadding(dp(4), dp(4), dp(4), dp(4));
                    ViewGroup.LayoutParams lp = ob.getLayoutParams();
                    if (lp != null) {
                        lp.height = dp(34);
                        ob.setLayoutParams(lp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        resCard.addView(orient, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams resLp = new LinearLayout.LayoutParams(-1, -2);
        resLp.setMargins(0, 0, 0, dp(4));
        body.addView(resDrawer, resLp);

        // ===== 全局虚拟屏默认设置（抽屉，默认收起） =====
        LinearLayout vdCard = WorkbenchUi.column(context);
        vdCard.setBackground(WorkbenchUi.groupCard(context, 16));
        vdCard.setClipToOutline(true);
        final LinearLayout vdContent = WorkbenchUi.column(context);
        vdContent.setVisibility(View.GONE);
        vdContent.setPadding(dp(10), 0, dp(10), dp(10));
        final TextView vdSummary = WorkbenchUi.text(context, "", 11, WorkbenchUi.MUTED);
        vdSummary.setSingleLine(true);
        vdSummary.setEllipsize(TextUtils.TruncateAt.END);
        final ImageView vdChevron = WorkbenchUi.icon(context, WorkbenchIcon.Kind.NEXT, WorkbenchUi.MUTED);
        vdChevron.setRotation(90f);
        final boolean[] vdOpen = {false};
        final Runnable refreshVdSummary = () -> {
            NfVirtualDisplay.Config g = NfVirtualDisplay.global(context);
            vdSummary.setText("当前：" + (g.isAuto ? "自动（恢复默认）" : NfVirtualDisplay.specSummary(g)) + " · 点击展开（默认收起）");
        };
        refreshVdSummary.run();
        LinearLayout vdHead = new LinearLayout(context);
        vdHead.setGravity(Gravity.CENTER_VERTICAL);
        vdHead.setPadding(dp(11), dp(10), dp(11), dp(10));
        vdHead.setBackground(WorkbenchUi.touch(context, 0, 14));
        vdHead.setClickable(true);
        vdHead.setFocusable(true);
        FrameLayout vdBadge = new FrameLayout(context);
        vdBadge.setBackground(WorkbenchUi.shape(context, 0x24ffffff, 11));
        vdBadge.addView(WorkbenchUi.icon(context, WorkbenchIcon.Kind.DISPLAY, WorkbenchUi.ACCENT),
                new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        LinearLayout.LayoutParams vdIcLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        vdIcLp.rightMargin = dp(10);
        vdHead.addView(vdBadge, vdIcLp);
        LinearLayout vdWords = WorkbenchUi.column(context);
        LinearLayout vdTitleRow = new LinearLayout(context);
        vdTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView vdTitle = WorkbenchUi.text(context, "全局虚拟屏默认设置", 14, WorkbenchUi.INK);
        vdTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        vdTitleRow.addView(vdTitle, new LinearLayout.LayoutParams(0, -2, 1));
        TextView vdNew = WorkbenchUi.text(context, "NEW", 10, WorkbenchUi.SCOPE_INK);
        vdNew.setPadding(dp(7), dp(2), dp(7), dp(2));
        vdNew.setBackground(WorkbenchUi.shape(context, WorkbenchUi.SCOPE_BG, 99));
        vdTitleRow.addView(vdNew);
        vdWords.addView(vdTitleRow, new LinearLayout.LayoutParams(-1, -2));
        vdSummary.setPadding(0, dp(3), 0, 0);
        vdWords.addView(vdSummary);
        vdHead.addView(vdWords, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams vdChLp = new LinearLayout.LayoutParams(dp(17), dp(17));
        vdChLp.leftMargin = dp(8);
        vdHead.addView(vdChevron, vdChLp);
        vdCard.addView(vdHead, new LinearLayout.LayoutParams(-1, -2));
        vdCard.addView(vdContent, new LinearLayout.LayoutParams(-1, -2));
        final Runnable collapseVd = () -> {
            vdOpen[0] = false;
            vdContent.setVisibility(View.GONE);
            vdChevron.setRotation(90f);
            refreshVdSummary.run();
        };
        vdHead.setOnClickListener(v -> {
            if (vdOpen[0]) {
                collapseVd.run();
                return;
            }
            vdContent.removeAllViews();
            vdContent.addView(new NfVirtualDisplayControls(context, true, null, -1, collapseVd).view,
                    new LinearLayout.LayoutParams(-1, -2));
            vdContent.setVisibility(View.VISIBLE);
            vdOpen[0] = true;
            vdChevron.setRotation(270f);
            vdSummary.setText(vdSummary.getText().toString().replace(" · 点击展开（默认收起）", ""));
        });
        LinearLayout.LayoutParams vdCardLp = new LinearLayout.LayoutParams(-1, -2);
        vdCardLp.setMargins(0, 0, 0, dp(8));
        body.addView(vdCard, vdCardLp);

        if (!NfScreenStrategy.hasOrientMode(context)) {
            new Thread(() -> {
                String rot = NfRoot.exec("settings get system user_rotation").trim();
                String acc = NfRoot.exec("settings get system accelerometer_rotation").trim();
                final int idx = "1".equals(acc) ? 0 : ("1".equals(rot) ? 1 : 2);
                NfScreenStrategy.rememberOrientationIfMissing(context, idx);
                MAIN.post(() -> { if (alive()) orient.setSelected(idx); });
            }, "nf-orient-legacy").start();
        }

        // 事件：与 NF ScreenActivity 一致
        cbAuto.setOnCheckedChangeListener((b, on) -> {
            if (syncDepth > 0) return;
            prefs.edit().putBoolean("res_auto_ratio", on).apply();
            updateRecommend();
            if (on) {
                fillByRatio();
            } else {
                int idx = nearestIdx(num(edW));
                if (idx >= 0) {
                    put(edH, String.valueOf(land() ? NfResolution.PS[idx] : NfResolution.PL[idx]));
                    if (dpiAuto) put(edDpi, String.valueOf(dpiFor(num(edW), num(edH))));
                }
            }
            render();
        });
        cbLand.setOnCheckedChangeListener((b, on) -> {
            if (syncDepth > 0) return;
            prefs.edit().putBoolean("res_land_ratio", on).apply();
            updateRecommend();
            int w = num(edW), h = num(edH);
            if (w > 0 || h > 0) {
                put(edW, h > 0 ? String.valueOf(h) : "");
                put(edH, w > 0 ? String.valueOf(w) : "");
            }
            render();
        });
        edW.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b2, int c) {}
            public void onTextChanged(CharSequence s, int a, int b2, int c) {}
            public void afterTextChanged(Editable s) {
                if (syncDepth > 0) return;
                int v = num(edW);
                if (v > 0 && cbAuto.isChecked() && ratio > 0) {
                    put(edH, String.valueOf(Math.round(v * (horizontal() ? 1d / ratio : ratio))));
                }
                if (dpiAuto) syncDpi();
                render();
            }
        });
        edH.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b2, int c) {}
            public void onTextChanged(CharSequence s, int a, int b2, int c) {}
            public void afterTextChanged(Editable s) {
                if (syncDepth > 0) return;
                int v = num(edH);
                if (v > 0 && cbAuto.isChecked() && ratio > 0) {
                    put(edW, String.valueOf(Math.round(v * (horizontal() ? ratio : 1d / ratio))));
                }
                if (dpiAuto) syncDpi();
                render();
            }
        });
        edDpi.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b2, int c) {}
            public void onTextChanged(CharSequence s, int a, int b2, int c) {}
            public void afterTextChanged(Editable s) {
                if (syncDepth > 0) return;
                dpiAuto = false;
                render();
            }
        });

        render();
        renderMin();
        refreshPermanentUi();
    }

    private void addResField(LinearLayout parent, String label, EditText input, int leftMargin) {
        LinearLayout col = WorkbenchUi.column(context);
        TextView tv = WorkbenchUi.text(context, label, 9, WorkbenchUi.MUTED);
        tv.setPadding(dp(3), 0, dp(3), dp(2));
        col.addView(tv, new LinearLayout.LayoutParams(-1, -2));
        col.addView(input, new LinearLayout.LayoutParams(-1, dp(31)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = leftMargin;
        parent.addView(col, lp);
    }

    private Button smallButton(String label, boolean primary) {
        Button b = new Button(context);
        b.setText(label);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setIncludeFontPadding(false);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(primary ? WorkbenchUi.ON_ACCENT : WorkbenchUi.INK);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setMinHeight(dp(34));
        b.setMinimumHeight(dp(34));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setBackground(primary
                ? WorkbenchUi.touchBorder(context, WorkbenchUi.ACCENT, WorkbenchUi.ACCENT, 10)
                : WorkbenchUi.touchBorder(context, WorkbenchUi.TILE, WorkbenchUi.LINE, 10));
        return b;
    }

    private static int modeIndex(String mode) {
        if (NfScreenStrategy.A.equals(mode)) return 0;
        if (NfScreenStrategy.B.equals(mode)) return 1;
        if (NfScreenStrategy.C.equals(mode)) return 2;
        if (NfScreenStrategy.D.equals(mode)) return 3;
        return 1;
    }

    private void updatePolicyUi() {
        String mode = NfScreenStrategy.mode(context);
        boolean running = NfScreenStrategy.enabled(context) && !NfScreenStrategy.D.equals(mode);
        if (policyState != null) {
            if (running) {
                policyState.setText("运行中 · " + mode);
                policyState.setTextColor(WorkbenchUi.SUCCESS);
            } else if (NfScreenStrategy.D.equals(mode)) {
                policyState.setText("已选 · D 系统默认（策略停止）");
                policyState.setTextColor(WorkbenchUi.MUTED);
            } else {
                policyState.setText("已选 · " + mode);
                policyState.setTextColor(WorkbenchUi.MUTED);
            }
        }
        if (policyDesc != null) policyDesc.setText(policyDescFor(mode));
        if (policyChoices != null) policyChoices.setSelected(modeIndex(mode));
    }

    private CharSequence policyDescFor(String mode) {
        String name, desc;
        if (NfScreenStrategy.A.equals(mode)) {
            name = "A 黑幕假息屏";
            desc = "全屏黑幕 + 亮度 0；已修复全覆盖，不留边。";
        } else if (NfScreenStrategy.C.equals(mode)) {
            name = "C 系统真息屏";
            desc = "只保持 CPU；按系统时间息屏，按电源键不关策略。";
        } else if (NfScreenStrategy.D.equals(mode)) {
            name = "D 系统默认";
            desc = "停止挂机策略，纯系统默认。";
        } else {
            name = "B 面板伪息屏";
            desc = "只关物理显示输出，系统保持唤醒。";
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(name + "　" + desc);
        sb.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(WorkbenchUi.INK), 0, name.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(WorkbenchUi.MUTED), name.length() + 1, sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private void applyPolicySelection(int index) {
        String code = index == 0 ? NfScreenStrategy.A : (index == 1 ? NfScreenStrategy.B
                : (index == 2 ? NfScreenStrategy.C : NfScreenStrategy.D));
        int prevIndex = modeIndex(NfScreenStrategy.mode(context));
        if (index == 0 && !Settings.canDrawOverlays(context)) {
            if (policyChoices != null) policyChoices.setSelected(prevIndex);
            toast("A 黑幕假息屏需要悬浮窗权限");
            openOverlayPermission();
            return;
        }
        NfScreenStrategy.selectMode(context, code);
        updatePolicyUi();
        if (NfScreenStrategy.D.equals(code)) toast("已切换到 D 系统默认（策略停止）");
        else toast("已开启屏幕策略：" + code);
        // 服务失败（无 Root/悬浮窗权限被收回）后会异步回写 hang_on=false，稍后同步一次界面状态。
        MAIN.postDelayed(() -> { if (alive()) updatePolicyUi(); }, 800L);
    }

    private void openOverlayPermission() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + context.getPackageName()));
            if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable t) {
            toast("无法打开悬浮窗授权页面");
        }
    }

    private boolean validFpsText(String raw) {
        if (raw == null) return false;
        if (!raw.matches("\\d{1,4}")) return false;
        try {
            int v = Integer.parseInt(raw);
            return v >= 1 && v <= 1200;
        } catch (Throwable t) {
            return false;
        }
    }

    private EditText newFpsEdit(String desc, String hint) {
        EditText e = new EditText(context);
        e.setSingleLine(true);
        e.setBackground(null);
        e.setHintTextColor(0xff7f8794);
        e.setTextSize(13);
        e.setTextColor(WorkbenchUi.INK);
        e.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(7), 0, dp(4), 0);
        e.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(4)});
        e.setHint(hint);
        e.setContentDescription(desc);
        return e;
    }

    private LinearLayout fpsFieldRow(String title, EditText input, GradientDrawable bg, int topMarginDp) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(3), 0, dp(3), 0);
        TextView label = WorkbenchUi.text(context, title, 12, WorkbenchUi.INK);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(label, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout wrap = new LinearLayout(context);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setBackground(bg);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(0, dp(34), 1);
        wrapLp.leftMargin = dp(10);
        wrap.addView(input, new LinearLayout.LayoutParams(0, -1, 1));
        TextView suffix = WorkbenchUi.text(context, "FPS", 9, WorkbenchUi.MUTED);
        suffix.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        suffix.setLetterSpacing(0.07f);
        LinearLayout.LayoutParams suffixLp = new LinearLayout.LayoutParams(-2, -2);
        suffixLp.rightMargin = dp(8);
        wrap.addView(suffix, suffixLp);
        row.addView(wrap, wrapLp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        if (topMarginDp > 0) rowLp.topMargin = dp(topMarginDp);
        row.setLayoutParams(rowLp);
        return row;
    }

    private void bindFpsInput(EditText input, boolean global) {
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                if (syncingFps) return;
                String raw = s == null ? "" : s.toString().trim();
                syncFpsError();
                if (fpsCommitTask != null) MAIN.removeCallbacks(fpsCommitTask);
                int saved = global ? savedFpsGlobal : savedFpsForeground;
                int val = fpsValueFromRaw(raw);
                if (val >= 0 && val != saved) {
                    MAIN.postDelayed(fpsCommitTask, 1200L);
                }
            }
        });
        input.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                if (fpsCommitTask != null) MAIN.removeCallbacks(fpsCommitTask);
                commitFps(global, true);
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                if (fpsCommitTask != null) MAIN.removeCallbacks(fpsCommitTask);
                commitFps(global, true);
                input.clearFocus();
                return true;
            }
            return false;
        });
    }

    private int fpsValueFromRaw(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        if (!validFpsText(raw)) return -1;
        try { return Integer.parseInt(raw); } catch (Throwable t) { return -1; }
    }

    private boolean isFpsInvalid(boolean global) {
        EditText in = global ? fpsGlobalInput : fpsForegroundInput;
        if (in == null) return false;
        String raw = in.getText().toString().trim();
        return !raw.isEmpty() && !validFpsText(raw);
    }

    private void syncFpsError() {
        boolean gi = isFpsInvalid(true);
        boolean fi = isFpsInvalid(false);
        if (fpsError != null) {
            if (gi || fi) {
                fpsError.setText(gi ? "全局帧数请输入 1–1200 的整数" : "前台帧数请输入 1–1200 的整数");
                fpsError.setVisibility(View.VISIBLE);
            } else {
                fpsError.setVisibility(View.GONE);
            }
        }
        if (fpsGlobalWrapBg != null) fpsGlobalWrapBg.setStroke(Math.max(1, dp(1)), gi ? 0xff8a80 : WorkbenchUi.LINE);
        if (fpsForegroundWrapBg != null) fpsForegroundWrapBg.setStroke(Math.max(1, dp(1)), fi ? 0xff8a80 : WorkbenchUi.LINE);
    }

    /** 提交单个输入框；返回是否发生了保存。 */
    private boolean commitFps(boolean global, boolean showError) {
        EditText input = global ? fpsGlobalInput : fpsForegroundInput;
        if (input == null) return false;
        String raw = input.getText().toString().trim();
        int val;
        if (raw.isEmpty()) {
            val = 0;
        } else if (!validFpsText(raw)) {
            syncFpsError();
            if (showError) toast(global ? "全局帧数请输入 1–1200 的整数" : "前台帧数请输入 1–1200 的整数");
            return false;
        } else {
            try { val = Integer.parseInt(raw); } catch (Throwable t) { return false; }
        }
        int saved = global ? savedFpsGlobal : savedFpsForeground;
        if (val == saved) {
            syncFpsError();
            return false;
        }
        if (global) {
            NfScreenStrategy.setFpsGlobal(context, val);
            savedFpsGlobal = val;
        } else {
            NfScreenStrategy.setFpsForeground(context, val);
            savedFpsForeground = val;
        }
        syncFpsError();
        return true;
    }

    private void afterFpsChanged(boolean committed) {
        if (!committed) return;
        int g = savedFpsGlobal;
        int f = savedFpsForeground;
        String gText = g > 0 ? ("全局 " + g + " FPS") : "全局不限";
        String fText = f > 0 ? ("前台 " + f + " FPS") : "前台跟随全局";
        boolean on = NfScreenStrategy.fpsLimitEnabled(context);
        if (on) {
            NfFpsLimit.applyAsync(context);
            toast("已保存：" + gText + " · " + fText);
        } else {
            toast("已保存：" + gText + " · " + fText + "，开启帧数限制后生效");
        }
        try { StageActivity.refreshHostRefreshRate(); } catch (Throwable ignored) {}
        if (fpsStatus != null) fpsStatus.setText("状态读取中…");
        refreshFpsStatus();
    }

    private void commitFps(boolean global) {
        afterFpsChanged(commitFps(global, true));
    }

    private void commitAllFps() {
        boolean g = commitFps(true, false);
        boolean f = commitFps(false, false);
        afterFpsChanged(g || f);
    }

    /** 异步刷新帧数限制状态小字（读 root 状态文件，不阻塞 UI）。 */
    private void refreshFpsStatus() {
        if (fpsStatus == null) return;
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            String s;
            try { s = NfFpsLimit.describe(app); } catch (Throwable e) { s = "状态读取失败"; }
            final String text = s;
            MAIN.post(() -> {
                if (fpsStatus == null) return;
                try {
                    if (dialog != null && dialog.isShowing()) fpsStatus.setText(text);
                } catch (Throwable ignored) {}
            });
        }, "nf-fps-desc");
        t.setDaemon(true);
        t.start();
    }

    private final class PolicyChoices extends LinearLayout {
        private final Button[] btns = new Button[4];
        private final java.util.function.IntConsumer onPick;
        private int selected;

        PolicyChoices(Context c, int initial, java.util.function.IntConsumer onPick) {
            super(c);
            this.onPick = onPick;
            setOrientation(HORIZONTAL);
            setBackground(WorkbenchUi.field(c, 12));
            setPadding(dp(3), dp(3), dp(3), dp(3));
            String[][] labels = {
                    {"A", "黑幕假息屏"}, {"B", "面板伪息屏"}, {"C", "系统真息屏"}, {"D", "系统默认"}
            };
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                Button b = new Button(c);
                b.setAllCaps(false);
                b.setText(labels[i][0] + "\n" + labels[i][1]);
                b.setTextSize(10.5f);
                b.setLineSpacing(0, 0.95f);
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
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(43), 1);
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
            if (idx < 0 || idx > 3) idx = 1;
            selected = idx;
            for (int i = 0; i < 4; i++) {
                btns[i].setTextColor(i == idx ? WorkbenchUi.ON_ACCENT : WorkbenchUi.MUTED);
                btns[i].setBackground(i == idx
                        ? WorkbenchUi.touchBorder(context, WorkbenchUi.ACCENT, WorkbenchUi.ACCENT, 9)
                        : null);
            }
        }
    }
    private CheckBox check(String label) {
        CheckBox box = new CheckBox(context);
        box.setText(label);
        box.setTextSize(10);
        box.setTextColor(WorkbenchUi.INK);
        box.setButtonTintList(ColorStateList.valueOf(WorkbenchUi.ACCENT));
        box.setMinWidth(0);
        box.setMinHeight(0);
        box.setPadding(0, 0, 0, 0);
        return box;
    }

    private EditText numInput(String hint, int maxLen) {
        EditText e = new EditText(context);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setHintTextColor(WorkbenchUi.MUTED);
        e.setTextSize(11);
        e.setTextColor(WorkbenchUi.INK);
        e.setGravity(Gravity.CENTER);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(4), 0, dp(4), 0);
        e.setBackground(WorkbenchUi.field(context, 9));
        e.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(maxLen)});
        return e;
    }

    // ---------- 读取 / 探测 ----------

    private boolean alive() {
        if (overlay) {
            try { return dialog != null && dialog.isShowing(); } catch (Throwable t) { return false; }
        }
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void showResState(String text) {
        resStateText = text == null ? "" : text;
        refreshResSummary();
    }

    private void refreshResSummary() {
        if (curState == null) return;
        String state = resStateText == null || resStateText.isEmpty() ? "读取中…" : resStateText;
        curState.setText(resOpen ? state : state + " · 点击展开（默认收起）");
    }

    private void loadState() {
        refreshFpsStatus();
        showResState("读取中…");
        new Thread(() -> {
            final NfResolution.State st = NfResolution.read();
            MAIN.post(() -> {
                if (!alive()) return;
                if (!st.ok) {
                    showResState("读取失败");
                    curState.setContentDescription("无法读取（需要先激活 Root 或 ADB）");
                    return;
                }
                showResState(shortState(st));
                curState.setContentDescription(NfResolution.describe(st));
                physW = st.physW;
                physH = st.physH;
                physDpi = st.physDpi;
                int shortSide = Math.min(st.physW, st.physH);
                int longSide = Math.max(st.physW, st.physH);
                physShort = shortSide;
                physLong = longSide;
                ratio = shortSide > 0 ? (double) longSide / shortSide : 0;
                if (st.physDpi > 0) maxDpi = Math.max(1000, st.physDpi * 2);
                updateRecommend();
                SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
                if (!filled && st.physW > 0) {
                    filled = true;
                    if (prefs.getBoolean("res_draft_valid", false)) {
                        put(edW, prefs.getString("res_draft_w", ""));
                        put(edH, prefs.getString("res_draft_h", ""));
                        put(edDpi, prefs.getString("res_draft_d", ""));
                        dpiAuto = prefs.getBoolean("res_draft_dpi_auto", true);
                        prefs.edit().remove("res_draft_valid").apply();
                    } else {
                        put(edW, String.valueOf(st.w));
                        put(edH, String.valueOf(st.h));
                        put(edDpi, String.valueOf(st.dpi));
                        dpiAuto = (st.dpi == dpiFor(st.w, st.h));
                    }
                }
                render();
            });
        }, "nf-res-read").start();
    }

    private void probeLowest(boolean force) {
        if (!force) {
            // 打开面板只回填缓存，不再自动探测
            applyMin(NfResolution.cachedMin(context.getApplicationContext()));
            return;
        }
        if (probing || applying || checking) {
            toast("正在安全探测，请稍候");
            return;
        }
        probing = true;
        toast("正在安全探测下限（会自动恢复）");
        new Thread(() -> {
            final NfResolution.Min m = NfResolution.probe(context.getApplicationContext(), true);
            MAIN.post(() -> {
                probing = false;
                if (!alive()) return;
                applyMin(m);
                if (m == null) {
                    toast("探测失败");
                } else if ("noguard".equals(m.src)) {
                    toast("安全守护启动失败，未执行探测");
                } else if ("busy".equals(m.src)) {
                    toast("另一项分辨率操作进行中");
                } else if ("restorefail".equals(m.src)) {
                    toast("探测后恢复失败，已重置为默认分辨率");
                } else {
                    toast(m.side > 0 ? ("本机下限：" + m.side + " · dpi≥" + m.dpi)
                            : "探测失败（需要先激活 Root 或 ADB）");
                }
            });
        }, "nf-res-probe").start();
    }

    private void applyMin(NfResolution.Min m) {
        if (m == null) return;
        minSide = m.side;
        minSideSrc = m.src == null ? "" : m.src;
        if (m.dpi > 0) minDpi = m.dpi;
        renderMin();
        render();
    }

    private String shortState(NfResolution.State st) {
        if (st == null || !st.ok) return "读取失败";
        if (st.sizeForced || st.dpiForced) {
            return "当前 " + st.w + " × " + st.h + " @ " + st.dpi + " dpi";
        }
        return "当前 设备默认";
    }

    private void renderMin() {
        if (minSide > 0 && minDpi > 0) {
            tvMin.setText("min: " + minSide + "×" + minSide + " @" + minDpi + "dpi");
        } else if (minSide > 0) {
            tvMin.setText("min: " + minSide + "×" + minSide);
        } else if ("nobackend".equals(minSideSrc)) {
            tvMin.setText("min: 未探测（需 Root 或 ADB）");
        } else {
            tvMin.setText("min: —");
        }
    }

    private static int gcd(int a, int b) {
        while (b != 0) { int t = a % b; a = b; b = t; }
        return a <= 0 ? 1 : a;
    }

    private void updateRecommend() {
        if (tvRecommend == null) return;
        tvRecommend.setText("推荐（16:9）");
    }

    private void applyOrientation(int value) {
        final String msg = value == 0 ? "已恢复系统默认方向" : (value == 1 ? "已强制横屏" : "已强制竖屏");
        new Thread(() -> {
            NfScreenStrategy.applyOrientation(context, value);
            toast(msg);
        }, "nf-orient-set").start();
    }

    private void openAccessibilitySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable t) {
            toast("无法打开无障碍设置");
        }
    }

    // ---------- 数值与联动（对齐 NF ScreenActivity） ----------

    private int dpiFor(int w, int h) {
        int side = Math.min(w, h);
        int d = Math.round(side * 160f / NfResolution.BASE_DP);
        return Math.max(minDpi, Math.min(maxDpi, d));
    }

    private int num(EditText e) {
        try { return Integer.parseInt(e.getText().toString().trim()); } catch (Throwable t) { return 0; }
    }

    private int toInt(String s) {
        try { return Integer.parseInt(s == null ? "" : s.trim()); } catch (Throwable t) { return 0; }
    }

    private void put(EditText e, String v) {
        syncDepth++;
        e.setText(v);
        syncDepth--;
    }

    private void syncDpi() {
        int w = num(edW), h = num(edH);
        if (w > 0 && h > 0) put(edDpi, String.valueOf(dpiFor(w, h)));
    }

    private boolean land() { return cbLand.isChecked(); }

    private boolean horizontal() { return land(); }

    private int longFor(int i) {
        if (cbAuto.isChecked() && ratio > 0) return (int) Math.round(NfResolution.PS[i] * ratio);
        return NfResolution.PL[i];
    }

    private int wFor(int i) { return land() ? longFor(i) : NfResolution.PS[i]; }

    private int hFor(int i) { return land() ? NfResolution.PS[i] : longFor(i); }

    private void fillByRatio() {
        if (ratio <= 0) return;
        boolean horiz = horizontal();
        int w = num(edW), h = num(edH);
        if (w > 0) put(edH, String.valueOf(Math.round(w * (horiz ? 1d / ratio : ratio))));
        else if (h > 0) put(edW, String.valueOf(Math.round(h * (horiz ? ratio : 1d / ratio))));
        int nw = num(edW), nh = num(edH);
        if (dpiAuto && nw > 0 && nh > 0) put(edDpi, String.valueOf(dpiFor(nw, nh)));
    }

    private int nearestIdx(int w) {
        if (w <= 0) return -1;
        int best = -1;
        double bd = 1e9;
        for (int i = 0; i < NfResolution.N; i++) {
            int ref = land() ? NfResolution.PL[i] : NfResolution.PS[i];
            double d = Math.abs(w - ref) / (double) ref;
            if (d < bd) { bd = d; best = i; }
        }
        return bd <= 0.08 ? best : -1;
    }

    private int currentIdx() {
        int w = num(edW), h = num(edH);
        if (w <= 0 || h <= 0) return -1;
        for (int i = 0; i < NfResolution.N; i++) if (w == wFor(i) && h == hFor(i)) return i;
        return -1;
    }

    private void pick(int idx) {
        int w = wFor(idx), h = hFor(idx);
        if (w > NfResolution.MAX_SIDE || h > NfResolution.MAX_SIDE) {
            w = land() ? NfResolution.PL[idx] : NfResolution.PS[idx];
            h = land() ? NfResolution.PS[idx] : NfResolution.PL[idx];
            toast(NfResolution.PN[idx] + " 按原始比例超出 4096 上限，已按 16:9 填入");
        }
        put(edW, String.valueOf(w));
        put(edH, String.valueOf(h));
        put(edDpi, String.valueOf(dpiFor(w, h)));
        dpiAuto = true;
        render();
    }

    private void render() {
        int cur = currentIdx();
        for (int i = 0; i < NfResolution.N; i++) {
            if (cells[i] == null) continue;
            int w = wFor(i), h = hFor(i);
            sizes[i].setText(w + "×" + h);
            boolean over = w > NfResolution.MAX_SIDE || h > NfResolution.MAX_SIDE;
            boolean selected = cur == i;
            names[i].setTextColor(over ? WorkbenchUi.DANGER : (selected ? WorkbenchUi.INK : WorkbenchUi.MUTED));
            sizes[i].setTextColor(over ? WorkbenchUi.DANGER : (selected ? WorkbenchUi.ACCENT : WorkbenchUi.MUTED));
            dpis[i].setText(dpiFor(w, h) + " dpi");
            dpis[i].setTextColor(selected ? WorkbenchUi.ACCENT : WorkbenchUi.MUTED);
            cells[i].setBackground(selected
                    ? WorkbenchUi.touchBorder(context, 0x2af2f4f7, WorkbenchUi.ACCENT, 9)
                    : WorkbenchUi.touchBorder(context, WorkbenchUi.GROUP, 0x18ffffff, 9));
        }

        }

    // ---------- 永久生效入口 ----------

    /** 供 NfApp / 广播在状态变化后刷新当前打开的面板。 */
    static void refreshPermanentState() {
        MAIN.post(() -> {
            NfResolutionPanel p = panelRef == null ? null : panelRef.get();
            if (p == null) return;
            try {
                if (p.dialog != null && p.dialog.isShowing()) p.refreshPermanentUi();
            } catch (Throwable ignored) {}
        });
    }

    private void refreshPermanentUi() {
        if (permanentCard == null || permanentButton == null) return;
        SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        boolean perm = NfResolution.isPermanentEnabled(context);
        boolean retained = NfResolution.isRetainedSession(context);
        if (dialog != null) dialog.setSubtitle(perm ? "已永久生效" : "仅本次开机生效");
        if (perm) {
            String size = prefs.getString("res_perm_size", "");
            String dpi = prefs.getString("res_perm_dpi", "");
            permanentCard.setVisibility(View.VISIBLE);
            permanentTitle.setText("已永久生效");
            permanentDetail.setText(NfResolution.specText(size, dpi) + " · 每次开机自动应用");
            permanentButton.setText("取消永久生效");
            permanentButton.setTextColor(WorkbenchUi.INK);
            permanentButton.setBackground(WorkbenchUi.touchBorder(
                    context, WorkbenchUi.TILE, WorkbenchUi.LINE, 10));
        } else if (retained) {
            String size = prefs.getString("res_active_size", "");
            String dpi = prefs.getString("res_active_dpi", "");
            permanentCard.setVisibility(View.VISIBLE);
            permanentTitle.setText("已保留 · 仅本次开机生效");
            permanentDetail.setText(NfResolution.specText(size, dpi)
                    + "\n保护中 · 音量加/减或电源键可恢复");
            permanentButton.setText("设为永久生效");
            permanentButton.setTextColor(WorkbenchUi.ON_ACCENT);
            permanentButton.setBackground(WorkbenchUi.touchBorder(
                    context, WorkbenchUi.ACCENT, WorkbenchUi.ACCENT, 10));
        } else {
            permanentCard.setVisibility(View.GONE);
        }
        if ((perm || retained) && !resOpen && resCard != null) {
            resOpen = true;
            resCard.setVisibility(View.VISIBLE);
            if (resChevron != null) resChevron.setRotation(270f);
            refreshResSummary();
        }
    }

    private WorkbenchDialog newPanelDialog(String title, String subtitle) {
        return overlay
                ? WorkbenchDialog.overlay(context, title, subtitle, WIDTH)
                : new WorkbenchDialog(activity, title, subtitle, WIDTH);
    }

    private void onPermanentButton() {
        if (applying || checking) return;
        if (NfResolution.isPermanentEnabled(context)) {
            confirmCancelPermanent();
        } else if (NfResolution.isRetainedSession(context)) {
            confirmSetPermanent();
        } else {
            refreshPermanentUi();
        }
    }

    private void confirmSetPermanent() {
        SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        String size = prefs.getString("res_active_size", "");
        String dpi = prefs.getString("res_active_dpi", "");
        String spec = NfResolution.specText(size, dpi);
        WorkbenchDialog d = newPanelDialog("设为永久生效？", "每次开机将自动应用 " + spec + "。");
        TextView body = WorkbenchUi.text(context, "开机应用失败会自动恢复默认并关闭永久生效。",
                13, WorkbenchUi.MUTED);
        body.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(8), dp(4), dp(8), dp(10));
        d.body.addView(body, lp);
        d.action("取消", false, d::dismiss);
        d.action("确认永久生效", true, () -> {
            d.dismiss();
            NfApp.setPermanent(context.getApplicationContext());
        });
        d.show();
    }

    private void confirmCancelPermanent() {
        WorkbenchDialog d = newPanelDialog("取消永久生效？", "下次开机恢复默认，本次仍保留当前分辨率。");
        d.action("取消", false, d::dismiss);
        d.action("确认取消", true, () -> {
            d.dismiss();
            NfApp.cancelPermanent(context.getApplicationContext());
        });
        d.show();
    }

    // ---------- 应用 / 恢复默认 ----------

    private void confirmAndApply() {
        if (applying || checking) return;
        String w = edW.getText().toString().trim();
        String h = edH.getText().toString().trim();
        String d = edDpi.getText().toString().trim();
        if (w.length() > 0 != h.length() > 0) {
            toast("宽度和高度要一起填，或都留空恢复默认");
            return;
        }
        StringBuilder warn = new StringBuilder();
        if (w.length() > 0) {
            int wi = num(edW), hi = num(edH);
            if (wi < NfResolution.MIN_SIDE_GUARD || hi < NfResolution.MIN_SIDE_GUARD) {
                toast("太小了，至少 " + NfResolution.MIN_SIDE_GUARD + "px");
                return;
            }
            int side = Math.min(wi, hi);
            if (minSide > 0 && side < minSide) {
                warn.append("· 短边 ").append(side).append(" 低于本机下限 ").append(minSide)
                        .append("，系统会夹到 ").append(minSide).append("（画面可能不变）\n");
            }
            if (wi > NfResolution.MAX_SIDE || hi > NfResolution.MAX_SIDE) {
                warn.append("· 超过 ").append(NfResolution.MAX_SIDE).append(" 上限，可能被拒绝或显示异常\n");
            }
        }
        if (d.length() > 0) {
            int di = num(edDpi);
            if (minDpi > 0 && di < minDpi) {
                warn.append("· DPI ").append(di).append(" 低于本机下限 ").append(minDpi).append("，可能被夹取\n");
            }
            if (di > maxDpi) {
                warn.append("· DPI ").append(di).append(" 高于建议上限 ").append(maxDpi).append("\n");
            }
        }
        if (warn.length() > 0) {
            warnPanel(warn.toString().trim(), w, h, d);
            return;
        }
        applyIfChanged(w, h, d);
    }

    /** 点「应用」时先读一次当前实际值：完全一致就不重复下发（不弹确认框），直接关闭面板。 */
    private void applyIfChanged(final String w, final String h, final String d) {
        if (applying || checking) return;
        checking = true;
        new Thread(() -> {
            final NfResolution.State st = NfResolution.read();
            MAIN.post(() -> {
                checking = false;
                if (!alive() || applying) return;
                if (sameAsCurrent(st, w, h, d)) {
                    toast("分辨率未更改");
                    if (dialog.isShowing()) dialog.dismiss();
                    return;
                }
                doApply(w, h, d);
            });
        }, "nf-res-check").start();
    }

    private static boolean sameAsCurrent(NfResolution.State st, String w, String h, String d) {
        if (st == null || !st.ok) return false;
        if (w == null || w.length() == 0) {
            if (st.sizeForced) return false;
        } else {
            try {
                if (st.w != Integer.parseInt(w) || st.h != Integer.parseInt(h)) return false;
            } catch (Throwable t) { return false; }
        }
        String nd = d == null ? "" : d.trim();
        boolean dpiDefault = nd.length() == 0 || "0".equals(nd) || "default".equals(nd);
        if (dpiDefault) {
            if (st.dpiForced) return false;
        } else {
            try {
                if (st.dpi != Integer.parseInt(nd)) return false;
            } catch (Throwable t) { return false; }
        }
        return true;
    }

    private void warnPanel(String warn, final String w, final String h, final String d) {
        WorkbenchDialog wd = overlay
                ? WorkbenchDialog.overlay(context, "超出本机范围", "仍要应用吗？（30 秒内不确认会自动恢复）", WIDTH)
                : new WorkbenchDialog(activity, "超出本机范围", "仍要应用吗？（30 秒内不确认会自动恢复）", WIDTH);
        TextView body = WorkbenchUi.text(context, warn, 14, WorkbenchUi.INK);
        body.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(8), dp(4), dp(8), dp(12));
        wd.body.addView(body, lp);
        wd.action("取消", false, wd::dismiss);
        wd.action("仍然应用", true, () -> {
            wd.dismiss();
            doApply(w, h, d);
        });
        wd.show();
    }

    private void doApply(String w, String h, String d) {
        final String size = w.length() > 0 ? (w + "x" + h) : "";
        final String dpi = d.length() > 0 ? d : "";
        applying = true;
        int tw = 0, th = 0, td = physDpi > 0 ? physDpi : 0;
        try {
            if (w.length() > 0 && h.length() > 0) {
                tw = Integer.parseInt(w);
                th = Integer.parseInt(h);
            }
        } catch (Throwable ignored) { tw = 0; th = 0; }
        String nd = d == null ? "" : d.trim();
        if (nd.length() > 0 && !"0".equals(nd) && !"default".equals(nd)) {
            try { td = Integer.parseInt(nd); } catch (Throwable ignored) {}
        }
        beginApplyTarget(tw, th, td);
        SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        boolean reopenInActivity = !overlay && activity != null;
        if (w.length() > 0) {
            prefs.edit().putBoolean("res_draft_valid", true)
                    .putString("res_draft_w", w).putString("res_draft_h", h)
                    .putString("res_draft_d", d)
                    .putBoolean("res_draft_dpi_auto", dpiAuto)
                    .putBoolean("res_auto_ratio", cbAuto.isChecked())
                    .putBoolean("res_land_ratio", cbLand.isChecked())
                    .putBoolean("res_reopen", reopenInActivity).apply();
        } else {
            prefs.edit().remove("res_draft_valid")
                    .putBoolean("res_auto_ratio", cbAuto.isChecked())
                    .putBoolean("res_land_ratio", cbLand.isChecked())
                    .putBoolean("res_reopen", reopenInActivity).apply();
        }
        applyResolutionAndFollowUp(size, dpi);
    }

    private void applyResolutionAndFollowUp(final String size, final String dpi) {
        final boolean overlayFlow = overlay || activity == null;
        if (overlayFlow && context instanceof NfPowerOverlayService) {
            ((NfPowerOverlayService) context).beginResolutionOverlayTransition();
        }
        if (dialog.isShowing()) dialog.dismiss();
        if (!overlayFlow && activity != null) {
            final Activity a = activity;
            a.getWindow().getDecorView().post(() -> {
                NfApp.applyResolution(a, size, dpi);
                MAIN.postDelayed(() -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    onHostResume(a);
                }, 900L);
            });
        } else {
            final Context ui = context;
            final Context app = ui.getApplicationContext();
            MAIN.post(() -> {
                NfApp.applyResolution(app, size, dpi);
                MAIN.postDelayed(() -> postShowPendingOverlayWhenSettled(ui, 0), 900L);
            });
        }
    }

    private void resetDefault() {
        if (applying || checking) return;
        checking = true;
        new Thread(() -> {
            final NfResolution.State st = NfResolution.read();
            MAIN.post(() -> {
                checking = false;
                if (!alive() || applying) return;
                if (st != null && st.ok && !st.sizeForced && !st.dpiForced) {
                    toast("已是设备默认");
                    if (dialog.isShowing()) dialog.dismiss();
                    return;
                }
                if (st != null && st.ok) {
                    physW = st.physW;
                    physH = st.physH;
                    physDpi = st.physDpi;
                }
                confirmResetDefault();
            });
        }, "nf-res-check").start();
    }

    /** 恢复默认只做普通确认：确认后直接复位到设备默认，不走 30 秒待确认/保留流程。 */
    private void confirmResetDefault() {
        WorkbenchDialog d = newPanelDialog("恢复默认分辨率？", "将立即恢复为设备默认，并取消当前永久生效。");
        if (physW > 0 && physH > 0 && physDpi > 0) {
            TextView body = WorkbenchUi.text(context, "设备默认：" + physW + "×" + physH + " / " + physDpi + " dpi",
                    13, WorkbenchUi.MUTED);
            body.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(dp(6), dp(6), dp(6), dp(8));
            d.body.addView(body, lp);
        }
        d.action("取消", false, d::dismiss);
        d.action("确认恢复", true, () -> {
            d.dismiss();
            doResetDefault();
        });
        d.show();
    }

    private void doResetDefault() {
        if (applying) return;
        applying = true;
        final boolean overlayFlow = overlay || activity == null;
        beginApplyTarget(physW, physH, physDpi);
        context.getSharedPreferences(NfRoot.PREFS, 0).edit()
                .remove("res_draft_valid")
                .putBoolean("res_auto_ratio", cbAuto.isChecked())
                .putBoolean("res_land_ratio", cbLand.isChecked())
                .putBoolean("res_reopen", !overlayFlow).apply();
        final Context app = context.getApplicationContext();
        if (overlayFlow) {
            final Context ui = context;
            if (ui instanceof NfPowerOverlayService) {
                ((NfPowerOverlayService) ui).beginResolutionOverlayTransition();
            }
            if (dialog.isShowing()) dialog.dismiss();
            NfApp.clearOverride(app);
            MAIN.postDelayed(() -> postReopenOverlayAfterReset(ui, 0), 500L);
        } else if (activity != null) {
            final Activity a = activity;
            if (dialog.isShowing()) dialog.dismiss();
            NfApp.clearOverride(app);
            reopenTarget = new java.lang.ref.WeakReference<>(a);
            scheduleReopen(a, 0);
        } else {
            NfApp.clearOverride(app);
        }
    }

    // ---------- 应用后的 30 秒确认框（Activity 重建后会重新挂上） ----------

    private static void beginApplyTarget(int w, int h, int dpi) {
        appliedSeq = configSeq;
        targetW = w;
        targetH = h;
        targetDpi = dpi;
    }

    /** 宿主 Activity 收到配置变化（尺寸/密度）时递增序号；由 StageActivity / MainActivity 的 onConfigurationChanged 调用。 */
    static void onHostConfigurationChanged(final Activity activity) {
        configSeq++;
        if (activity == null) return;
        MAIN.post(() -> rebuildDialogsForConfig(activity));
    }

    /**
     * 面板/确认框打开期间配置又变了（例如 30 秒未确认自动回滚、旋转屏幕）：
     * 视图里字号是 inflate 时按旧密度算死的 px，仅 fit() 改窗口宽度救不回来，必须按新配置重建并重新读状态。
     */
    private static void rebuildDialogsForConfig(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            Activity owner = panelHost == null ? null : panelHost.get();
            WorkbenchDialog pd = panelDialog == null ? null : panelDialog.get();
            if (owner == activity && pd != null && pd.isShowing()) {
                pd.dismiss();
                show(activity);
            }
        } catch (Throwable ignored) {}
        try {
            Activity owner = pendingHost == null ? null : pendingHost.get();
            android.app.Dialog d = pendingDialog == null ? null : pendingDialog.get();
            if (owner == activity && d != null && d.isShowing()) {
                d.dismiss();
                SharedPreferences prefs = activity.getSharedPreferences(NfRoot.PREFS, 0);
                long until = prefs.getLong("pending_until", 0L);
                if (until > System.currentTimeMillis()) {
                    pendingDialogUntil = 0;
                    showPending(activity);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 新配置是否已经真正生效：至少收到过一次配置变化，且 Activity 的 Resources 与窗口/目标尺寸密度一致。 */
    private static boolean configSettled(Activity activity) {
        if (appliedSeq < 0) return true;
        if (configSeq == appliedSeq) return false;
        try {
            android.util.DisplayMetrics res = activity.getResources().getDisplayMetrics();
            if (targetDpi > 0 && res.densityDpi != targetDpi) return false;
            // 只用宽度校验：Activity 的 Resources 高度会扣掉状态栏/导航栏（例如 854 屏拿到 777），不能和 wm 的整屏高度直接比。
            if (targetW > 0 && res.widthPixels != targetW) return false;
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    static void onHostResume(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        SharedPreferences prefs = activity.getSharedPreferences(NfRoot.PREFS, 0);
        if (prefs.getBoolean("res_reopen", false)) {
            Activity target = reopenTarget == null ? null : reopenTarget.get();
            if (target != activity) {
                reopenTarget = new java.lang.ref.WeakReference<>(activity);
                scheduleReopen(activity, 0);
            }
        }
        long until = prefs.getLong("pending_until", 0L);
        if (until <= System.currentTimeMillis()) return;
        if (shownUntil == until) return;
        shownUntil = until;
        postShowPendingWhenSettled(activity, until, 0);
    }

    private static void postShowPendingWhenSettled(final Activity activity, final long until, final int attempt) {
        activity.getWindow().getDecorView().postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                if (shownUntil == until) shownUntil = 0;
                return;
            }
            if (!configSettled(activity) && attempt < 30) {
                postShowPendingWhenSettled(activity, until, attempt + 1);
                return;
            }
            showPending(activity);
        }, 300L);
    }

    /** 应用分辨率后 Activity 可能因分辨率/密度变化连续重建多次；每个存活 Activity 都要能独立重挂面板。 */
    private static void scheduleReopen(Activity activity, int attempt) {
        activity.getWindow().getDecorView().postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                if (reopenTarget != null && reopenTarget.get() == activity) reopenTarget = null;
                return;
            }
            if ((!activity.hasWindowFocus() || !configSettled(activity)) && attempt < 30) {
                scheduleReopen(activity, attempt + 1);
                return;
            }
            if (reopenTarget != null && reopenTarget.get() == activity) reopenTarget = null;
            if (!activity.hasWindowFocus()) return;
            SharedPreferences prefs = activity.getSharedPreferences(NfRoot.PREFS, 0);
            if (!prefs.getBoolean("res_reopen", false)) return;
            prefs.edit().putBoolean("res_reopen", false).apply();
            show(activity);
        }, 300L);
    }

    static void showPending(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        showPendingDialog(activity, activity, false);
    }

    private static void postShowPendingOverlayWhenSettled(final Context context, final int attempt) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        long until = prefs.getLong("pending_until", 0L);
        if (until <= System.currentTimeMillis()) return;
        if (!overlayConfigSettled(app) && attempt < 30) {
            MAIN.postDelayed(() -> postShowPendingOverlayWhenSettled(context, attempt + 1), 300L);
            return;
        }
        // 悬浮窗面板与确认弹窗分开刷新：先按新分辨率/密度重建策略悬浮面板，再显示确认弹窗
        if (context instanceof NfPowerOverlayService) {
            ((NfPowerOverlayService) context).reopenResolutionOverlayPanel();
        }
        showPendingOverlay(app);
    }

    private static void postReopenOverlayAfterReset(final Context context, final int attempt) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        if (!overlayConfigSettled(app) && attempt < 30) {
            MAIN.postDelayed(() -> postReopenOverlayAfterReset(context, attempt + 1), 250L);
            return;
        }
        if (context instanceof NfPowerOverlayService) {
            ((NfPowerOverlayService) context).reopenResolutionOverlayPanel();
        }
    }

    private static boolean overlayConfigSettled(Context context) {
        try {
            android.util.DisplayMetrics res = context.getResources().getDisplayMetrics();
            if (targetDpi > 0 && res.densityDpi != targetDpi) return false;
            if (targetW > 0 && res.widthPixels != targetW
                    && (targetH <= 0 || res.widthPixels != targetH)) return false;
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    static void showPendingOverlay(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        showPendingDialog(app, null, true);
    }

    private static void showPendingDialog(Context context, Activity host, boolean overlay) {
        SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        final long until = prefs.getLong("pending_until", 0L);
        if (until <= System.currentTimeMillis()) return;
        android.app.Dialog existing = pendingDialog == null ? null : pendingDialog.get();
        if (existing != null && existing.isShowing()) {
            if (pendingDialogUntil == until) return;
            existing.dismiss();
        }
        String size = prefs.getString("pending_size", "");
        String dpi = prefs.getString("pending_dpi", "");
        String sizeTxt = TextUtils.isEmpty(size) || "default".equals(size)
                ? "设备默认" : size.replace("x", "×");
        String dpiTxt = TextUtils.isEmpty(dpi) || "default".equals(dpi) || "0".equals(dpi)
                ? "设备默认" : (dpi + " dpi");
        WorkbenchDialog d = overlay
                ? WorkbenchDialog.overlay(context, "已应用，请确认",
                        sizeTxt + " / " + dpiTxt + " · 仅本次开机生效", WIDTH)
                : new WorkbenchDialog(host, "已应用，请确认",
                        sizeTxt + " / " + dpiTxt + " · 仅本次开机生效", WIDTH);
        d.setCanceledOnTouchOutside(false);
        TextView cd = new TextView(context);
        cd.setText("30 秒未确认将自动恢复\n保留后 10 分钟内，按音量加/减、电源键或息屏都会恢复默认");
        cd.setTextSize(14);
        cd.setTextColor(WorkbenchUi.MUTED);
        cd.setGravity(Gravity.CENTER);
        cd.setIncludeFontPadding(false);
        LinearLayout.LayoutParams cdLp = new LinearLayout.LayoutParams(-1, -2);
        cdLp.setMargins(0, WorkbenchUi.dp(context, 6), 0, WorkbenchUi.dp(context, 10));
        d.body.addView(cd, cdLp);
        final Context app = context.getApplicationContext();
        d.action("立即恢复", false, () -> {
            d.dismiss();
            NfApp.undo(app);
        });
        d.action("保留", true, () -> {
            d.dismiss();
            NfApp.confirm(app);
        });
        d.setOnDismissListener(x -> {
            if (pendingDialog != null && pendingDialog.get() == d) pendingDialog = null;
        });
        pendingDialog = new java.lang.ref.WeakReference<>(d);
        pendingHost = host == null ? null : new java.lang.ref.WeakReference<>(host);
        pendingDialogUntil = until;
        d.show();
        long delay = Math.max(0L, until - System.currentTimeMillis()) + 50L;
        MAIN.postDelayed(() -> { if (aliveDialog(d)) d.dismiss(); }, delay);
    }

    private static boolean aliveDialog(android.app.Dialog d) {
        try { return d != null && d.isShowing(); } catch (Throwable t) { return false; }
    }

    private int dp(float value) {
        return WorkbenchUi.dp(context, value);
    }

    private void toast(String text) {
        final Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (activity == null || (!activity.isFinishing() && !activity.isDestroyed())) {
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
