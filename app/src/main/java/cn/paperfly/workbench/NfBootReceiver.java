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
                // 分辨率仅本次开机生效：开机先把旧会话/旧持久配置/早启标记清回默认
                NfResolution.onBootCompleted(app);
            } catch (Throwable ignored) {
            }
            try {
                NfScreenStrategy.reapplyBoot(app);
            } catch (Throwable ignored) {
            }
        }, "nf-boot").start();
    }
}
