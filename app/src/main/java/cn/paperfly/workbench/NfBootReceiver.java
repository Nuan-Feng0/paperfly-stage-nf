package cn.paperfly.workbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机后按「自启动」开关恢复方向锁定、分辨率与屏幕策略（一次性恢复，无常驻轮询）。 */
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
