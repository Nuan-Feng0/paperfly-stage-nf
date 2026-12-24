package cn.paperfly.workbench;

import android.app.Activity;
import android.app.AlertDialog;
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
 * NF 能力的官方样式面板：全部用工作台自带的 WorkbenchDialog，
 * 不做独立大页面。
 */
final class NfPanels {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int WIDTH = 380;
    private static final int[] BRUSH_COLORS = {
            0xffffffff, 0xff111111, 0xffff453a, 0xffff9f0a, 0xffffd60a,
            0xff30d158, 0xff64d2ff, 0xff0a84ff, 0xffbf5af2, 0xffff375f};
    private static final String[] BRUSH_LABELS = {"细", "中", "粗", "特大"};
    private static final float[] BRUSH_WIDTHS = {3f, 8f, 16f, 30f};

    private NfPanels() {}

    // ---------- 应用长按菜单 ----------

    /** 一个应用条目的身份：组件、包名、空间号、以及系统原始名称（不带自定义、不带「· 昵称」后缀）。 */
    private static final class AppRef {
        final String component, pkg, rawLabel;
        final int userId;

        AppRef(String component, String pkg, int userId, String rawLabel) {
            this.component = component;
            this.pkg = pkg;
            this.userId = userId;
            this.rawLabel = rawLabel;
        }

        /** 列表里该显示的名字：有自定义用自定义，否则系统原名。 */
        String display(Context context) {
            String custom = NfOverrides.customLabel(context, pkg, userId);
            return custom != null ? custom : rawLabel;
        }
    }

