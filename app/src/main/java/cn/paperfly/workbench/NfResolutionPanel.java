package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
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
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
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
    private static java.lang.ref.WeakReference<Activity> panelHost;
    private static java.lang.ref.WeakReference<Activity> pendingHost;

    private final Context context;
    private final Activity activity;
    private final boolean overlay;
    private final WorkbenchDialog dialog;
    private final EditText edW, edH, edDpi;
    private final CheckBox cbAuto, cbLand;
    private TextView tvRecommend;
    private final TextView curState, tvMin;
    private final View[] cells = new View[NfResolution.N];
    private final TextView[] names = new TextView[NfResolution.N];
    private final TextView[] sizes = new TextView[NfResolution.N];
    private final TextView[] dpis = new TextView[NfResolution.N];

    private int minSide, minDpi = 24;
    private String minSideSrc = "rule";
    private int maxDpi = 1000;
    private double ratio;
    private int physW, physH, physDpi, physShort, physLong;
    private boolean dpiAuto = true, filled, applying, checking;
    private int syncDepth;

    static boolean isShowing() {
        WorkbenchDialog d = panelDialog == null ? null : panelDialog.get();
        return d != null && d.isShowing();
    }

    static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        Activity host = panelHost == null ? null : panelHost.get();
        if (existing != null && existing.isShowing()) {
            if (host == activity) return;
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        NfResolutionPanel panel = new NfResolutionPanel(activity, false);
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelHost = new java.lang.ref.WeakReference<>(activity);
        panel.dialog.show();
        panel.loadState();
        panel.probeLowest(false);
    }

    /** 应用外复用同一套「屏幕策略」完整面板（系统悬浮窗形式），由服务决定挂到菜单队列。 */
    static void showOverlay(Context context, java.util.function.Consumer<WorkbenchDialog> presenter) {
        if (context == null) return;
        Context ui = context instanceof Activity ? context.getApplicationContext() : context;
        WorkbenchDialog existing = panelDialog == null ? null : panelDialog.get();
        if (existing != null && existing.isShowing()) {
            try { existing.dismiss(); } catch (Throwable ignored) {}
        }
        NfResolutionPanel panel = new NfResolutionPanel(ui, true);
        panelDialog = new java.lang.ref.WeakReference<>(panel.dialog);
        panelHost = null;
        if (presenter != null) {
            presenter.accept(panel.dialog);
            if (!panel.dialog.isShowing()) {
                try { panel.dialog.show(); } catch (Throwable ignored) {}
            }
        } else {
            panel.dialog.show();
        }
        panel.loadState();
        panel.probeLowest(false);
    }

    private NfResolutionPanel(Context context, boolean overlay) {
        this.context = context;
        this.activity = context instanceof Activity ? (Activity) context : null;
        this.overlay = overlay || this.activity == null;
        dialog = this.overlay
                ? WorkbenchDialog.overlay(context, "屏幕策略", "系统级 · 修改后立即生效", WIDTH)
                : new WorkbenchDialog(this.activity, "屏幕策略", "系统级 · 修改后立即生效", WIDTH);
        Context c = context;
        LinearLayout body = dialog.body;

        // 顶部盒子：系统级挂机策略（三档单选开关 + 原理/优缺点小字）
        LinearLayout policyCard = WorkbenchUi.column(context);
        policyCard.setBackground(WorkbenchUi.groupCard(context, 14));
        policyCard.setPadding(dp(12), dp(10), dp(12), dp(8));
        LinearLayout policyHead = new LinearLayout(context);
        policyHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView policyTitle = WorkbenchUi.text(context, "系统级挂机策略", 14, WorkbenchUi.INK);
        policyTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        policyHead.addView(policyTitle, new LinearLayout.LayoutParams(0, -2, 1));
        String initialMode = NfScreenStrategy.mode(context);
        final TextView policyState = WorkbenchUi.text(context,
                (NfScreenStrategy.enabled(context) ? "运行中 · " : "已选 · ") + initialMode, 11, WorkbenchUi.MUTED);
        policyHead.addView(policyState, new LinearLayout.LayoutParams(-2, -2));
        policyCard.addView(policyHead, new LinearLayout.LayoutParams(-1, -2));

        final String[] policyLabels = {"A 黑幕假息屏", "B 面板伪息屏", "C 系统真息屏"};
        final String[] policyNames = {"A 黑幕假息屏", "B 面板伪息屏", "C 系统真息屏"};
        final String[] policyDescs = {
                "原理：全屏黑幕 + 亮度 0，不触发系统灭屏。优：稳定不掉线。缺：仍在渲染耗电，双击黑幕退出。",
                "原理：只关物理显示输出，系统保持唤醒。优：屏幕真黑且不掉线。缺：仍在渲染、需 Root，按电源键恢复。",
                "原理：系统级休眠灭屏。优：最省电。缺：会触发系统灭屏，应用可能暂停或掉线。"
        };
        final int initialIndex = NfScreenStrategy.A.equals(initialMode) ? 0
                : (NfScreenStrategy.C.equals(initialMode) ? 2 : 1);
        final TextView policyDesc = WorkbenchUi.text(context,
                policyNames[initialIndex] + "：" + policyDescs[initialIndex], 11, WorkbenchUi.MUTED);
        policyDesc.setLineSpacing(dp(2), 1f);
        policyDesc.setPadding(dp(2), 0, dp(2), dp(2));
        final WorkbenchUi.Choices[] policyChoice = new WorkbenchUi.Choices[1];
        WorkbenchUi.Choices choice = new WorkbenchUi.Choices(context, policyLabels, initialIndex,
                idx -> {
                    if (policyChoice[0] == null) return;
                    applyPolicySelection(idx, policyNames, policyDescs, policyChoice[0], policyState, policyDesc);
                });
        choice.setContentDescription("挂机模式");
        policyChoice[0] = choice;
        LinearLayout.LayoutParams choiceLp = new LinearLayout.LayoutParams(-1, -2);
        choiceLp.setMargins(dp(2), dp(8), dp(2), dp(6));
        policyCard.addView(choice, choiceLp);
        policyCard.addView(policyDesc, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams policyLp = new LinearLayout.LayoutParams(-1, -2);
        policyLp.setMargins(0, 0, 0, dp(8));
        body.addView(policyCard, policyLp);

        // 重要提示：其中「导致触控问题」标红
        String pre = "降低分辨率以减少功耗，但错误的设置会";
        String red = "导致触控问题";
        String post = "，建议在开启USB调试下进行，修改后建议重启工作台";
        String tail = "（30s内不应用恢复默认，10分钟内连按音量减恢复默认）。";
        SpannableStringBuilder hintText = new SpannableStringBuilder(pre + red + post + tail);
        hintText.setSpan(new ForegroundColorSpan(0xffff453a), pre.length(), pre.length() + red.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int tailStart = pre.length() + red.length() + post.length();
        hintText.setSpan(new ForegroundColorSpan(0xffff453a), tailStart, tailStart + tail.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView hint = new TextView(context);
        hint.setText(hintText);
        hint.setTextSize(12);
        hint.setTextColor(WorkbenchUi.MUTED);
        hint.setIncludeFontPadding(false);
        hint.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-1, -2);
        hintLp.setMargins(dp(6), dp(2), dp(6), dp(10));
        body.addView(hint, hintLp);

        // 当前状态卡：物理值 / 当前覆盖值 + 本机下限 + 试探下限
        LinearLayout status = WorkbenchUi.column(context);
        status.setBackground(WorkbenchUi.groupCard(context, 14));
        status.setPadding(dp(12), dp(10), dp(12), dp(10));
        curState = WorkbenchUi.text(context, "读取中…", 12, WorkbenchUi.INK);
        curState.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.addView(curState, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout minRow = new LinearLayout(context);
        minRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams minRowLp = new LinearLayout.LayoutParams(-1, -2);
        minRowLp.topMargin = dp(6);
        tvMin = WorkbenchUi.text(context, "min: —", 11, WorkbenchUi.MUTED);
        minRow.addView(tvMin, new LinearLayout.LayoutParams(0, -2, 1));
        TextView btnProbe = WorkbenchUi.text(context, "试探下限", 11, WorkbenchUi.INK);
        btnProbe.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btnProbe.setPadding(dp(10), dp(5), dp(10), dp(5));
        btnProbe.setBackground(WorkbenchUi.touchBorder(context, WorkbenchUi.TILE, WorkbenchUi.LINE, 10));
        btnProbe.setContentDescription("试探下限");
        btnProbe.setOnClickListener(v -> probeLowest(true));
        minRow.addView(btnProbe);
        status.addView(minRow, minRowLp);
        body.addView(status, new LinearLayout.LayoutParams(-1, -2));

        // 推荐（16:9）+ 横屏比例
        LinearLayout caption = new LinearLayout(context);
        caption.setGravity(Gravity.CENTER_VERTICAL);
        caption.setPadding(dp(6), dp(12), dp(6), dp(6));
        tvRecommend = WorkbenchUi.text(context, "推荐（16:9）", 11, WorkbenchUi.MUTED);
        caption.addView(tvRecommend, new LinearLayout.LayoutParams(0, -2, 1));
        final SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        cbAuto = check("自动比例");
        cbAuto.setChecked(prefs.getBoolean("res_auto_ratio", true));
        caption.addView(cbAuto);
        cbLand = check("横屏比例");
        cbLand.setChecked(prefs.getBoolean("res_land_ratio", false));
        LinearLayout.LayoutParams landLp = new LinearLayout.LayoutParams(-2, -2);
        landLp.leftMargin = dp(10);
        caption.addView(cbLand, landLp);
        updateRecommend();
        body.addView(caption, new LinearLayout.LayoutParams(-1, -2));

        // 4×2 推荐档位
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
            if (r > 0) rowLp.topMargin = dp(6);
            for (int col = 0; col < 4; col++) {
                final int idx = r * 4 + col;
                LinearLayout tile = new LinearLayout(context);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(2), dp(8), dp(2), dp(7));
                tile.setContentDescription(NfResolution.PN[idx] + " " + NfResolution.PS[idx] + "x" + NfResolution.PL[idx]);
                names[idx] = WorkbenchUi.text(context, NfResolution.PN[idx], 12, WorkbenchUi.INK);
                names[idx].setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                names[idx].setGravity(Gravity.CENTER);
                tile.addView(names[idx]);
                sizes[idx] = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
                sizes[idx].setGravity(Gravity.CENTER);
                sizes[idx].setPadding(0, dp(3), 0, 0);
                tile.addView(sizes[idx]);
                dpis[idx] = WorkbenchUi.text(context, "", 10, WorkbenchUi.MUTED);
                dpis[idx].setGravity(Gravity.CENTER);
                dpis[idx].setPadding(0, dp(2), 0, 0);
                tile.addView(dpis[idx]);
                tile.setOnClickListener(v -> pick(idx));
                cells[idx] = tile;
                LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0, -2, 1);
                if (col > 0) tileLp.leftMargin = dp(6);
                row.addView(tile, tileLp);
            }
            body.addView(row, rowLp);
        }

        // 自定义 宽 / 高 / DPI
        LinearLayout inputCard = WorkbenchUi.column(context);
        inputCard.setBackground(WorkbenchUi.groupCard(context, 14));
        inputCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(-1, -2);
        inputLp.topMargin = dp(10);

        LinearLayout whRow = new LinearLayout(context);
        whRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView wLabel = WorkbenchUi.text(context, "宽", 12, WorkbenchUi.MUTED);
        whRow.addView(wLabel, new LinearLayout.LayoutParams(dp(26), -2));
        edW = numInput("宽", 5);
        whRow.addView(edW, new LinearLayout.LayoutParams(0, dp(40), 1));
        TextView hLabel = WorkbenchUi.text(context, "高", 12, WorkbenchUi.MUTED);
        LinearLayout.LayoutParams hLabelLp = new LinearLayout.LayoutParams(dp(26), -2);
        hLabelLp.leftMargin = dp(8);
        whRow.addView(hLabel, hLabelLp);
        edH = numInput("高", 5);
        whRow.addView(edH, new LinearLayout.LayoutParams(0, dp(40), 1));
        inputCard.addView(whRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout dpiRow = new LinearLayout(context);
        dpiRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dpiRowLp = new LinearLayout.LayoutParams(-1, -2);
        dpiRowLp.topMargin = dp(8);
        dpiRow.addView(WorkbenchUi.text(context, "DPI", 12, WorkbenchUi.MUTED),
                new LinearLayout.LayoutParams(dp(34), -2));
        edDpi = numInput("留空=默认", 4);
        dpiRow.addView(edDpi, new LinearLayout.LayoutParams(0, dp(40), 1));
        inputCard.addView(dpiRow, dpiRowLp);

        // 恢复默认 / 应用：放进宽高 DPI 设置盒子内
        LinearLayout actionRow = new LinearLayout(context);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(-1, -2);
        actionRowLp.topMargin = dp(10);
        Button btnReset = WorkbenchUi.button(context, "恢复默认", false);
        btnReset.setTextSize(13);
        btnReset.setMinHeight(dp(44));
        btnReset.setMinimumHeight(dp(44));
        btnReset.setPadding(dp(10), dp(6), dp(10), dp(6));
        Button btnApply = WorkbenchUi.button(context, "应用", true);
        btnApply.setTextSize(13);
        btnApply.setMinHeight(dp(44));
        btnApply.setMinimumHeight(dp(44));
        btnApply.setPadding(dp(10), dp(6), dp(10), dp(6));
        actionRow.addView(btnReset, new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, dp(44), 1);
        applyLp.leftMargin = dp(8);
        actionRow.addView(btnApply, applyLp);
        btnReset.setOnClickListener(v -> resetDefault());
        btnApply.setOnClickListener(v -> confirmAndApply());
        inputCard.addView(actionRow, actionRowLp);

        body.addView(inputCard, inputLp);

        // 屏幕方向三档：系统默认 / 强制横屏 / 强制竖屏
        dialog.divider();
        LinearLayout orientHeader = new LinearLayout(context);
        orientHeader.setGravity(Gravity.CENTER_VERTICAL);
        orientHeader.setPadding(dp(6), 0, dp(6), dp(6));
        orientHeader.addView(WorkbenchUi.text(context, "屏幕方向", 12, WorkbenchUi.MUTED),
                new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(orientHeader, new LinearLayout.LayoutParams(-1, -2));
        android.graphics.drawable.Drawable[] orientIcons = new android.graphics.drawable.Drawable[]{
                context.getDrawable(R.drawable.nf_ic_orient_system),
                context.getDrawable(R.drawable.nf_ic_orient_landscape),
                context.getDrawable(R.drawable.nf_ic_orient_portrait)};
        int initialOrient = NfScreenStrategy.orientMode(context);
        if (initialOrient < 0 || initialOrient > 2) initialOrient = 0;
        final WorkbenchUi.Choices orient =
                new WorkbenchUi.Choices(context, new String[]{"系统默认", "强制横屏", "强制竖屏"}, initialOrient,
                        this::applyOrientation, orientIcons);
        orient.setContentDescription("屏幕方向");
        body.addView(orient, new LinearLayout.LayoutParams(-1, -2));

        String hintA = "强制横竖屏需要";
        String link = "无障碍权限";
        String hintB = "，点击手动获取";
        SpannableStringBuilder osText = new SpannableStringBuilder(hintA + link + hintB);
        osText.setSpan(new ClickableSpan() {
            @Override public void onClick(View widget) { openAccessibilitySettings(); }
            @Override public void updateDrawState(TextPaint ds) {
                super.updateDrawState(ds);
                ds.setColor(WorkbenchUi.ACCENT);
                ds.setUnderlineText(true);
            }
        }, hintA.length(), hintA.length() + link.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView orientHint = new TextView(context);
        orientHint.setText(osText);
        orientHint.setTextSize(11);
        orientHint.setTextColor(WorkbenchUi.MUTED);
        orientHint.setIncludeFontPadding(false);
        orientHint.setMovementMethod(LinkMovementMethod.getInstance());
        orientHint.setHighlightColor(0x00000000);
        orientHint.setPadding(dp(6), dp(8), dp(6), dp(2));
        body.addView(orientHint, new LinearLayout.LayoutParams(-1, -2));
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

        // 点右上角 X 直接关闭菜单；不再自动返回父级面板。
        render();
        renderMin();
    }

    private CheckBox check(String label) {
        CheckBox box = new CheckBox(context);
        box.setText(label);
        box.setTextSize(12);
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
        e.setTextSize(14);
        e.setTextColor(WorkbenchUi.INK);
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(9), 0, dp(9), 0);
        e.setBackground(WorkbenchUi.field(context, 10));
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

    private void loadState() {
        curState.setText("读取中…");
        new Thread(() -> {
            final NfResolution.State st = NfResolution.read();
            MAIN.post(() -> {
                if (!alive()) return;
                if (!st.ok) {
                    curState.setText("无法读取（需要先激活 Root 或 ADB）");
                    return;
                }
                curState.setText(NfResolution.describe(st));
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
        new Thread(() -> {
            final NfResolution.Min m = NfResolution.probe(context, force);
            MAIN.post(() -> {
                if (!alive()) return;
                applyMin(m);
                if (force) toast(m.side > 0 ? ("本机下限：" + m.side + " · dpi≥" + m.dpi)
                        : "探测失败（需要先激活 Root 或 ADB）");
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

    private void renderMin() {
        if (minSide > 0 && minDpi > 0) {
            tvMin.setText("min:" + minSide + "×" + minSide + " @" + minDpi + "dpi");
        } else if (minSide > 0) {
            tvMin.setText("min:" + minSide + "×" + minSide);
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
        if (tvRecommend == null || cbAuto == null) return;
        boolean swap = cbLand != null && cbLand.isChecked();
        if (cbAuto.isChecked()) {
            String val;
            if (physShort > 0 && physLong > 0) {
                int g = gcd(physShort, physLong);
                int a = physShort / g, b = physLong / g;
                if (Math.max(a, b) <= 32) {
                    val = swap ? (b + ":" + a) : (a + ":" + b);
                } else {
                    String rs = String.format("%.2f", ratio);
                    val = swap ? (rs + ":1") : ("1:" + rs);
                }
            } else if (ratio > 0) {
                String r = String.format("%.2f", ratio);
                val = swap ? (r + ":1") : ("1:" + r);
            } else {
                val = "—";
            }
            tvRecommend.setText("默认比例:" + val);
        } else {
            tvRecommend.setText(swap ? "视频比例:16:9" : "视频比例:9:16");
        }
    }

    private void applyOrientation(int value) {
        final String msg = value == 0 ? "已恢复系统默认方向" : (value == 1 ? "已强制横屏" : "已强制竖屏");
        new Thread(() -> {
            NfScreenStrategy.applyOrientation(context, value);
            toast(msg);
        }, "nf-orient-set").start();
    }

    private void applyPolicySelection(int index, String[] names, String[] descs,
                                      WorkbenchUi.Choices choices, TextView state, TextView desc) {
        String code = index == 0 ? NfScreenStrategy.A : (index == 1 ? NfScreenStrategy.B : NfScreenStrategy.C);
        NfScreenStrategy.setMode(context, code);
        boolean on = NfScreenStrategy.enabled(context);
        state.setText((on ? "运行中 · " : "已选 · ") + code);
        desc.setText(names[index] + "：" + descs[index]);
        if (on) NfHangService.start(context);
        toast("已选择 " + names[index]);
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
                    ? WorkbenchUi.touchBorder(context, 0x2af2f4f7, WorkbenchUi.ACCENT, 12)
                    : WorkbenchUi.touchBorder(context, WorkbenchUi.GROUP, 0x18ffffff, 12));
        }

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
        if (w.length() > 0) {
            prefs.edit().putBoolean("res_draft_valid", true)
                    .putString("res_draft_w", w).putString("res_draft_h", h)
                    .putString("res_draft_d", d)
                    .putBoolean("res_draft_dpi_auto", dpiAuto)
                    .putBoolean("res_auto_ratio", cbAuto.isChecked())
                    .putBoolean("res_land_ratio", cbLand.isChecked())
                    .putBoolean("res_reopen", true).apply();
        } else {
            prefs.edit().remove("res_draft_valid")
                    .putBoolean("res_auto_ratio", cbAuto.isChecked())
                    .putBoolean("res_land_ratio", cbLand.isChecked())
                    .putBoolean("res_reopen", true).apply();
        }
        applyResolutionAndFollowUp(size, dpi);
    }

    private void applyResolutionAndFollowUp(final String size, final String dpi) {
        if (dialog.isShowing()) dialog.dismiss();
        if (!overlay && activity != null) {
            final Activity a = activity;
            a.getWindow().getDecorView().post(() -> {
                NfApp.applyResolution(a, size, dpi);
                MAIN.postDelayed(() -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    onHostResume(a);
                }, 900L);
            });
        } else {
            final Context app = context.getApplicationContext();
            MAIN.post(() -> {
                NfApp.applyResolution(app, size, dpi);
                MAIN.postDelayed(() -> postShowPendingOverlayWhenSettled(app, 0), 900L);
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
                doResetDefault();
            });
        }, "nf-res-check").start();
    }

    private void doResetDefault() {
        applying = true;
        beginApplyTarget(physW, physH, physDpi);
        context.getSharedPreferences(NfRoot.PREFS, 0).edit()
                .remove("res_draft_valid")
                .putBoolean("res_auto_ratio", cbAuto.isChecked())
                .putBoolean("res_land_ratio", cbLand.isChecked())
                .putBoolean("res_reopen", true).apply();
        applyResolutionAndFollowUp("", "");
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
        SharedPreferences prefs = context.getSharedPreferences(NfRoot.PREFS, 0);
        long until = prefs.getLong("pending_until", 0L);
        if (until <= System.currentTimeMillis()) return;
        if (!overlayConfigSettled(context) && attempt < 30) {
            MAIN.postDelayed(() -> postShowPendingOverlayWhenSettled(context, attempt + 1), 300L);
            return;
        }
        showPendingOverlay(context);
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
                        "已应用 " + sizeTxt + " / " + dpiTxt + "，确认后重启仍生效", WIDTH)
                : new WorkbenchDialog(host, "已应用，请确认",
                        "已应用 " + sizeTxt + " / " + dpiTxt + "，确认后重启仍生效", WIDTH);
        d.setCanceledOnTouchOutside(false);
        TextView cd = new TextView(context);
        cd.setText("30 秒内不确认将自动恢复默认");
        cd.setTextSize(16);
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
            MAIN.post(() -> Toast.makeText(app, "已保留：重启后仍然生效", Toast.LENGTH_SHORT).show());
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
