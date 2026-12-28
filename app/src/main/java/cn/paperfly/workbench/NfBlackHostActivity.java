package cn.paperfly.workbench;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import java.lang.ref.WeakReference;

/**
 * A 档黑幕的宿主 Activity：只负责让系统真正隐藏状态栏/导航栏（含三键导航栏/手势条），
 * 黑幕本身仍由 NfHangService 的悬浮窗绘制；不显示任何内容，退出 A 档立即结束。
 */
public class NfBlackHostActivity extends Activity {
    private static WeakReference<NfBlackHostActivity> current;

    private final Runnable immersiveTask = this::applyImmersive;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        try { getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK)); } catch (Throwable ignored) {}
        applyImmersive();
        View decor = getWindow().getDecorView();
        decor.post(immersiveTask);
        decor.postDelayed(immersiveTask, 250L);
        decor.postDelayed(immersiveTask, 800L);
    }

    @Override protected void onResume() {
        super.onResume();
        applyImmersive();
        try { getWindow().getDecorView().postDelayed(immersiveTask, 250L); } catch (Throwable ignored) {}
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersive();
            try { getWindow().getDecorView().postDelayed(immersiveTask, 150L); } catch (Throwable ignored) {}
        }
    }

    private void applyImmersive() {
        try {
            Window w = getWindow();
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            View decor = w.getDecorView();
            // 旧标志在 Android 10+ 仍会被 WindowManager 转成 requestedVisibilities，先打底再走新 API。
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(WindowInsets.Type.systemBars());
                }
            }
        } catch (Throwable ignored) {}
    }

    static void finishIfRunning() {
        final NfBlackHostActivity a = current == null ? null : current.get();
        if (a == null) return;
        a.runOnUiThread(() -> {
            try { if (!a.isFinishing()) a.finish(); } catch (Throwable ignored) {}
        });
    }

    @Override protected void onDestroy() {
        NfBlackHostActivity a = current == null ? null : current.get();
        if (a == this) current = null;
        super.onDestroy();
    }
}