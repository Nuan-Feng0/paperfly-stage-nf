package cn.paperfly.workbench;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * NF 能力面板：应用长按菜单、多开/分身空间管理、统一的「本应用虚拟屏与显示设置」入口等。
 * 全部用工作台自带的 WorkbenchDialog / WorkbenchUi，交互与工作台统一。
 */
final class NfPanels {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int WIDTH = 400;
    private static final int[] BRUSH_COLORS = {
            0xffffffff, 0xff111111, 0xffff453a, 0xffff9f0a, 0xffffd60a,
            0xff30d158, 0xff64d2ff, 0xff0a84ff, 0xffbf5af2, 0xffff375f};
    private static final String[] BRUSH_LABELS = {"细", "中", "粗", "特大"};
    private static final float[] BRUSH_WIDTHS = {3f, 8f, 16f, 30f};

    private NfPanels() {}

    /** 一个应用条目的身份：组件、包名、空间号、以及系统原始名称。 */
    static final class AppRef {
        final String component, pkg, rawLabel;
        final int userId;

        AppRef(String component, String pkg, int userId, String rawLabel) {
            this.component = component;
            this.pkg = pkg;
            this.userId = userId;
            this.rawLabel = rawLabel;
        }

        String display(Context context) {
            String custom = NfOverrides.customLabel(context, pkg, userId);
            return custom != null ? custom : rawLabel;
        }
    }

    static String rawAppLabel(Activity activity, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            CharSequence label = activity.getPackageManager().getApplicationLabel(
                    activity.getPackageManager().getApplicationInfo(pkg, 0));
            return label == null ? pkg : label.toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    static String packageOf(String component) {
        if (component == null) return "";
        int slash = component.indexOf('/');
        return slash > 0 ? component.substring(0, slash) : component;
    }

    // ---------- 应用长按菜单 ----------

    static void showAppMenu(Activity activity, String component, int userId, String label) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final String pkg = packageOf(component);
        if (pkg.isEmpty()) return;
        String raw = rawAppLabel(activity, pkg);
        if (raw == null || raw.isEmpty() || raw.equals(pkg)) raw = label == null || label.isEmpty() ? pkg : label;
        showAppMenu(activity, new AppRef(component, pkg, userId, raw));
    }

