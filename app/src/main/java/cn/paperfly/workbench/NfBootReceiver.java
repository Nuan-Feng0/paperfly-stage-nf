package cn.paperfly.workbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机后按「自动保持」开关恢复并持续守护方向、分辨率、悬浮球、屏幕策略与帧数限制。 */
public class NfBootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                NfScreenStrategy.reapplyBoot(app);
            } catch (Throwable ignored) {
            }
        }, "nf-boot").start();
    }
}
