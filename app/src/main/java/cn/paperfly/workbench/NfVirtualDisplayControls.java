package cn.paperfly.workbench;

import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 虚拟屏分辨率/DPI 的抽屉内容：全局默认规格与单应用局部分辨率共用同一套控件。
 * 参数与对勾项对齐物理屏「分辨率与屏幕方向」面板，档位增加 90P / 72P / 54P / 1P。
 */
final class NfVirtualDisplayControls {
    final LinearLayout view;
    private final Context context;
    private final boolean global;
    private final String component;
    private final int userId;
    private final Runnable onApplied;
    private NfVirtualDisplay.Config draft;
    private boolean syncing, dpiAuto;
    private EditText edW, edH, edDpi;
    private CheckBox cbAuto, cbLand, cbFollow;
    private final LinearLayout[] tileViews = new LinearLayout[NfVirtualDisplay.COUNT];
    private final TextView[] names = new TextView[NfVirtualDisplay.COUNT];
    private final TextView[] sizes = new TextView[NfVirtualDisplay.COUNT];
    private final TextView[] dpis = new TextView[NfVirtualDisplay.COUNT];
    private final TextView status;
    private final TextView error;

    NfVirtualDisplayControls(Context context, boolean global, String component, int userId, Runnable onApplied) {
        this.context = context;
        this.global = global;
        this.component = component;
        this.userId = userId;
        this.onApplied = onApplied;
        this.draft = global ? NfVirtualDisplay.global(context)
                : NfVirtualDisplay.draftForApp(context, component, userId);
        if (draft.isAuto) {
            dpiAuto = true;
        } else if (draft.zero()) {
            dpiAuto = false;
        } else {
            dpiAuto = draft.dpi == NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
        }
        view = WorkbenchUi.column(context);
        view.setPadding(dp(2), 0, dp(2), dp(2));

        // 推荐（16:9）+ 自动比例 / 横屏比例
        LinearLayout caption = new LinearLayout(context);
        caption.setGravity(Gravity.CENTER_VERTICAL);
        caption.setPadding(dp(2), dp(4), dp(2), dp(4));
        TextView rec = WorkbenchUi.text(context, "推荐（16:9）", 11, WorkbenchUi.MUTED);
        caption.addView(rec, new LinearLayout.LayoutParams(0, -2, 1));
        cbAuto = new CheckBox(context);
        cbAuto.setText("自动比例");
        cbAuto.setTextSize(11);
        cbAuto.setTextColor(WorkbenchUi.MUTED_READABLE);
        cbAuto.setButtonTintList(android.content.res.ColorStateList.valueOf(WorkbenchUi.ACCENT));
        cbAuto.setPadding(0, 0, 0, 0);
        cbAuto.setMinWidth(0);
        cbAuto.setMinimumWidth(0);
        cbAuto.setChecked(draft.autoRatio);
        caption.addView(cbAuto);
        view.addView(caption, new LinearLayout.LayoutParams(-1, -2));

        // 方向：自动跟随应用/工作台横竖屏；取消自动后可手动勾选横屏比例
        LinearLayout orientRow = new LinearLayout(context);
        orientRow.setGravity(Gravity.CENTER_VERTICAL);
        orientRow.setPadding(dp(2), 0, dp(2), dp(4));
        TextView orientLabel = WorkbenchUi.text(context, "方向", 11, WorkbenchUi.MUTED);
        orientRow.addView(orientLabel, new LinearLayout.LayoutParams(0, -2, 1));
        cbFollow = new CheckBox(context);
        cbFollow.setText("自动方向");
        cbFollow.setTextSize(11);
        cbFollow.setTextColor(WorkbenchUi.MUTED_READABLE);
        cbFollow.setButtonTintList(android.content.res.ColorStateList.valueOf(WorkbenchUi.ACCENT));
        cbFollow.setPadding(0, 0, 0, 0);
        cbFollow.setMinWidth(0);
        cbFollow.setMinimumWidth(0);
        cbFollow.setChecked(draft.followOrientation);
        orientRow.addView(cbFollow);
        cbLand = new CheckBox(context);
        cbLand.setText("横屏比例");
        cbLand.setTextSize(11);
        cbLand.setTextColor(WorkbenchUi.MUTED_READABLE);
        cbLand.setButtonTintList(android.content.res.ColorStateList.valueOf(WorkbenchUi.ACCENT));
        cbLand.setPadding(0, 0, 0, 0);
        cbLand.setMinWidth(0);
        cbLand.setMinimumWidth(0);
        cbLand.setChecked(draft.landRatio);
        LinearLayout.LayoutParams landLp = new LinearLayout.LayoutParams(-2, -2);
        landLp.leftMargin = dp(8);
        orientRow.addView(cbLand, landLp);
        view.addView(orientRow, new LinearLayout.LayoutParams(-1, -2));

        // 4×3 档位卡（12 档）
        for (int r = 0; r < 3; r++) {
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
                tile.setBackground(WorkbenchUi.touch(context, 0x10ffffff, 10));
                tile.setClickable(true);
                tile.setFocusable(true);
                tile.setContentDescription(NfVirtualDisplay.NAMES[idx] + " 虚拟屏档位");
                names[idx] = WorkbenchUi.text(context, NfVirtualDisplay.NAMES[idx], 10, WorkbenchUi.INK);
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
                tile.setOnClickListener(v -> pickPreset(idx));
                tileViews[idx] = tile;
                LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0, -2, 1);
                if (col > 0) tileLp.leftMargin = dp(4);
                row.addView(tile, tileLp);
            }
            view.addView(row, rowLp);
        }

        // 自定义宽 / 高 / DPI
        LinearLayout custom = new LinearLayout(context);
        custom.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams customLp = new LinearLayout.LayoutParams(-1, -2);
        customLp.topMargin = dp(6);
        edW = numInput("宽", 5);
        edH = numInput("高", 5);
        edDpi = numInput("DPI", 4);
        custom.addView(field("宽", edW, 0));
        custom.addView(field("高", edH, dp(4)));
        custom.addView(field("DPI", edDpi, dp(4)));
        view.addView(custom, customLp);

        status = WorkbenchUi.text(context, "", 11, WorkbenchUi.MUTED_READABLE);
        status.setPadding(dp(2), dp(7), dp(2), 0);
        view.addView(status, new LinearLayout.LayoutParams(-1, -2));
        error = WorkbenchUi.text(context, "请输入 2–4096 宽 / 高，1–1000 DPI", 11, 0xffff7b72);
        error.setPadding(dp(2), dp(3), dp(2), 0);
        error.setVisibility(View.GONE);
        view.addView(error, new LinearLayout.LayoutParams(-1, -2));

        Button btnAuto = WorkbenchUi.button(context, global ? "自动（恢复默认）" : "自动（跟随全局）", false);
        Button btnApply = WorkbenchUi.button(context, "应用", true);
        btnAuto.setTextSize(12);
        btnApply.setTextSize(12);
        btnAuto.setMinHeight(dp(36));
        btnAuto.setMinimumHeight(dp(36));
        btnApply.setMinHeight(dp(36));
        btnApply.setMinimumHeight(dp(36));
        LinearLayout actions = new LinearLayout(context);
        actions.setPadding(0, dp(7), 0, 0);
        actions.addView(btnAuto, new LinearLayout.LayoutParams(0, dp(38), 1));
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, dp(38), 1);
        applyLp.leftMargin = dp(6);
        actions.addView(btnApply, applyLp);
        view.addView(actions, new LinearLayout.LayoutParams(-1, -2));

        btnAuto.setOnClickListener(v -> {
            if (global) NfVirtualDisplay.setGlobalAuto(context);
            else NfVirtualDisplay.clearOverride(context, component, userId);
            StageActivity.notifyNfDisplayChanged(global ? null : component, global ? -1 : userId);
            toast("已恢复" + (global ? "自动（默认）" : "自动（跟随全局）"));
            if (onApplied != null) onApplied.run();
        });
        btnApply.setOnClickListener(v -> apply());

        cbAuto.setOnCheckedChangeListener((b, on) -> {
            if (syncing) return;
            draft.isAuto = false;
            draft.presetId = NfVirtualDisplay.PRESET_CUSTOM;
            draft.autoRatio = on;
            if (!draft.zero() && on) keepAutoRatio();
            render();
        });
        cbFollow.setOnCheckedChangeListener((b, on) -> {
            if (syncing) return;
            draft.isAuto = false;
            draft.followOrientation = on;
            if (on && !draft.zero()) {
                boolean land = NfVirtualDisplay.autoLandscape(context, global ? null : component);
                draft.landRatio = land;
                if ((land && draft.w < draft.h) || (!land && draft.w > draft.h)) {
                    int t = draft.w;
                    draft.w = draft.h;
                    draft.h = t;
                }
                if (dpiAuto) draft.dpi = NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
            }
            render();
        });
        cbLand.setOnCheckedChangeListener((b, on) -> {
            if (syncing) return;
            if (cbFollow != null && cbFollow.isChecked()) {
                syncing = true;
                cbLand.setChecked(draft.landRatio);
                syncing = false;
                return;
            }
            draft.isAuto = false;
            draft.followOrientation = false;
            draft.presetId = NfVirtualDisplay.PRESET_CUSTOM;
            draft.landRatio = on;
            if (!draft.zero()) {
                if ((on && draft.w < draft.h) || (!on && draft.w > draft.h)) {
                    int t = draft.w;
                    draft.w = draft.h;
                    draft.h = t;
                }
                if (dpiAuto) draft.dpi = NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
            }
            render();
        });
        bindInput(edW, 0);
        bindInput(edH, 1);
        bindInput(edDpi, 2);
        fillInputs();
        renderTiles();
        renderStatus();
    }

    private LinearLayout field(String label, EditText input, int leftMargin) {
        LinearLayout box = WorkbenchUi.column(context);
        TextView name = WorkbenchUi.text(context, label, 10, WorkbenchUi.MUTED);
        name.setPadding(dp(2), 0, 0, dp(2));
        box.addView(name);
        box.addView(input, new LinearLayout.LayoutParams(-1, dp(36)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = leftMargin;
        box.setLayoutParams(lp);
        return box;
    }

    private EditText numInput(String hint, int maxLen) {
        EditText ed = new EditText(context);
        ed.setSingleLine(true);
        ed.setInputType(InputType.TYPE_CLASS_NUMBER);
        ed.setImeOptions(EditorInfo.IME_ACTION_DONE);
        ed.setTextSize(13);
        ed.setTextColor(WorkbenchUi.INK);
        ed.setHintTextColor(WorkbenchUi.MUTED);
        ed.setHint(hint);
        ed.setGravity(Gravity.CENTER_VERTICAL);
        ed.setBackground(WorkbenchUi.field(context, 9));
        ed.setPadding(dp(8), 0, dp(8), 0);
        ed.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(maxLen)});
        return ed;
    }

    private void bindInput(EditText ed, int kind) {
        ed.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (syncing) return;
                error.setVisibility(View.GONE);
                draft.isAuto = false;
                draft.presetId = NfVirtualDisplay.PRESET_CUSTOM;
                if (draft.followOrientation) {
                    // 手动输入宽高后按输入值精确生效，不再自动交换方向。
                    draft.followOrientation = false;
                    boolean old = syncing;
                    syncing = true;
                    if (cbFollow != null) cbFollow.setChecked(false);
                    syncing = old;
                }
                int v = parseInt(s == null ? "" : s.toString());
                if (kind == 0) {
                    draft.w = v;
                    if (draft.autoRatio && v > 0) {
                        draft.h = Math.max(1, Math.round(v * (draft.landRatio ? 9f / 16f : 16f / 9f)));
                        setText(edH, String.valueOf(draft.h));
                        if (dpiAuto && draft.h > 0) {
                            draft.dpi = NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
                            setText(edDpi, String.valueOf(draft.dpi));
                        }
                    }
                } else if (kind == 1) {
                    draft.h = v;
                    if (draft.autoRatio && v > 0) {
                        draft.w = Math.max(1, Math.round(v * (draft.landRatio ? 16f / 9f : 9f / 16f)));
                        setText(edW, String.valueOf(draft.w));
                        if (dpiAuto) {
                            draft.dpi = NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
                            setText(edDpi, String.valueOf(draft.dpi));
                        }
                    }
                } else {
                    draft.dpi = v;
                    dpiAuto = false;
                }
                if (draft.w > 0 && draft.h > 0) {
                    boolean land = draft.w > draft.h;
                    draft.landRatio = land;
                    boolean old = syncing;
                    syncing = true;
                    if (cbLand != null) cbLand.setChecked(land);
                    syncing = old;
                }
                renderTiles();
                renderStatus();
            }
        });
    }

    private void render() {
        fillInputs();
        renderTiles();
        renderStatus();
    }

    private void pickPreset(int idx) {
        boolean follow = cbFollow != null && cbFollow.isChecked();
        boolean land = follow ? NfVirtualDisplay.autoLandscape(context, global ? null : component)
                : (cbLand != null && cbLand.isChecked());
        boolean auto = cbAuto != null && cbAuto.isChecked();
        if (idx == NfVirtualDisplay.ZERO_INDEX) {
            draft = NfVirtualDisplay.preset(idx, auto, land);
            draft.followOrientation = follow;
            dpiAuto = false;
        } else {
            NfVirtualDisplay.Config p = NfVirtualDisplay.preset(idx, auto, land);
            draft.isAuto = false;
            draft.presetId = p.presetId;
            draft.w = p.w;
            draft.h = p.h;
            draft.dpi = p.dpi;
            draft.autoRatio = auto;
            draft.landRatio = land;
            draft.followOrientation = follow;
            dpiAuto = true;
        }
        fillInputs();
        renderTiles();
        renderStatus();
    }

    private void keepAutoRatio() {
        if (draft.isAuto || draft.zero() || draft.w <= 0) return;
        draft.h = Math.max(1, Math.round(draft.w * (draft.landRatio ? 9f / 16f : 16f / 9f)));
        if (dpiAuto) draft.dpi = NfVirtualDisplay.dpiFor(Math.min(draft.w, draft.h));
        fillInputs();
    }

    private void fillInputs() {
        syncing = true;
        if (cbAuto != null) {
            cbAuto.setChecked(draft.autoRatio);
            cbAuto.setEnabled(!draft.zero());
            cbAuto.setAlpha(draft.zero() ? 0.45f : 1f);
        }
        if (cbFollow != null) {
            cbFollow.setChecked(draft.followOrientation);
            cbFollow.setEnabled(!draft.zero());
            cbFollow.setAlpha(draft.zero() ? 0.45f : 1f);
        }
        if (cbLand != null) {
            cbLand.setChecked(draft.landRatio);
            boolean landEnabled = !draft.zero() && !draft.followOrientation;
            cbLand.setEnabled(landEnabled);
            cbLand.setAlpha(landEnabled ? 1f : 0.45f);
        }
        boolean zero = draft.zero();
        edW.setEnabled(!zero);
        edH.setEnabled(!zero);
        edDpi.setEnabled(!zero);
        int shownW = zero ? NfVirtualDisplay.MINIMAL_SIDE : draft.w;
        int shownH = zero ? NfVirtualDisplay.MINIMAL_SIDE : draft.h;
        int shownDpi = zero ? NfVirtualDisplay.MINIMAL_DPI : draft.dpi;
        edW.setText(shownW > 0 ? String.valueOf(shownW) : "");
        edH.setText(shownH > 0 ? String.valueOf(shownH) : "");
        edDpi.setText(shownDpi > 0 ? String.valueOf(shownDpi) : "");
        syncing = false;
    }

    private void renderTiles() {
        int sel = draft.isAuto ? -1 : NfVirtualDisplay.indexOfId(draft.presetId);
        boolean zeroSel = !draft.isAuto && draft.zero();
        for (int i = 0; i < NfVirtualDisplay.COUNT; i++) {
            boolean selected = i == sel || (zeroSel && i == NfVirtualDisplay.ZERO_INDEX);
            String name = (selected ? "✓ " : "") + NfVirtualDisplay.NAMES[i];
            names[i].setText(name);
            names[i].setTextColor(selected ? WorkbenchUi.INK : WorkbenchUi.INK);
            tileViews[i].setBackground(selected
                    ? WorkbenchUi.touchBorder(context, 0x3affffff, WorkbenchUi.ACCENT, 10)
                    : WorkbenchUi.touch(context, 0x10ffffff, 10));
            boolean land = cbFollow != null && cbFollow.isChecked()
                    ? NfVirtualDisplay.autoLandscape(context, global ? null : component)
                    : (cbLand != null && cbLand.isChecked());
            int s = NfVirtualDisplay.SHORT_SIDE[i], l = NfVirtualDisplay.LONG_SIDE[i];
            sizes[i].setText((land ? l : s) + "×" + (land ? s : l));
            int dpi = NfVirtualDisplay.dpiFor(s);
            dpis[i].setText(dpi + " dpi");
            sizes[i].setTextColor(selected ? WorkbenchUi.ACCENT : WorkbenchUi.MUTED);
            dpis[i].setTextColor(selected ? WorkbenchUi.ACCENT : WorkbenchUi.MUTED);
        }
    }

    private void renderStatus() {
        String text;
        if (draft.isAuto) text = global ? "当前：自动（恢复默认，跟随原版自适应）" : "当前：自动（跟随全局）";
        else text = "当前选择：" + NfVirtualDisplay.specSummary(draft)
                    + (draft.followOrientation ? " · 自动方向" : "");
        status.setText(text);
        status.setTextColor(draft.isAuto ? WorkbenchUi.MUTED_READABLE : WorkbenchUi.ACCENT);
    }

    private void apply() {
        error.setVisibility(View.GONE);
        if (draft.isAuto) {
            toast(global ? "当前为自动（恢复默认）" : "当前为自动（跟随全局）");
            if (onApplied != null) onApplied.run();
            return;
        }
        if (draft.zero()) {
            draft.presetId = NfVirtualDisplay.IDS[NfVirtualDisplay.ZERO_INDEX];
            draft.w = NfVirtualDisplay.MINIMAL_SIDE;
            draft.h = NfVirtualDisplay.MINIMAL_SIDE;
            draft.dpi = NfVirtualDisplay.MINIMAL_DPI;
        } else if (!NfVirtualDisplay.valid(draft.w, draft.h, draft.dpi)) {
            error.setText("请输入 2–4096 宽 / 高，1–1000 DPI");
            error.setVisibility(View.VISIBLE);
            return;
        }
        if (global) NfVirtualDisplay.saveGlobal(context, draft);
        else NfVirtualDisplay.saveOverride(context, component, userId, draft);
        StageActivity.notifyNfDisplayChanged(global ? null : component, global ? -1 : userId);
        toast("已应用：" + NfVirtualDisplay.specSummary(draft));
        if (onApplied != null) onApplied.run();
    }

    private void setText(EditText ed, String value) {
        if (ed == null) return;
        boolean old = syncing;
        syncing = true;
        if (!value.contentEquals(ed.getText() == null ? "" : ed.getText())) ed.setText(value);
        syncing = old;
    }

    private static int parseInt(String s) {
        if (s == null || s.trim().isEmpty()) return 0;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private int dp(float value) {
        return WorkbenchUi.dp(context, value);
    }

    private void toast(String msg) {
        Toast.makeText(context.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
    }
}