    private static void showAppMenu(Activity activity, AppRef ref) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, ref.display(activity), null, WIDTH);
        AppHeader header = new AppHeader(activity, dialog, ref.component, ref.userId, null,
                () -> showAppMenu(activity, ref));
        dialog.headingContent(header.view);
        if (ref.userId == 0) {
            dialog.row(WorkbenchIcon.Kind.PLUS, "添加到分身空间", "可同时安装到多个分身空间 · 已有主分身空间时新建需连接模块",
                    true, false, () -> showSpacePicker(activity, ref));
            dialog.row(WorkbenchIcon.Kind.LAYOUT_GRID, "管理分身空间", "新建 / 查看 / 删除分身空间 · 管理空间内的应用",
                    true, false, () -> showSpaceManager(activity, ref));
        } else {
            dialog.row(WorkbenchIcon.Kind.LAYOUT_GRID, "管理此分身空间", "user" + ref.userId + " · 查看 / 添加 / 清空 / 删除空间",
                    true, false, () -> showSpaceDetail(activity, ref.userId, ref));
            dialog.row(WorkbenchIcon.Kind.TRASH, "卸载该分身", "只删除「" + spaceDisplay(activity, ref.userId) + "」里的这份应用与数据",
                    true, true, () -> confirmUninstallClone(activity, ref));
        }
        String detail = "分辨率：" + NfVirtualDisplay.statusShort(activity, ref.component, ref.userId)
                + " · 边框/文本：" + NfDisplayPanel.railStyleSummary(activity, ref.component, ref.userId);
        dialog.row(WorkbenchIcon.Kind.DISPLAY, "本应用虚拟屏与显示设置", detail, true, false,
                () -> NfDisplayPanel.show(activity, ref.component, ref.userId, ref.pkg));
        dialog.show();
    }

    // ---------- 添加到分身空间 ----------

    private static void showSpacePicker(Activity activity, AppRef ref) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "添加到分身空间",
                ref.display(activity) + " · " + ref.pkg, WIDTH);
        LinearLayout box = WorkbenchUi.column(activity);
        dialog.body.addView(box, new LinearLayout.LayoutParams(-1, -2));
        TextView loading = WorkbenchUi.text(activity, "正在读取分身空间…", 13, WorkbenchUi.MUTED);
        loading.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        box.addView(loading);

        new Thread(() -> {
            final List<NfRoot.SpaceInfo> spaces = NfRoot.cloneSpaces(activity);
            final List<Integer> counts = new ArrayList<>();
            final List<Boolean> installed = new ArrayList<>();
            for (NfRoot.SpaceInfo sp : spaces) {
                counts.add(NfRoot.spaceAppCount(sp.userId));
                installed.add(NfRoot.installed(sp.userId, ref.pkg));
            }
            final boolean ready = spaces.isEmpty() || NfModuleStatus.detect().ready();
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                box.removeAllViews();
                if (spaces.isEmpty()) {
                    TextView note = WorkbenchUi.text(activity, "还没有分身空间，可新建「主分身空间」（默认第一个分身空间）。", 12, WorkbenchUi.MUTED_READABLE);
                    note.setLineSpacing(dp(activity, 2), 1.08f);
                    note.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 10));
                    box.addView(note);
                }
                for (int i = 0; i < spaces.size(); i++) {
                    final NfRoot.SpaceInfo sp = spaces.get(i);
                    final boolean has = installed.get(i);
                    String detail = "user" + sp.userId + " · " + counts.get(i) + " 个应用 · " + (has ? "已添加" : "点按添加到这个空间");
                    LinearLayout row = WorkbenchUi.row(activity, WorkbenchIcon.Kind.FOLDER, sp.name, detail, false, false);
                    row.setOnClickListener(v -> {
                        if (has) {
                            toast(activity, "已在「" + sp.name + "」中");
                            return;
                        }
                        row.setAlpha(0.55f);
                        row.setEnabled(false);
                        new Thread(() -> {
                            String res = NfRoot.addAppToSpace(activity, sp.userId, ref.pkg);
                            MAIN.post(() -> {
                                row.setAlpha(1f);
                                row.setEnabled(true);
                                toast(activity, res);
                                AppCatalog.get(activity).retry();
                            });
                        }, "nf-add-space").start();
                    });
                    box.addView(row);
                }
                String createDetail;
                if (spaces.isEmpty()) createDetail = "创建默认的「主分身空间」";
                else if (ready) createDetail = "新建一个分身空间，并把「" + ref.display(activity) + "」添加进去";
                else createDetail = "已有主分身空间 · 再新建需先连接模块";
                LinearLayout create = WorkbenchUi.row(activity, WorkbenchIcon.Kind.PLUS,
                        spaces.isEmpty() ? "新建主分身空间" : "新建分身空间", createDetail, false, false);
                create.setOnClickListener(v -> {
                    dialog.dismiss();
                    tryCreateSpace(activity, ref);
                });
                box.addView(create);
            });
        }, "nf-space-list").start();

        dialog.action("完成", false, dialog::dismiss);
        dialog.show();
    }

    // ---------- 分身空间管理 ----------

    private static void showSpaceManager(Activity activity, AppRef ref) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "管理分身空间",
                "新建 / 查看 / 删除分身空间 · 主分身空间", WIDTH);
        LinearLayout box = WorkbenchUi.column(activity);
        dialog.body.addView(box, new LinearLayout.LayoutParams(-1, -2));
        TextView loading = WorkbenchUi.text(activity, "正在读取分身空间…", 13, WorkbenchUi.MUTED);
        loading.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        box.addView(loading);

        new Thread(() -> {
            final List<NfRoot.SpaceInfo> spaces = NfRoot.cloneSpaces(activity);
            final List<Integer> counts = new ArrayList<>();
            int total = 0;
            for (NfRoot.SpaceInfo sp : spaces) {
                int c = NfRoot.spaceAppCount(sp.userId);
                counts.add(c);
                total += c;
            }
            final boolean ready = NfModuleStatus.detect().ready();
            final int totalApps = total;
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                box.removeAllViews();
                if (spaces.isEmpty()) {
                    TextView note = WorkbenchUi.text(activity, "还没有分身空间。", 13, WorkbenchUi.MUTED_READABLE);
                    note.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 10));
                    box.addView(note);
                }
                for (int i = 0; i < spaces.size(); i++) {
                    final NfRoot.SpaceInfo sp = spaces.get(i);
                    String detail = "user" + sp.userId + " · " + counts.get(i) + " 个应用"
                            + (sp.primary ? " · 主分身空间" : " · 点击管理");
                    LinearLayout row = WorkbenchUi.row(activity, WorkbenchIcon.Kind.LAYOUT_GRID, sp.name, detail, true, false);
                    row.setOnClickListener(v -> {
                        dialog.dismiss();
                        showSpaceDetail(activity, sp.userId, ref);
                    });
                    box.addView(row);
                }
                if (!spaces.isEmpty()) {
                    View div = new View(activity);
                    div.setBackgroundColor(WorkbenchUi.LINE);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(activity, 0.65f)));
                    dlp.setMargins(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
                    box.addView(div, dlp);
                }
                String createDetail = spaces.isEmpty() ? "创建默认的「主分身空间」"
                        : (ready ? "新建一个分身空间" : "已有主分身空间 · 再新建需先连接模块");
                LinearLayout create = WorkbenchUi.row(activity, WorkbenchIcon.Kind.PLUS,
                        spaces.isEmpty() ? "新建主分身空间" : "新建分身空间", createDetail, false, false);
                create.setOnClickListener(v -> {
                    dialog.dismiss();
                    tryCreateSpace(activity, null);
                });
                box.addView(create);
                TextView summary = WorkbenchUi.text(activity, "共 " + spaces.size() + " 个分身空间 · " + totalApps + " 个分身应用", 11, WorkbenchUi.MUTED);
                summary.setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 14), dp(activity, 2));
                box.addView(summary);
            });
        }, "nf-space-manager").start();

        dialog.action("完成", false, dialog::dismiss);
        dialog.show();
    }

    private static void showSpaceDetail(Activity activity, int userId, AppRef sourceRef) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final String spaceName = spaceDisplay(activity, userId);
        WorkbenchDialog dialog = new WorkbenchDialog(activity, spaceName,
                "user" + userId + (userId == 0 ? "" : " · 点击应用可卸载"), WIDTH);
        LinearLayout box = WorkbenchUi.column(activity);
        dialog.body.addView(box, new LinearLayout.LayoutParams(-1, -2));
        TextView loading = WorkbenchUi.text(activity, "正在读取空间应用…", 13, WorkbenchUi.MUTED);
        loading.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        box.addView(loading);

        final Runnable[] reload = new Runnable[1];
        reload[0] = () -> new Thread(() -> {
            final List<String> pkgs = userId == 0 ? new ArrayList<>() : NfRoot.thirdParty(userId);
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                box.removeAllViews();
                if (pkgs.isEmpty()) {
                    TextView note = WorkbenchUi.text(activity, userId == 0 ? "主空间不需要在此管理。" : "这个空间里还没有应用。", 13, WorkbenchUi.MUTED_READABLE);
                    note.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 10));
                    box.addView(note);
                }
                for (String pkg : pkgs) {
                    String raw = rawAppLabel(activity, pkg);
                    String nm = NfOverrides.label(activity, pkg, userId, raw);
                    LinearLayout row = WorkbenchUi.row(activity, WorkbenchIcon.Kind.TRASH, nm, pkg + " · 点击卸载该分身", false, true);
                    row.setOnClickListener(v -> countdownConfirm(activity, "卸载该分身？", spaceName + " · " + pkg,
                            "确定要删除该分身及其数据吗？", "卸载", 3, () ->
                                    new Thread(() -> {
                                        String result = NfRoot.uninstallFrom(userId, pkg);
                                        boolean ok = result != null && result.toLowerCase(java.util.Locale.ROOT).contains("success");
                                        MAIN.post(() -> {
                                            if (ok) {
                                                NfOverrides.reset(activity, pkg, userId);
                                                AppCatalog.get(activity).overrideChanged(pkg, userId);
                                            }
                                            AppCatalog.get(activity).retry();
                                            toast(activity, ok ? "已卸载该分身" : "卸载失败：" + result);
                                            if (ok) reload[0].run();
                                        });
                                    }, "nf-uninstall-one").start()));
                    box.addView(row);
                }
                if (userId > 0) {
                    View div = new View(activity);
                    div.setBackgroundColor(WorkbenchUi.LINE);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(activity, 0.65f)));
                    dlp.setMargins(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
                    box.addView(div, dlp);

                    LinearLayout clear = WorkbenchUi.row(activity, WorkbenchIcon.Kind.TRASH, "清空分身应用",
                            "删除这个空间里所有应用及数据，保留空空间", false, true);
                    clear.setOnClickListener(v -> countdownConfirm(activity, "清空分身应用",
                            spaceName + " · user" + userId, "确定要删除所有分身应用及其数据吗？", "清空", 5, () ->
                                    new Thread(() -> {
                                        NfRoot.ClearResult result = NfRoot.clearCloneApps(userId);
                                        MAIN.post(() -> {
                                            if (result.ok()) {
                                                NfOverrides.forgetSpaceApps(activity, userId);
                                                NfRailStyle.forgetUser(activity, userId);
                                                NfVirtualDisplay.forgetUser(activity, userId);
                                            }
                                            AppCatalog.get(activity).retry();
                                            toast(activity, result.ok()
                                                    ? (result.removed == 0 ? "这个空间里没有分身应用" : "已清空 " + result.removed + " 个分身应用，空空间已保留")
                                                    : "部分应用删除失败：" + result.failed.get(0));
                                            reload[0].run();
                                        });
                                    }, "nf-clear-space").start()));
                    box.addView(clear);

                    LinearLayout delete = WorkbenchUi.row(activity, WorkbenchIcon.Kind.TRASH, "删除此分身空间",
                            "删除整个空间及其所有应用和数据，不可恢复", false, true);
                    delete.setOnClickListener(v -> countdownConfirm(activity, "删除整个分身空间",
                            spaceName + " · user" + userId, "确定要删除整个分身空间及其所有应用和数据吗？", "删除", 10, () ->
                                    new Thread(() -> {
                                        NfRoot.DeleteUserResult result = NfRoot.deleteCloneUser(activity, userId);
                                        MAIN.post(() -> {
                                            if (result.ok) {
                                                NfOverrides.forgetSpace(activity, userId);
                                                NfRailStyle.forgetUser(activity, userId);
                                                NfVirtualDisplay.forgetUser(activity, userId);
                                                AppCatalog.get(activity).retry();
                                                toast(activity, "已删除分身空间 " + spaceName);
                                                if (dialog.isShowing()) dialog.dismiss();
                                            } else {
                                                toast(activity, "删除分身空间失败：" + result.error);
                                            }
                                        });
                                    }, "nf-delete-space").start()));
                    box.addView(delete);
                }
            });
        }, "nf-space-detail").start();
        reload[0].run();

        dialog.action("完成", false, dialog::dismiss);
        dialog.show();
    }

    // ---------- 新建分身空间 & 模块门控 ----------

    private static void tryCreateSpace(Activity activity, AppRef ref) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        new Thread(() -> {
            final List<NfRoot.SpaceInfo> spaces = NfRoot.cloneSpaces(activity);
            final boolean hasPrimary = !spaces.isEmpty();
            boolean ready = !hasPrimary || NfModuleStatus.detect().ready();
            final int nextId = nextSpaceId(spaces);
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (hasPrimary && !ready) {
                    showModuleRequired(activity, ref);
                    return;
                }
                showCreateSpaceDialog(activity, ref, hasPrimary, hasPrimary ? ("分身空间" + nextId) : "主分身空间");
            });
        }, "nf-space-check").start();
    }

    private static int nextSpaceId(List<NfRoot.SpaceInfo> spaces) {
        int max = 10;
        for (NfRoot.SpaceInfo sp : spaces) if (sp.userId > max) max = sp.userId;
        return max + 1;
    }

    private static void showModuleRequired(Activity activity, AppRef ref) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "必须连接模块",
                (ref == null ? "" : ref.display(activity) + " · ") + "已有主分身空间", WIDTH);
        TextView body = WorkbenchUi.text(activity,
                "已有主分身空间时，再新建分身空间需要先连接 LSPosed / Xposed 模块「NF分身多开补丁」并使其生效。\n请到 帮助与设置 → N: NF设置 查看连接状态。",
                14, WorkbenchUi.INK);
        body.setLineSpacing(dp(activity, 3), 1.1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 12));
        dialog.body.addView(body, lp);
        dialog.action("返回", false, dialog::dismiss);
        dialog.action("去 N: NF设置", true, () -> {
            dialog.dismiss();
            NfSettingsPanel.show(activity);
        });
        dialog.show();
    }

    private static void showCreateSpaceDialog(Activity activity, AppRef ref, boolean hasPrimary, String defaultName) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity,
                hasPrimary ? "新建分身空间" : "新建主分身空间",
                hasPrimary ? "已有主分身空间时需模块已连接并生效" : "第一个分身空间默认命名为「主分身空间」", WIDTH);
        TextView label = WorkbenchUi.text(activity, "空间名称", 12, WorkbenchUi.MUTED);
        label.setPadding(dp(activity, 6), 0, dp(activity, 6), dp(activity, 4));
        dialog.body.addView(label);
        EditText input = WorkbenchUi.input(activity, "空间名称");
        input.setText(defaultName);
        if (input.getText().length() > 0) input.setSelection(input.getText().length());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(activity, 46));
        lp.setMargins(dp(activity, 4), 0, dp(activity, 4), dp(activity, 4));
        dialog.body.addView(input, lp);
        dialog.action("取消", false, dialog::dismiss);
        dialog.action("新建", true, () -> {
            String name = input.getText() == null ? "" : input.getText().toString().trim();
            dialog.dismiss();
            background(activity, "正在新建分身空间…", () -> {
                NfRoot.SpaceResult result = NfRoot.createCloneSpace(activity, name);
                if (result.error != null || result.userId <= 0) {
                    if ("必须连接模块".equals(result.error)) {
                        MAIN.post(() -> showModuleRequired(activity, ref));
                    } else {
                        toast(activity, "新建分身空间失败：" + (result.error == null ? "未知错误" : result.error));
                    }
                    return;
                }
                String appMsg = "";
                if (ref != null) appMsg = "，" + NfRoot.addAppToSpace(activity, result.userId, ref.pkg);
                MAIN.post(() -> AppCatalog.get(activity).retry());
                toast(activity, "已新建「" + NfOverrides.spaceLabel(activity, result.userId, null) + "」" + appMsg);
            });
        });
        dialog.show();
    }

    /** 通用二次确认：标题 + 副标题 + 说明文字 + 取消/确认两个按钮。 */
    static void confirmPanel(Activity activity, String title, String subtitle, String message,
                             String positive, Runnable action) {
        confirmPanel(activity, title, subtitle, message, positive, false, action);
    }

    static void confirmPanel(Activity activity, String title, String subtitle, String message,
                             String positive, boolean danger, Runnable action) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, title, subtitle, WIDTH);
        TextView body = WorkbenchUi.text(activity, message, 14, WorkbenchUi.INK);
        body.setLineSpacing(dp(activity, 3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 12));
        dialog.body.addView(body, lp);
        dialog.action("取消", false, dialog::dismiss);
        Button confirm = dialog.action(positive, true, () -> {
            dialog.dismiss();
            action.run();
        });
        if (danger) {
            confirm.setTextColor(0xffffffff);
            confirm.setBackground(WorkbenchUi.touch(activity, 0xffe5484d, 14));
        }
        dialog.show();
    }

    /** 通用倒计时确认：只有倒计时结束后红色确认按钮才可点。 */
    private static void countdownConfirm(Activity activity, String title, String subtitle, String message,
                                         String confirmWord, int seconds, Runnable action) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, title, subtitle, WIDTH);
        dialog.compact();
        TextView body = WorkbenchUi.text(activity, message, 14, WorkbenchUi.INK);
        body.setLineSpacing(dp(activity, 3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 12));
        dialog.body.addView(body, lp);
        dialog.action("取消", false, dialog::dismiss);

        final Button confirm = dialog.action(confirmWord + "（" + seconds + "s）", false, () -> {});
        confirm.setTextColor(0xffffffff);
        confirm.setBackground(WorkbenchUi.touch(activity, 0xffe5484d, 14));
        confirm.setEnabled(false);
        confirm.setAlpha(0.55f);
        confirm.setContentDescription(confirmWord);

        final Handler handler = new Handler(Looper.getMainLooper());
        final int[] remaining = {seconds};
        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing()) return;
                remaining[0]--;
                if (remaining[0] > 0) {
                    confirm.setText(confirmWord + "（" + remaining[0] + "s）");
                    handler.postDelayed(this, 1000);
                } else {
                    confirm.setText(confirmWord);
                    confirm.setAlpha(1f);
                    confirm.setEnabled(true);
                }
            }
        };
        confirm.setOnClickListener(v -> {
            if (!confirm.isEnabled()) return;
            dialog.dismiss();
            action.run();
        });
        dialog.setOnDismissListener(d -> handler.removeCallbacksAndMessages(null));
        dialog.show();
        handler.postDelayed(tick, 1000);
    }

    /** 单独卸载当前分身应用：只删除该分身里的这个应用及其数据，不删除整个空间。 */
    private static void confirmUninstallClone(Activity activity, AppRef ref) {
        countdownConfirm(activity, "卸载该分身？",
                spaceDisplay(activity, ref.userId) + " · " + ref.pkg,
                "确定要删除该分身及其数据吗？", "卸载", 3, () ->
                        background(activity, "正在卸载…", () -> {
                            String result = NfRoot.uninstallFrom(ref.userId, ref.pkg);
                            boolean ok = result != null && result.toLowerCase(java.util.Locale.ROOT).contains("success");
                            MAIN.post(() -> {
                                if (ok) NfOverrides.reset(activity, ref.pkg, ref.userId);
                                AppCatalog.get(activity).overrideChanged(ref.pkg, ref.userId);
                                toast(activity, result);
                            });
                        }));
    }

    // ---------- 应用头部：图标 + 名称可编辑 ----------

    static final class AppHeader {
        final View view;
        final Activity activity;
        final WorkbenchDialog dialog;
        final AppRef ref;
        final Runnable onChanged, reopen;
        final LinearLayout words, nameRow, subRow;
        final TextView name;
        final ImageView iconView;
        LinearLayout nameEditRow;
        EditText noteInput;

        AppHeader(Activity activity, WorkbenchDialog dialog, String component, int userId,
                  Runnable onChanged, Runnable reopen) {
            this.activity = activity;
            this.dialog = dialog;
            this.onChanged = onChanged;
            this.reopen = reopen;
            String pkg = packageOf(component);
            String raw = rawAppLabel(activity, pkg);
            if (raw == null || raw.isEmpty()) raw = pkg;
            this.ref = new AppRef(component, pkg, userId, raw);

            LinearLayout root = new LinearLayout(activity);
            root.setGravity(Gravity.CENTER_VERTICAL);

            FrameLayout box = new FrameLayout(activity);
            iconView = new ImageView(activity);
            iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            roundClip(iconView, dp(activity, 11));
            box.addView(iconView, new FrameLayout.LayoutParams(dp(activity, 42), dp(activity, 42),
                    Gravity.START | Gravity.BOTTOM));
            ImageView pen = new ImageView(activity);
            pen.setImageDrawable(new WorkbenchIcon(WorkbenchIcon.Kind.RENAME, WorkbenchUi.MUTED));
            pen.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.addView(pen, new FrameLayout.LayoutParams(dp(activity, 15), dp(activity, 15),
                    Gravity.END | Gravity.TOP));
            box.setBackground(WorkbenchUi.touch(activity, 0, 12));
            box.setContentDescription("编辑图标");
            box.setOnClickListener(v -> openIconEditor());
            root.addView(box, new LinearLayout.LayoutParams(dp(activity, 60), dp(activity, 48)));

            words = WorkbenchUi.column(activity);
            LinearLayout.LayoutParams wordsLp = new LinearLayout.LayoutParams(0, -2, 1);
            wordsLp.setMarginStart(dp(activity, 8));
            root.addView(words, wordsLp);

            nameRow = new LinearLayout(activity);
            nameRow.setGravity(Gravity.TOP);
            nameRow.setMinimumHeight(dp(activity, 30));
            nameRow.setContentDescription("修改名称");
            name = WorkbenchUi.text(activity, "", 22, WorkbenchUi.INK);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setSingleLine(false);
            name.setEllipsize(null);
            nameRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            ImageView namePen = new ImageView(activity);
            namePen.setImageDrawable(new WorkbenchIcon(WorkbenchIcon.Kind.RENAME, WorkbenchUi.MUTED));
            namePen.setScaleType(ImageView.ScaleType.FIT_CENTER);
            namePen.setPadding(dp(activity, 5), dp(activity, 5), dp(activity, 5), dp(activity, 5));
            namePen.setBackground(WorkbenchUi.touch(activity, 0, 8));
            namePen.setContentDescription("修改名称");
            LinearLayout.LayoutParams penLp = new LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26));
            penLp.setMarginStart(dp(activity, 4));
            nameRow.addView(namePen, penLp);
            namePen.setOnClickListener(v -> openNameEditor());
            nameRow.setOnClickListener(v -> openNameEditor());
            words.addView(nameRow, new LinearLayout.LayoutParams(-1, -2));

            subRow = new LinearLayout(activity);
            subRow.setGravity(Gravity.CENTER_VERTICAL);
            subRow.setMinimumHeight(dp(activity, 24));
            String subText = (userId == 0 ? "user0" : (NfOverrides.spaceLabel(activity, userId, null) + " · user" + userId))
                    + " · " + pkg;
            TextView line = WorkbenchUi.text(activity, subText, 12, WorkbenchUi.MUTED);
            line.setSingleLine(true);
            line.setEllipsize(TextUtils.TruncateAt.END);
            subRow.addView(line, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
            subLp.topMargin = dp(activity, 4);
            words.addView(subRow, subLp);

            view = root;
            refresh();
        }

        void refresh() {
            String appName = ref.display(activity);
            if (ref.userId > 0) {
                String suffix = spaceDisplay(activity, ref.userId);
                android.text.SpannableStringBuilder full = new android.text.SpannableStringBuilder(appName);
                int dotStart = full.length();
                full.append(" · ");
                full.setSpan(new android.text.style.ForegroundColorSpan(WorkbenchUi.MUTED),
                        dotStart, full.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                full.append(suffix);
                name.setText(full);
            } else {
                name.setText(appName);
            }
            Drawable icon = AppCatalog.get(activity).currentIcon(ref.component, ref.pkg, ref.userId);
            if (icon != null) iconView.setImageDrawable(icon);
            else iconView.setImageResource(android.R.drawable.sym_def_app_icon);
        }

        private void openIconEditor() {
            dialog.dismiss();
            activity.getWindow().getDecorView().post(() -> showIconEditor(activity, ref, reopen));
        }

        private void openNameEditor() {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (nameEditRow != null) {
                if (noteInput != null) noteInput.requestFocus();
                return;
            }
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            noteInput = inlineNameInput("应用显示名", ref.display(activity));
            row.addView(noteInput, new LinearLayout.LayoutParams(0, dp(activity, 34), 1f));

            Button save = new Button(activity);
            save.setText("保存");
            save.setAllCaps(false);
            save.setTextSize(12);
            save.setIncludeFontPadding(false);
            save.setTextColor(WorkbenchUi.ON_ACCENT);
            save.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            save.setMinWidth(0);
            save.setMinimumWidth(0);
            save.setMinHeight(dp(activity, 34));
            save.setMinimumHeight(dp(activity, 34));
            save.setPaddingRelative(dp(activity, 10), 0, dp(activity, 10), 0);
            save.setBackground(WorkbenchUi.touch(activity, WorkbenchUi.ACCENT, 10));
            save.setContentDescription("保存");
            save.setOnClickListener(v -> saveNameEditor());
            LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(-2, dp(activity, 34));
            saveLp.setMarginStart(dp(activity, 4));
            row.addView(save, saveLp);

            nameEditRow = row;
            int index = words.indexOfChild(nameRow);
            words.removeView(nameRow);
            words.addView(row, index, new LinearLayout.LayoutParams(-1, -2));
            noteInput.requestFocus();
            noteInput.postDelayed(() -> {
                if (noteInput == null) return;
                InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
                if (imm != null) imm.showSoftInput(noteInput, InputMethodManager.SHOW_IMPLICIT);
            }, 120);
        }

        private EditText inlineNameInput(String hint, String value) {
            EditText input = WorkbenchUi.input(activity, hint);
            input.setText(value);
            input.setTextSize(13);
            input.setSingleLine(true);
            input.setGravity(Gravity.CENTER_VERTICAL);
            input.setBackground(WorkbenchUi.field(activity, 10));
            input.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
            input.setImeOptions(EditorInfo.IME_ACTION_DONE);
            return input;
        }

        private void saveNameEditor() {
            if (noteInput == null) return;
            String noteRaw = noteInput.getText().toString().trim();
            String note = (noteRaw.isEmpty() || noteRaw.equals(ref.rawLabel)) ? "" : noteRaw;
            NfOverrides.setLabel(activity, ref.pkg, ref.userId, note);
            exitNameEditor();
            AppCatalog.get(activity).overrideChanged(ref.pkg, ref.userId);
            refresh();
            if (onChanged != null) onChanged.run();
            toast(activity, "已保存");
        }

        private void exitNameEditor() {
            LinearLayout row = nameEditRow;
            nameEditRow = null;
            noteInput = null;
            if (row != null && row.getParent() == words) {
                int index = words.indexOfChild(row);
                words.removeView(row);
                words.addView(nameRow, index, new LinearLayout.LayoutParams(-1, -2));
            }
            InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(words.getWindowToken(), 0);
        }
    }

    // ---------- 图标编辑（三级） ----------

    private static void showIconEditor(Activity activity, AppRef ref, Runnable reopen) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "编辑图标",
                spaceDisplay(activity, ref.userId) + " · " + ref.display(activity), WIDTH);

        NfIconCanvas canvas = new NfIconCanvas(activity);
        Bitmap start = AppCatalog.get(activity).editableIconBitmap(ref.component, ref.pkg, ref.userId, NfOverrides.ICON_SIZE);
        if (start != null) canvas.setBitmap(start);
        int side = dp(activity, 190);

        LinearLayout tools = new LinearLayout(activity);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 4));
        Button btnUndo = WorkbenchUi.button(activity, "撤销", false);
        Button btnRedo = WorkbenchUi.button(activity, "恢复", false);
        Button btnEraser = WorkbenchUi.button(activity, "橡皮擦", false);
        btnRedo.setContentDescription("恢复（重做）");
        tools.addView(btnUndo, new LinearLayout.LayoutParams(0, dp(activity, 40), 1));
        LinearLayout.LayoutParams toolLp2 = new LinearLayout.LayoutParams(0, dp(activity, 40), 1);
        toolLp2.setMarginStart(dp(activity, 6));
        tools.addView(btnRedo, toolLp2);
        LinearLayout.LayoutParams toolLp3 = new LinearLayout.LayoutParams(0, dp(activity, 40), 1);
        toolLp3.setMarginStart(dp(activity, 6));
        tools.addView(btnEraser, toolLp3);
        dialog.body.addView(tools, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout holder = new LinearLayout(activity);
        holder.setGravity(Gravity.CENTER);
        holder.setPadding(0, dp(activity, 2), 0, dp(activity, 8));
        holder.addView(canvas, new LinearLayout.LayoutParams(side, side));
        dialog.body.addView(holder, new LinearLayout.LayoutParams(-1, -2));

        final Runnable[] refreshTools = new Runnable[1];
        refreshTools[0] = () -> {
            styleIconTool(activity, btnUndo, canvas.canUndo(), false);
            styleIconTool(activity, btnRedo, canvas.canRedo(), false);
            styleIconTool(activity, btnEraser, true, canvas.isEraser());
        };
        btnUndo.setOnClickListener(v -> canvas.undo());
        btnRedo.setOnClickListener(v -> canvas.redo());
        btnEraser.setOnClickListener(v -> canvas.setEraser(!canvas.isEraser()));
        canvas.setHistoryListener((canUndo, canRedo, eraser) -> refreshTools[0].run());
        refreshTools[0].run();

        LinearLayout colorRow = new LinearLayout(activity);
        colorRow.setGravity(Gravity.CENTER_VERTICAL);
        colorRow.setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 4), dp(activity, 8));
        colorRow.addView(WorkbenchUi.text(activity, "颜色", 12, WorkbenchUi.MUTED));
        final View[] swatches = new View[BRUSH_COLORS.length];
        for (int i = 0; i < BRUSH_COLORS.length; i++) {
            final int index = i;
            View dot = new View(activity);
            swatches[i] = dot;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(activity, 20), dp(activity, 20));
            lp.setMarginStart(dp(activity, i == 0 ? 10 : 5));
            dot.setBackground(swatchBg(activity, BRUSH_COLORS[i], i == 0));
            dot.setScaleX(i == 0 ? 1.18f : 1f);
            dot.setScaleY(i == 0 ? 1.18f : 1f);
            dot.setOnClickListener(v -> {
                canvas.setBrushColor(BRUSH_COLORS[index]);
                for (int k = 0; k < swatches.length; k++) {
                    boolean on = k == index;
                    swatches[k].setBackground(swatchBg(activity, BRUSH_COLORS[k], on));
                    swatches[k].setScaleX(on ? 1.18f : 1f);
                    swatches[k].setScaleY(on ? 1.18f : 1f);
                }
            });
            colorRow.addView(dot, lp);
        }
        dialog.body.addView(colorRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout brushRow = new LinearLayout(activity);
        brushRow.setGravity(Gravity.CENTER_VERTICAL);
        brushRow.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4));
        brushRow.addView(WorkbenchUi.text(activity, "画笔粗细", 12, WorkbenchUi.MUTED));
        WorkbenchUi.Choices choices = new WorkbenchUi.Choices(activity, BRUSH_LABELS, 1,
                value -> canvas.setBrushWidth(BRUSH_WIDTHS[value]));
        LinearLayout.LayoutParams choicesLp = new LinearLayout.LayoutParams(0, dp(activity, 44), 1);
        choicesLp.setMarginStart(dp(activity, 10));
        brushRow.addView(choices, choicesLp);
        canvas.setBrushWidth(BRUSH_WIDTHS[1]);
        dialog.body.addView(brushRow, new LinearLayout.LayoutParams(-1, -2));

        dialog.action("导入", false, () -> pickIconImport(activity, canvas));
        dialog.action("保存", true, () -> {
            Bitmap bitmap = canvas.bitmap();
            if (bitmap == null) {
                toast(activity, "图标还没准备好");
                return;
            }
            boolean ok = NfOverrides.saveIcon(activity, ref.pkg, ref.userId, bitmap);
            AppCatalog.get(activity).overrideChanged(ref.pkg, ref.userId);
            toast(activity, ok ? "图标已保存" : "保存失败，再试一次");
            if (ok) {
                dialog.dismiss();
                activity.getWindow().getDecorView().post(() -> {
                    if (reopen != null) reopen.run();
                    else showAppMenu(activity, ref);
                });
            }
        });
        dialog.show();
    }

    private static void styleIconTool(Context c, Button button, boolean enabled, boolean active) {
        button.setEnabled(enabled);
        button.setSelected(active);
        button.setTextColor(active ? WorkbenchUi.ON_ACCENT : (enabled ? WorkbenchUi.INK : 0x66ffffff));
        button.setBackground(active ? WorkbenchUi.touch(c, WorkbenchUi.ACCENT, 12) : WorkbenchUi.touch(c, 0, 12));
    }

    private static void pickIconImport(Activity activity, NfIconCanvas canvas) {
        NfIconPicker.pick(activity, uri -> new Thread(() -> {
            Bitmap picked = NfOverrides.decodeSquare(activity, uri, NfOverrides.ICON_SIZE);
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (picked != null) {
                    canvas.setBitmap(picked);
                    toast(activity, "已导入，可继续在上面画");
                } else {
                    toast(activity, "这张图读不出来，换一张试试");
                }
            });
        }, "nf-icon").start());
    }

    private static GradientDrawable swatchBg(Context c, int color, boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(color);
        bg.setStroke(Math.max(1, dp(c, selected ? 2.5f : 1f)),
                selected ? WorkbenchUi.INK : 0x44ffffff);
        return bg;
    }

    private static void roundClip(ImageView view, int radiusPx) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View target, Outline outline) {
                if (target.getWidth() <= 0 || target.getHeight() <= 0) return;
                outline.setRoundRect(0, 0, target.getWidth(), target.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    private static String spaceDisplay(Context context, int userId) {
        if (userId == 0) return "user0";
        return NfOverrides.spaceLabel(context, userId, null);
    }

    private static int dp(Context c, float value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }

    private static void background(Context context, String progress, Runnable work) {
        toast(context, progress);
        new Thread(work, "nf-cmd").start();
    }

    private static void toast(Context context, String text) {
        if (context == null || text == null) return;
        MAIN.post(() -> Toast.makeText(context.getApplicationContext(), text, Toast.LENGTH_SHORT).show());
    }
}