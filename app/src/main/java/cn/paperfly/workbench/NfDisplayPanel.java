package cn.paperfly.workbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 「本应用虚拟屏与显示设置」：球状菜单的「显示设置」与应用二级菜单的同一入口。
 * 顶部图标/名称可编辑；中间两个抽屉（虚拟屏分辨率、虚拟屏边框与文本）默认收起；
 * 底部是「恢复默认设置」，一次重置名称、图标、边框、文本与局部虚拟屏分辨率。
 */
final class NfDisplayPanel {
    private static final int WIDTH = 440;
    private static final int[] COLORS = {
            0xffffffff, 0xff111418, 0xffff5f57, 0xffff9f0a, 0xffffd60a,
            0xff30d158, 0xff64d2ff, 0xff0a84ff, 0xffbf5af2, 0xffff375f
    };

    private NfDisplayPanel() {}

    static void show(Activity activity, String component, int userId, String pkg) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context app = activity.getApplicationContext();
        final String realPkg = pkg != null && !pkg.isEmpty() ? pkg : NfPanels.packageOf(component);
        final String scopeName = userId == 0 ? "主空间" : NfOverrides.spaceLabel(app, userId, null);
        final String appName = NfOverrides.label(app, realPkg, userId, NfPanels.rawAppLabel(activity, realPkg));
        final String subtitle = "仅对 " + appName + " · " + scopeName + " 生效 · 未设置项跟随全局";
        final WorkbenchDialog dialog = new WorkbenchDialog(activity, "本应用虚拟屏与显示设置", subtitle, WIDTH);

