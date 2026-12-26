package cn.paperfly.workbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 「自动保持」守护前台服务：低占用常驻，仅在亮屏时每 60 秒检查一次，
 * 把被系统或其它应用改掉的悬浮球、分辨率/方向、挂机策略恢复回来。
 */
public class NfKeepService extends Service {
    static final String ACTION_CHECK = "cn.paperfly.workbench.nf.action.KEEP_CHECK";
    private static final String CHANNEL = "nf_auto_keep";
    private static final int NOTIF_ID = 20261206;
    private static volatile boolean active;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private volatile boolean checking;
    private volatile boolean screenOn;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            main.removeCallbacks(this);
            if (!active) return;
            if (!NfAutoKeep.needed(NfKeepService.this)) {
                stopSelf();
                return;
            }
            runCheck();
            if (active && screenOn) main.postDelayed(this, NfAutoKeep.CHECK_INTERVAL_MS);
        }
    };

    private final BroadcastReceiver screenR = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String action = i != null ? i.getAction() : null;
            if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOn = true;
                main.removeCallbacks(tick);
                main.post(tick);
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenOn = false;
                main.removeCallbacks(tick);
            }
        }
    };

    static boolean isActive() {
        return active;
    }

    static void sync(Context c) {
        Context app = c.getApplicationContext();
        boolean need;
        try { need = NfAutoKeep.needed(app); } catch (Throwable t) { need = false; }
        if (need) {
            try {
                Intent i = new Intent(app, NfKeepService.class).setAction(ACTION_CHECK);
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i);
                else app.startService(i);
            } catch (Throwable ignored) {}
        } else {
            try { app.stopService(new Intent(app, NfKeepService.class)); } catch (Throwable ignored) {}
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        active = true;
        worker = Executors.newSingleThreadExecutor();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "自动保持", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("开机自启并持续守护已开启的自动保持项目");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        startForeground(NOTIF_ID, notification());
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenR, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenR, f);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try { startForeground(NOTIF_ID, notification()); } catch (Throwable ignored) {}
        if (!NfAutoKeep.needed(this)) {
            try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
            stopSelf();
            return START_NOT_STICKY;
        }
        main.removeCallbacks(tick);
        main.post(tick);
        return START_STICKY;
    }

    private void runCheck() {
        if (checking || worker == null || worker.isShutdown()) return;
        checking = true;
        try {
            worker.execute(() -> {
                try { NfAutoKeep.enforce(getApplicationContext()); } catch (Throwable ignored) {}
                finally { checking = false; }
            });
        } catch (Throwable t) {
            checking = false;
        }
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_workbench)
                .setContentTitle("自动保持运行中")
                .setContentText("开机自启并持续守护已开启项目")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }

    @Override public void onDestroy() {
        active = false;
        main.removeCallbacks(tick);
        try { unregisterReceiver(screenR); } catch (Throwable ignored) {}
        if (worker != null) worker.shutdownNow();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}