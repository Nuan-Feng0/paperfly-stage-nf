package cn.paperfly.workbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.Toast;

/** 音量减连按 5 次恢复默认分辨率后，清掉 App 里保存的持久配置。 */
public class NfVolResetReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        final Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(NfRoot.PREFS, 0);
        prefs.edit().remove("res_size").remove("res_dpi")
                .remove("pending_until").remove("prev_wm")
                .remove("pending_size").remove("pending_dpi").apply();
        Toast.makeText(app, "已通过连续按音量减恢复默认分辨率", Toast.LENGTH_LONG).show();
    }
}