    private static String appLabel(Activity activity, String pkg) {
        try {
            return activity.getPackageManager().getApplicationLabel(
                    activity.getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    /** 长按应用行弹出的二级菜单：头部图标和名字可改，下面按主空间/分身显示不同操作。 */
    static void showAppMenu(Activity activity, String component, int userId, String label) {
        final String pkg = packageOf(component);
        if (pkg.isEmpty()) return;
        String raw = appLabel(activity, pkg);
        if (raw == null || raw.isEmpty() || raw.equals(pkg)) raw = label == null || label.isEmpty() ? pkg : label;
        showAppMenu(activity, new AppRef(component, pkg, userId, raw));
    }

    private static void showAppMenu(Activity activity, AppRef ref) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, ref.display(activity), null, WIDTH);
        AppHeader header = new AppHeader(activity, dialog, ref);
        dialog.headingContent(header.view);
        // 三开及以上先移除：只有主空间应用才能添加分身，分身应用不再提供继续分身入口。
        dialog.row(WorkbenchIcon.Kind.RENAME, "恢复默认名称和图标", null, true, false,
                () -> confirmPanel(activity, "恢复默认名称和图标？",
                        spaceDisplay(activity, ref.userId) + " · " + ref.display(activity),
                        "名称和图标都会回到系统原样。", "恢复", () -> {
                            NfOverrides.reset(activity, ref.pkg, ref.userId);
                            AppCatalog.get(activity).overrideChanged(ref.pkg, ref.userId);
                            toast(activity, "已恢复默认名称和图标");
                        }));
        if (ref.userId == 0) {
            dialog.row(WorkbenchIcon.Kind.PLUS, "添加该分身", null, true, false,
                    () -> requestAddClone(activity, ref));
        } else {
            dialog.row(WorkbenchIcon.Kind.TRASH, "卸载该分身", null, true, true,
                    () -> confirmUninstallClone(activity, ref));
        }
        dialog.show();
    }

    /** 添加分身：先确认是否已经能确定唯一的系统/主分身 user；没有则先弹风险确认。 */
    private static void requestAddClone(Activity activity, AppRef ref) {
        background(activity, "正在检查分身空间…", () -> {
            int primary = NfRoot.resolvePrimaryCloneUserId(activity);
            MAIN.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (primary > 0) startAddClone(activity, ref);
                else confirmCreateWithoutKnownSpace(activity, ref);
            });
        });
    }

    private static void startAddClone(Activity activity, AppRef ref) {
        background(activity, "正在添加分身…", () -> {
            String result = NfRoot.addCloneWithApp(activity, ref.pkg);
            MAIN.post(() -> AppCatalog.get(activity).retry());
            toast(activity, result);
        });
    }

    /** 未获得明确 user 数时的新建分身警告：离开去用系统自带双开，或倒计时后忽略风险继续。 */
    private static void confirmCreateWithoutKnownSpace(Activity activity, AppRef ref) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "新建分身", null, WIDTH);
        dialog.compact();
        String normal = "优先使用系统自带的双开创建分身确定唯一的user数后再在此处添加分身，";
        String danger = "否则会导致系统分身不可用或者该分身不可用，严重时会导致数据丢失";
        android.text.SpannableStringBuilder message = new android.text.SpannableStringBuilder(normal).append(danger);
        message.setSpan(new android.text.style.ForegroundColorSpan(0xffe5484d),
                normal.length(), message.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView body = WorkbenchUi.text(activity, "", 14, WorkbenchUi.INK);
        body.setText(message);
        body.setLineSpacing(dp(activity, 3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 12));
        dialog.body.addView(body, lp);
        dialog.action("返回", false, dialog::dismiss);

        final Button ignore = dialog.action("忽略（5s）", false, () -> {});
        ignore.setTextColor(0xffffffff);
        ignore.setBackground(WorkbenchUi.touch(activity, 0xffe5484d, 14));
        ignore.setEnabled(false);
        ignore.setAlpha(0.55f);
        ignore.setContentDescription("忽略");

        final Handler handler = new Handler(Looper.getMainLooper());
        final int[] remaining = {5};
        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing()) return;
                remaining[0]--;
                if (remaining[0] > 0) {
                    ignore.setText("忽略（" + remaining[0] + "s）");
                    handler.postDelayed(this, 1000);
                } else {
                    ignore.setText("忽略");
                    ignore.setAlpha(1f);
                    ignore.setEnabled(true);
                }
            }
        };
        ignore.setOnClickListener(v -> {
            if (!ignore.isEnabled()) return;
            dialog.dismiss();
            startAddClone(activity, ref);
        });
        dialog.setOnDismissListener(d -> handler.removeCallbacksAndMessages(null));
        dialog.show();
        handler.postDelayed(tick, 1000);
    }

    /** 官方样式二次确认：标题 + 副标题（对象）+ 说明文字 + 取消/确认两个按钮。 */
    private static void confirmPanel(Activity activity, String title, String subtitle, String message,
                                     String positive, Runnable action) {
        confirmPanel(activity, title, subtitle, message, positive, false, action);
    }

    /** danger=true 时确认按钮用红底白字（卸载这类不可逆操作）。 */
    private static void confirmPanel(Activity activity, String title, String subtitle, String message,
                                     String positive, boolean danger, Runnable action) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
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
        if (activity.isFinishing() || activity.isDestroyed()) return;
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

    /** 长按删除图标：清空主分身空间里所有分身应用及数据，保留空 user。 */
    private static void confirmClearCloneApps(Activity activity, WorkbenchDialog parent, AppRef ref) {
        if (activity.isFinishing() || activity.isDestroyed() || ref.userId <= 0) return;
        Runnable show = () -> countdownConfirm(activity, "清空分身应用",
                spaceDisplay(activity, ref.userId) + " · user" + ref.userId,
                "确定要删除所有分身应用及其数据吗？", "清空", 5, () ->
                        background(activity, "正在清空分身应用…", () -> {
                            NfRoot.ClearResult result = NfRoot.clearCloneApps(ref.userId);
                            MAIN.post(() -> {
                                if (result.ok()) {
                                    NfOverrides.forgetSpaceApps(activity, ref.userId);
                                    NfRailStyle.forgetUser(activity, ref.userId);
                                }
                                AppCatalog.get(activity).retry();
                                if (activity.isFinishing() || activity.isDestroyed()) return;
                                if (result.ok()) {
                                    toast(activity, result.removed == 0
                                            ? "主分身空间里没有分身应用"
                                            : "已清空 " + result.removed + " 个分身应用，空分身空间已保留");
                                } else {
                                    toast(activity, "部分应用删除失败：" + result.failed.get(0));
                                }
                            });
                        }));
        if (parent != null && parent.isShowing()) parent.runAfterDismiss(show);
        else show.run();
    }

    /** 连续点击 user 数字 5 下：删除整个主分身 user 及其所有应用和数据。 */
    private static void confirmDeleteCloneSpace(Activity activity, WorkbenchDialog parent, AppRef ref) {
        if (activity.isFinishing() || activity.isDestroyed() || ref.userId <= 0) return;
        Runnable show = () -> countdownConfirm(activity, "删除整个分身空间",
                spaceDisplay(activity, ref.userId) + " · user" + ref.userId,
                "确定要删除整个分身空间及其所有应用和数据吗？", "删除", 10, () ->
                        background(activity, "正在删除分身空间…", () -> {
                            NfRoot.DeleteUserResult result = NfRoot.deleteCloneUser(activity, ref.userId);
                            MAIN.post(() -> {
                                if (result.ok) {
                                    NfOverrides.forgetSpace(activity, ref.userId);
                                    NfRailStyle.forgetUser(activity, ref.userId);
                                }
                                AppCatalog.get(activity).retry();
                                if (activity.isFinishing() || activity.isDestroyed()) return;
                                toast(activity, result.ok
                                        ? "已删除分身空间 user" + ref.userId
                                        : "删除分身空间失败：" + result.error);
                            });
                        }));
        if (parent != null && parent.isShowing()) parent.runAfterDismiss(show);
        else show.run();
    }

    /** 二级菜单头部：图标（带笔角标）+ 应用名（带笔）+ 分身后缀/用户号/包名。 */
    private static final class AppHeader {
        final View view;
        final Activity activity;
        final WorkbenchDialog dialog;
        final AppRef ref;
        final LinearLayout words, nameRow, subRow;
        final TextView name;
        final ImageView iconView;
        LinearLayout nameEditRow;
        EditText noteInput, suffixInput;

        AppHeader(Activity activity, WorkbenchDialog dialog, AppRef ref) {
            this.activity = activity;
            this.dialog = dialog;
            this.ref = ref;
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

            if (ref.userId == 0) {
                TextView line = WorkbenchUi.text(activity, "user0 · " + ref.pkg, 12, WorkbenchUi.MUTED);
                line.setSingleLine(true);
                line.setEllipsize(TextUtils.TruncateAt.END);
                subRow.addView(line, new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                FrameLayout userBox = new FrameLayout(activity);
                final TextView userText = WorkbenchUi.text(activity, "user" + ref.userId, 12, WorkbenchUi.MUTED);
                userText.setSingleLine(true);
                userText.setClickable(false);
                userText.setLongClickable(false);
                userText.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
                userBox.addView(userText, new FrameLayout.LayoutParams(-2, -2,
                        Gravity.START | Gravity.CENTER_VERTICAL));

                final ImageView trash = new ImageView(activity);
                trash.setImageDrawable(new WorkbenchIcon(WorkbenchIcon.Kind.TRASH, WorkbenchUi.DANGER));
                trash.setScaleType(ImageView.ScaleType.FIT_CENTER);
                trash.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
                trash.setContentDescription("删除全部分身应用");
                trash.setVisibility(View.GONE);
                trash.setClickable(false);
                trash.setLongClickable(false);
                userBox.addView(trash, new FrameLayout.LayoutParams(dp(activity, 18), dp(activity, 18),
                        Gravity.END | Gravity.TOP));
                subRow.addView(userBox, new LinearLayout.LayoutParams(-2, dp(activity, 24)));

                final boolean[] primarySpace = {false};
                final int[] taps = {0};
                final long[] lastTap = {0L};
                Runnable activatePrimary = () -> {
                    primarySpace[0] = true;
                    trash.setVisibility(View.VISIBLE);
                    userText.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 18), dp(activity, 2));
                    userBox.setBackground(WorkbenchUi.touch(activity, 0, 8));
                };
                userBox.setClickable(true);
                userBox.setLongClickable(false);
                userBox.setOnClickListener(v -> {
                    if (ref.userId <= 0) return;
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastTap[0] > 350L) taps[0] = 0;
                    lastTap[0] = now;
                    taps[0]++;
                    if (taps[0] < 5) {
                        if (primarySpace[0] && taps[0] == 1) {
                            toast(activity, "长按清空全部分身应用");
                        }
                        return;
                    }
                    taps[0] = 0;
                    lastTap[0] = 0L;
                    if (primarySpace[0]) {
                        confirmDeleteCloneSpace(activity, dialog, ref);
                        return;
                    }
                    new Thread(() -> {
                        int primary = NfRoot.resolvePrimaryCloneUserId(activity);
                        MAIN.post(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            if (ref.userId > 0 && ref.userId == primary) {
                                activatePrimary.run();
                                confirmDeleteCloneSpace(activity, dialog, ref);
                            }
                        });
                    }, "nf-primary-check").start();
                });
                final long longPressMs = 1000L;
                final Handler gestureHandler = new Handler(Looper.getMainLooper());
                final boolean[] longPressed = {false};
                final boolean[] gestureCanceled = {false};
                final float[] downX = {0f};
                final float[] downY = {0f};
                final int touchSlop = android.view.ViewConfiguration.get(activity).getScaledTouchSlop();
                Runnable triggerClear = () -> {
                    if (ref.userId <= 0 || activity.isFinishing() || activity.isDestroyed()) return;
                    taps[0] = 0;
                    lastTap[0] = 0L;
                    if (primarySpace[0]) {
                        confirmClearCloneApps(activity, dialog, ref);
                        return;
                    }
                    new Thread(() -> {
                        int primary = NfRoot.resolvePrimaryCloneUserId(activity);
                        MAIN.post(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            if (ref.userId > 0 && ref.userId == primary) {
                                activatePrimary.run();
                                confirmClearCloneApps(activity, dialog, ref);
                            }
                        });
                    }, "nf-primary-check").start();
                };
                final Runnable longPressAction = () -> {
                    if (!userBox.isAttachedToWindow()) return;
                    longPressed[0] = true;
                    userBox.setPressed(false);
                    userBox.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                    triggerClear.run();
                };
                userBox.setOnTouchListener((v, ev) -> {
                    switch (ev.getActionMasked()) {
                        case android.view.MotionEvent.ACTION_DOWN:
                            longPressed[0] = false;
                            gestureCanceled[0] = false;
                            downX[0] = ev.getRawX();
                            downY[0] = ev.getRawY();
                            v.setPressed(true);
                            gestureHandler.postDelayed(longPressAction, longPressMs);
                            return true;
                        case android.view.MotionEvent.ACTION_MOVE:
                            if (!longPressed[0]
                                    && (Math.abs(ev.getRawX() - downX[0]) > touchSlop
                                    || Math.abs(ev.getRawY() - downY[0]) > touchSlop)) {
                                gestureCanceled[0] = true;
                                gestureHandler.removeCallbacks(longPressAction);
                                v.setPressed(false);
                            }
                            return true;
                        case android.view.MotionEvent.ACTION_UP:
                            gestureHandler.removeCallbacks(longPressAction);
                            v.setPressed(false);
                            if (!longPressed[0] && !gestureCanceled[0]) v.performClick();
                            return true;
                        case android.view.MotionEvent.ACTION_CANCEL:
                            gestureHandler.removeCallbacks(longPressAction);
                            v.setPressed(false);
                            return true;
                        default:
                            return true;
                    }
                });
                userBox.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {}
                    @Override public void onViewDetachedFromWindow(View v) {
                        gestureHandler.removeCallbacks(longPressAction);
                    }
                });

                new Thread(() -> {
                    int primary = NfRoot.resolvePrimaryCloneUserId(activity);
                    MAIN.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (ref.userId > 0 && ref.userId == primary) {
                            activatePrimary.run();
                        }
                    });
                }, "nf-primary-check").start();

                TextView pkgName = WorkbenchUi.text(activity, " · " + ref.pkg, 12, WorkbenchUi.MUTED);
                pkgName.setSingleLine(true);
                pkgName.setEllipsize(TextUtils.TruncateAt.END);
                subRow.addView(pkgName, new LinearLayout.LayoutParams(0, -2, 1));
            }

            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
            subLp.topMargin = dp(activity, 4);
            words.addView(subRow, subLp);

            view = root;
            refresh();
        }

        private TextView spaceSeparator() {
            return WorkbenchUi.text(activity, " · ", 12, WorkbenchUi.MUTED);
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
            activity.getWindow().getDecorView().post(() -> showIconEditor(activity, ref));
        }

        /** 点完整名字或右上角的笔：名字原位切换成两个输入框 + 最右侧保存，不进入二级弹窗。 */
        private void openNameEditor() {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (nameEditRow != null) {
                if (noteInput != null) noteInput.requestFocus();
                return;
            }
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);

            noteInput = inlineNameInput("应用显示名", ref.display(activity));
            row.addView(noteInput, new LinearLayout.LayoutParams(0, dp(activity, 34), 1.15f));

            if (ref.userId > 0) {
                suffixInput = inlineNameInput("分身后缀", spaceDisplay(activity, ref.userId));
                LinearLayout.LayoutParams suffixLp = new LinearLayout.LayoutParams(0, dp(activity, 34), 0.85f);
                suffixLp.setMarginStart(dp(activity, 4));
                row.addView(suffixInput, suffixLp);
            } else {
                suffixInput = null;
            }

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
            if (ref.userId > 0 && suffixInput != null) {
                String suffixRaw = suffixInput.getText().toString().trim();
                boolean reset = suffixRaw.isEmpty()
                        || suffixRaw.equals(NfOverrides.defaultSpaceLabel(ref.userId));
                NfOverrides.setSpaceLabel(activity, ref.userId, reset ? "" : suffixRaw);
            }
            exitNameEditor();
            AppCatalog.get(activity).overrideChanged(ref.pkg, ref.userId);
            refresh();
            toast(activity, "已保存");
        }

        private void exitNameEditor() {
            LinearLayout row = nameEditRow;
            nameEditRow = null;
            noteInput = null;
            suffixInput = null;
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

    private static void showIconEditor(Activity activity, AppRef ref) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        WorkbenchDialog dialog = new WorkbenchDialog(activity, "编辑图标",
                spaceDisplay(activity, ref.userId) + " · " + ref.display(activity), WIDTH);

        NfIconCanvas canvas = new NfIconCanvas(activity);
        Bitmap start = AppCatalog.get(activity).editableIconBitmap(ref.component, ref.pkg, ref.userId, NfOverrides.ICON_SIZE);
        if (start != null) canvas.setBitmap(start);
        int side = dp(activity, 190);

        // 撤销 / 恢复 / 橡皮擦工具条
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

        // 颜色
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

        // 画笔粗细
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
                activity.getWindow().getDecorView().post(() -> showAppMenu(activity, ref));
            }
        });
        dialog.show();
    }

    private static void styleIconTool(Context c, Button button, boolean enabled, boolean active) {
        button.setEnabled(enabled);
        button.setSelected(active);
        button.setTextColor(active ? WorkbenchUi.ON_ACCENT : (enabled ? WorkbenchUi.INK : 0x66ffffff));
        button.setBackground(active ? WorkbenchUi.touch(c, WorkbenchUi.ACCENT, 12)
                : WorkbenchUi.touch(c, 0, 12));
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

    /** 空间显示名：主空间统一显示 user0（不可改名）；分身默认显示「分身」，可自定义后缀。 */
    private static String spaceDisplay(Context context, int userId) {
        return spaceDisplay(context, userId, null);
    }

    private static String spaceDisplay(Context context, int userId, String fallbackSystemName) {
        if (userId == 0) return "user0";
        return NfOverrides.spaceLabel(context, userId, fallbackSystemName);
    }

    private static String packageOf(String component) {
        if (component == null) return "";
        int slash = component.indexOf('/');
        return slash > 0 ? component.substring(0, slash) : component;
    }

    // ---------- 小工具 ----------

    private interface TextSink {
        void accept(String text);
    }

    private static int dp(Context c, float value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }

    private static void inputDialog(Activity activity, String title, String hint, String preset, TextSink sink) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        if (!TextUtils.isEmpty(preset)) input.setText(preset);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("确定", (dialog, which) -> {
                    String text = input.getText().toString().trim();
                    if (!TextUtils.isEmpty(text)) sink.accept(text);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void inputPackage(Activity activity, String title, String preset, TextSink sink) {
        inputDialog(activity, title, "包名，例如 com.netease.sky", preset, sink);
    }

    private static void confirmDialog(Activity activity, String title, String message, Runnable action) {
        confirmDialog(activity, title, message, "删除", action);
    }

    private static void confirmDialog(Activity activity, String title, String message, String positive, Runnable action) {
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(positive, (dialog, which) -> action.run())
                .setNegativeButton("取消", null)
                .show();
    }

    private static void background(Context context, String progress, Runnable work) {
        toast(context, progress);
        new Thread(work, "nf-cmd").start();
    }

    private static void toast(Context context, String text) {
        MAIN.post(() -> {
            if (context != null) Toast.makeText(context.getApplicationContext(), text, Toast.LENGTH_SHORT).show();
        });
    }
}