        final NfPanels.AppHeader header = new NfPanels.AppHeader(activity, dialog, component, userId, null,
                () -> show(activity, component, userId, realPkg));
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(-1, -2);
        headLp.setMargins(WorkbenchUi.dp(activity, 4), 0, WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 6));
        dialog.body.addView(header.view, headLp);

        // 虚拟屏号与 scrcpy 连接命令（只读，点击复制）
        final TextView nfDisplayIdText = WorkbenchUi.text(activity, "未打开 · —", 12, WorkbenchUi.MUTED);
        nfDisplayIdText.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        final TextView nfScrcpyCommand = WorkbenchUi.text(activity, "", 12, WorkbenchUi.ACCENT);
        nfScrcpyCommand.setTypeface(Typeface.MONOSPACE);
        nfScrcpyCommand.setSingleLine(true);
        nfScrcpyCommand.setEllipsize(TextUtils.TruncateAt.END);

        LinearLayout infoCard = WorkbenchUi.column(activity);
        infoCard.setBackground(WorkbenchUi.groupCard(activity, 14));
        infoCard.setPadding(WorkbenchUi.dp(activity, 10), WorkbenchUi.dp(activity, 7),
                WorkbenchUi.dp(activity, 10), WorkbenchUi.dp(activity, 7));
        LinearLayout idRow = new LinearLayout(activity);
        idRow.setGravity(Gravity.CENTER_VERTICAL);
        idRow.setPadding(WorkbenchUi.dp(activity, 2), WorkbenchUi.dp(activity, 3),
                WorkbenchUi.dp(activity, 2), WorkbenchUi.dp(activity, 3));
        TextView idLabel = WorkbenchUi.text(activity, "虚拟屏号", 12, WorkbenchUi.INK);
        idLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        idRow.addView(idLabel, new LinearLayout.LayoutParams(0, -2, 1));
        idRow.addView(nfDisplayIdText, new LinearLayout.LayoutParams(-2, -2));
        infoCard.addView(idRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout cmdRow = new LinearLayout(activity);
        cmdRow.setOrientation(LinearLayout.VERTICAL);
        cmdRow.setPadding(WorkbenchUi.dp(activity, 8), WorkbenchUi.dp(activity, 7),
                WorkbenchUi.dp(activity, 8), WorkbenchUi.dp(activity, 7));
        cmdRow.setBackground(WorkbenchUi.touch(activity, 0x0cffffff, 10));
        cmdRow.setClickable(true);
        cmdRow.setFocusable(true);
        LinearLayout cmdTitleRow = new LinearLayout(activity);
        cmdTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView cmdTitle = WorkbenchUi.text(activity, "复制 scrcpy 启动参数", 11, WorkbenchUi.MUTED);
        cmdTitleRow.addView(cmdTitle, new LinearLayout.LayoutParams(0, -2, 1));
        TextView copyHint = WorkbenchUi.text(activity, "点击复制", 10, WorkbenchUi.MUTED);
        cmdTitleRow.addView(copyHint, new LinearLayout.LayoutParams(-2, -2));
        cmdRow.addView(cmdTitleRow, new LinearLayout.LayoutParams(-1, -2));
        nfScrcpyCommand.setPadding(0, WorkbenchUi.dp(activity, 3), 0, 0);
        cmdRow.addView(nfScrcpyCommand, new LinearLayout.LayoutParams(-1, -2));
        infoCard.addView(cmdRow, new LinearLayout.LayoutParams(-1, -2));

        final int[] shownDisplayId = {-1};
        final Runnable refreshDisplayInfo = () -> {
            int id = StageActivity.nfDisplayIdFor(component, userId);
            shownDisplayId[0] = id;
            if (id >= 0) {
                nfDisplayIdText.setText("#" + id + "（运行中）");
                nfDisplayIdText.setTextColor(WorkbenchUi.ACCENT);
                String cmd = "scrcpy.exe --display-id=" + id;
                nfScrcpyCommand.setText(cmd);
                nfScrcpyCommand.setTextColor(WorkbenchUi.INK);
                cmdRow.setAlpha(1f);
                cmdRow.setContentDescription("复制 scrcpy 启动参数 " + cmd);
            } else {
                nfDisplayIdText.setText("未打开 · —");
                nfDisplayIdText.setTextColor(WorkbenchUi.MUTED);
                nfScrcpyCommand.setText("应用未打开，暂无虚拟屏号");
                nfScrcpyCommand.setTextColor(WorkbenchUi.MUTED);
                cmdRow.setAlpha(0.6f);
                cmdRow.setContentDescription("应用未打开，暂无虚拟屏号");
            }
        };
        refreshDisplayInfo.run();
        cmdRow.setOnClickListener(v -> {
            refreshDisplayInfo.run();
            int id = shownDisplayId[0];
            if (id < 0) {
                Toast.makeText(app, "应用未打开，暂无虚拟屏号", Toast.LENGTH_SHORT).show();
                return;
            }
            String cmd = "scrcpy.exe --display-id=" + id;
            try {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    ClipData clip = ClipData.newPlainText("scrcpy", cmd);
                    if (Build.VERSION.SDK_INT >= 33) {
                        // 标记敏感内容，避免部分 ROM 的剪贴板浮层预览在极小分辨率配置下崩溃；剪贴板正文仍可正常粘贴。
                        PersistableBundle extras = new PersistableBundle();
                        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                        clip.getDescription().setExtras(extras);
                    }
                    cm.setPrimaryClip(clip);
                }
                Toast.makeText(app, "已复制：" + cmd, Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(app, "复制失败", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(-1, -2);
        infoLp.setMargins(WorkbenchUi.dp(activity, 4), 0, WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 6));
        dialog.body.addView(infoCard, infoLp);

        final TextView vdSub = new TextView(activity);
        vdSub.setTextSize(11);
        vdSub.setTextColor(WorkbenchUi.MUTED);
        vdSub.setSingleLine(true);
        vdSub.setEllipsize(TextUtils.TruncateAt.END);
        final TextView apSub = new TextView(activity);
        apSub.setTextSize(11);
        apSub.setTextColor(WorkbenchUi.MUTED);
        apSub.setSingleLine(true);
        apSub.setEllipsize(TextUtils.TruncateAt.END);

        final Drawer vdDrawer = new Drawer(activity, WorkbenchIcon.Kind.DISPLAY, "虚拟屏分辨率", vdSub,
                onApplied -> new NfVirtualDisplayControls(activity, false, component, userId,
                        () -> {
                            onApplied.run();
                        }).view);
        final Drawer apDrawer = new Drawer(activity, WorkbenchIcon.Kind.PEN, "虚拟屏边框与文本", apSub,
                onApplied -> buildRailStyleBody(activity, component, userId, apSub));
        vdDrawer.onChanged = () -> {
            vdSub.setText("当前：" + NfVirtualDisplay.statusShort(activity, component, userId) + " · 点击展开（默认收起）");
        };
        apDrawer.onChanged = () -> {
            apSub.setText(NfDisplayPanel.railStyleSummary(app, component, userId) + " · 点击展开（默认收起）");
        };
        dialog.body.addView(vdDrawer.view);
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(-1, -2);
        apLp.setMargins(WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 6),
                WorkbenchUi.dp(activity, 4), WorkbenchUi.dp(activity, 4));
        dialog.body.addView(apDrawer.view, apLp);

        final Runnable refresh = () -> {
            vdDrawer.onChanged.run();
            apDrawer.onChanged.run();
        };
        refresh.run();

        View line = new View(activity);
        line.setBackgroundColor(WorkbenchUi.LINE);
        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(-1, Math.max(1, WorkbenchUi.dp(activity, 0.65f)));
        lineLp.setMargins(WorkbenchUi.dp(activity, 12), WorkbenchUi.dp(activity, 8),
                WorkbenchUi.dp(activity, 12), WorkbenchUi.dp(activity, 6));
        dialog.body.addView(line, lineLp);

        LinearLayout resetRow = WorkbenchUi.row(activity, WorkbenchIcon.Kind.RESET, "恢复默认设置",
                "重置名称、图标、虚拟屏边框、文本与本应用分辨率", false, true);
        resetRow.setContentDescription("恢复默认设置");
        resetRow.setOnClickListener(v -> NfPanels.confirmPanel(activity, "恢复默认设置？", subtitle,
                "名称、图标、虚拟屏边框、文本与本应用分辨率都会恢复默认。", "恢复", true, () -> {
                    NfOverrides.reset(app, realPkg, userId);
                    AppCatalog.get(app).overrideChanged(realPkg, userId);
                    AppCatalog.get(app).retry();
                    NfRailStyle.clear(app, component, userId);
                    NfVirtualDisplay.clearOverride(app, component, userId);
                    StageActivity.notifyNfDisplayChanged(component, userId);
                    header.refresh();
                    refresh.run();
                    vdDrawer.collapse();
                    apDrawer.collapse();
                    Toast.makeText(app, "已恢复默认设置", Toast.LENGTH_SHORT).show();
                }));
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(-1, -2);
        resetLp.setMargins(WorkbenchUi.dp(activity, 2), WorkbenchUi.dp(activity, 2),
                WorkbenchUi.dp(activity, 2), WorkbenchUi.dp(activity, 2));
        dialog.body.addView(resetRow, resetLp);

        dialog.action("完成", true, dialog::dismiss);
        dialog.show();
    }

    static final class Drawer {
        final View view;
        final LinearLayout content;
        boolean open;
        Runnable onChanged;
        private final Activity activity;
        private final ImageView chevron;
        private final LinearLayout creator;

        Drawer(Activity activity, WorkbenchIcon.Kind icon, String title, TextView sub,
               java.util.function.Function<Runnable, View> bodyFactory) {
            this.activity = activity;
            LinearLayout card = WorkbenchUi.column(activity);
            card.setBackground(WorkbenchUi.groupCard(activity, 16));
            card.setClipToOutline(true);

            LinearLayout head = new LinearLayout(activity);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setPadding(WorkbenchUi.dp(activity, 11), WorkbenchUi.dp(activity, 10),
                    WorkbenchUi.dp(activity, 11), WorkbenchUi.dp(activity, 10));
            head.setBackground(WorkbenchUi.touch(activity, 0, 14));
            head.setClickable(true);
            head.setFocusable(true);
            ImageView iconView = WorkbenchUi.icon(activity, icon, WorkbenchUi.ACCENT);
            FrameHolder badgeBox = new FrameHolder(activity);
            badgeBox.addView(iconView, new android.widget.FrameLayout.LayoutParams(
                    WorkbenchUi.dp(activity, 18), WorkbenchUi.dp(activity, 18), Gravity.CENTER));
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(WorkbenchUi.dp(activity, 34), WorkbenchUi.dp(activity, 34));
            icLp.rightMargin = WorkbenchUi.dp(activity, 10);
            head.addView(badgeBox, icLp);

            LinearLayout words = WorkbenchUi.column(activity);
            TextView titleView = WorkbenchUi.text(activity, title, 14, WorkbenchUi.INK);
            titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            words.addView(titleView);
            sub.setPadding(0, WorkbenchUi.dp(activity, 3), 0, 0);
            words.addView(sub);
            head.addView(words, new LinearLayout.LayoutParams(0, -2, 1));

            chevron = WorkbenchUi.icon(activity, WorkbenchIcon.Kind.NEXT, WorkbenchUi.MUTED);
            chevron.setRotation(90f);
            LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(WorkbenchUi.dp(activity, 17), WorkbenchUi.dp(activity, 17));
            chLp.leftMargin = WorkbenchUi.dp(activity, 8);
            head.addView(chevron, chLp);
            card.addView(head, new LinearLayout.LayoutParams(-1, -2));

            content = WorkbenchUi.column(activity);
            content.setVisibility(View.GONE);
            content.setPadding(WorkbenchUi.dp(activity, 10), 0, WorkbenchUi.dp(activity, 10), WorkbenchUi.dp(activity, 11));
            card.addView(content, new LinearLayout.LayoutParams(-1, -2));

            head.setOnClickListener(v -> {
                if (open) {
                    collapse();
                } else {
                    content.removeAllViews();
                    final Drawer self = this;
                    Runnable done = () -> {
                        self.collapse();
                        if (self.onChanged != null) self.onChanged.run();
                    };
                    View built = bodyFactory.apply(done);
                    if (built != null) content.addView(built, new LinearLayout.LayoutParams(-1, -2));
                    content.setVisibility(View.VISIBLE);
                    open = true;
                    chevron.setRotation(270f);
                    if (sub.getText() != null) {
                        sub.setText(sub.getText().toString().replace(" · 点击展开（默认收起）", ""));
                    }
                }
            });
            this.creator = card;
            this.view = card;
        }

        void collapse() {
            if (!open) return;
            open = false;
            content.setVisibility(View.GONE);
            chevron.setRotation(90f);
            if (onChanged != null) onChanged.run();
        }
    }

    private static final class FrameHolder extends android.widget.FrameLayout {
        FrameHolder(Context c) {
            super(c);
            setBackground(WorkbenchUi.shape(c, 0x24ffffff, 11));
        }
    }

    private static View buildRailStyleBody(Activity activity, String component, int userId, TextView summary) {
        Context c = activity;
        final NfRailStyle.Style style = NfRailStyle.load(c, component, userId);
        LinearLayout body = WorkbenchUi.column(c);

        LinearLayout textHead = new LinearLayout(c);
        textHead.setGravity(Gravity.CENTER_VERTICAL);
        textHead.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2), 0);
        TextView textLabel = WorkbenchUi.text(c, "文本", 13, WorkbenchUi.INK);
        textLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textHead.addView(textLabel, new LinearLayout.LayoutParams(0, -2, 1));
        EditText input = new EditText(c);
        input.setSingleLine(true);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setTextSize(13);
        input.setTextColor(WorkbenchUi.INK);
        input.setHintTextColor(WorkbenchUi.MUTED);
        input.setHint("留空不显示");
        input.setBackground(WorkbenchUi.field(c, 10));
        input.setPadding(WorkbenchUi.dp(c, 10), 0, WorkbenchUi.dp(c, 10), 0);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        input.setContentDescription("输入文本");
        input.setText(style.text == null ? "" : style.text);
        if (input.getText().length() > 0) input.setSelection(input.getText().length());
        textHead.addView(input, new LinearLayout.LayoutParams(WorkbenchUi.dp(c, 220), WorkbenchUi.dp(c, 34)));
        body.addView(textHead, new LinearLayout.LayoutParams(-1, -2));

        final Runnable apply = () -> {
            NfRailStyle.save(c, component, userId, style);
            StageActivity.notifyRailStyleChanged(component, userId);
            summary.setText(railStyleSummary(c, component, userId));
        };
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                style.text = s == null ? "" : s.toString();
                apply.run();
            }
        });

        TextView color1 = WorkbenchUi.text(c, "文本颜色", 12, WorkbenchUi.MUTED);
        color1.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 8), 0, WorkbenchUi.dp(c, 3));
        body.addView(color1);
        body.addView(colorRow(c, style.textColor, color -> {
            style.textColor = color;
            apply.run();
        }), new LinearLayout.LayoutParams(-1, -2));
        SeekBar textSize = WorkbenchUi.slider(c, body, "文字大小", style.textSizeSp, 0,
                NfRailStyle.MAX_TEXT_SIZE_SP, "sp", value -> {
                    style.textSizeSp = value;
                    apply.run();
                });
        compact(textSize);

        TextView borderLabel = WorkbenchUi.text(c, "边框", 13, WorkbenchUi.INK);
        borderLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        borderLabel.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 8), 0, WorkbenchUi.dp(c, 2));
        body.addView(borderLabel);
        TextView color2 = WorkbenchUi.text(c, "边框颜色", 12, WorkbenchUi.MUTED);
        color2.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2), 0, WorkbenchUi.dp(c, 3));
        body.addView(color2);
        body.addView(colorRow(c, style.strokeColor, color -> {
            style.strokeColor = color;
            apply.run();
        }), new LinearLayout.LayoutParams(-1, -2));
        SeekBar stroke = WorkbenchUi.slider(c, body, "边框粗细", style.strokeDp, 0,
                NfRailStyle.MAX_STROKE_DP, "dp", value -> {
                    style.strokeDp = value;
                    apply.run();
                });
        compact(stroke);

        Button clear = WorkbenchUi.button(c, "清除边框与文本", false);
        clear.setTextSize(12);
        clear.setMinHeight(WorkbenchUi.dp(c, 36));
        clear.setMinimumHeight(WorkbenchUi.dp(c, 36));
        clear.setOnClickListener(v -> {
            NfRailStyle.clear(c, component, userId);
            StageActivity.notifyRailStyleChanged(component, userId);
            summary.setText("未设置");
            Toast.makeText(c.getApplicationContext(), "已清除边框与文本", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(-1, WorkbenchUi.dp(c, 38));
        clearLp.topMargin = WorkbenchUi.dp(c, 7);
        body.addView(clear, clearLp);

        TextView note = WorkbenchUi.text(c, "按「应用 + 空间」独立保存；输入、拖动即时预览到侧边栏卡片。", 11, WorkbenchUi.MUTED);
        note.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 7), 0, 0);
        body.addView(note);
        return body;
    }

    private static void compact(SeekBar bar) {
        if (bar == null) return;
        ViewGroup.LayoutParams lp = bar.getLayoutParams();
        if (lp != null) {
            lp.height = WorkbenchUi.dp(bar.getContext(), 36);
            bar.setLayoutParams(lp);
        }
        bar.setPadding(bar.getPaddingLeft(), 0, bar.getPaddingRight(), 0);
    }

    private static LinearLayout colorRow(Context c, int initial, java.util.function.IntConsumer onPick) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2), WorkbenchUi.dp(c, 2));
        final View[] dots = new View[COLORS.length];
        final int[] selected = {-1};
        for (int i = 0; i < COLORS.length; i++) if (COLORS[i] == initial) { selected[0] = i; break; }
        for (int i = 0; i < COLORS.length; i++) {
            final int idx = i;
            View dot = new View(c);
            dots[i] = dot;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WorkbenchUi.dp(c, 22), WorkbenchUi.dp(c, 22));
            lp.setMarginStart(WorkbenchUi.dp(c, i == 0 ? 0 : 6));
            styleDot(dot, COLORS[i], selected[0] == i);
            dot.setOnClickListener(v -> {
                selected[0] = idx;
                onPick.accept(COLORS[idx]);
                for (int k = 0; k < dots.length; k++) styleDot(dots[k], COLORS[k], selected[0] == k);
            });
            row.addView(dot, lp);
        }
        return row;
    }

    private static void styleDot(View dot, int color, boolean selected) {
        android.graphics.drawable.GradientDrawable shape = WorkbenchUi.shape(dot.getContext(), color, 999);
        shape.setStroke(WorkbenchUi.dp(dot.getContext(), selected ? 2 : 1),
                selected ? WorkbenchUi.ACCENT : 0x66ffffff);
        dot.setBackground(shape);
        dot.setScaleX(selected ? 1.15f : 1f);
        dot.setScaleY(selected ? 1.15f : 1f);
    }

    static String railStyleSummary(Context context, String component, int userId) {
        NfRailStyle.Style style = NfRailStyle.load(context, component, userId);
        if (!style.visible()) return "未设置";
        StringBuilder sb = new StringBuilder();
        if (style.text != null && !style.text.isEmpty() && style.textSizeSp > 0) {
            sb.append("文本「").append(style.text).append("」");
        }
        if (style.strokeDp > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("边框 ").append(style.strokeDp).append("dp");
        }
        return sb.length() == 0 ? "未设置" : sb.toString();
    }
}