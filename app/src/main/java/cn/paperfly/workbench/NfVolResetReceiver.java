package cn.paperfly.workbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/** root 守护恢复默认分辨率后，清掉 App 里的待确认/会话状态；兼容旧版 VOL_RESET。 */
public class NfVolResetReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!NfResolutionGuard.RESET_ACTION.equals(action)
                && !"cn.paperfly.workbench.nf.action.VOL_RESET".equals(action)) return;
        final Context app = context.getApplicationContext();
        String reason = intent.getStringExtra("reason");
        String okv = intent.getStringExtra("ok");
        boolean ok = okv == null || !"0".equals(okv);
        NfResolution.log(app, "guard-reset-broadcast reason=" + reason + " ok=" + ok);
        NfResolution.clearResolutionPrefs(app);
        NfResolutionGuard.clearPermanentMarker(app);
        if (ok) NfResolutionGuard.stop(app, true);
        String txt;
        if (ok) txt = "已恢复默认（" + NfApp.reasonText(reason) + "）";
        else txt = "自动恢复默认失败，开机时会再次复位";
        try { Toast.makeText(app, txt, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
        try { NfResolutionPanel.refreshPermanentState(); } catch (Throwable ignored) {}
        try { NfKeepService.sync(app); } catch (Throwable ignored) {}
    }
}