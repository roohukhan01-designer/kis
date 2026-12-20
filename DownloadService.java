package com.roohu.clouddrive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.util.Locale;

/** Keeps the process alive while downloads run, and shows one progress notification. */
public class DownloadService extends Service {
    static final String CH = "roohu_downloads";
    static final int NID = 4711;

    private final Handler h = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wl;
    private boolean running = false;

    static void start(Context c) {
        try {
            Intent i = new Intent(c, DownloadService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignore) {
            // downloads still run while the app is open
        }
    }

    static void channel(Context c) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "Downloads", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private static Notification.Builder builder(Context c) {
        channel(c);
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
    }

    static void notifyDone(Context c, String name, boolean ok, long id) {
        try {
            Notification.Builder b = builder(c)
                    .setSmallIcon(ok ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
                    .setContentTitle(ok ? "Download complete" : "Download failed")
                    .setContentText(name)
                    .setAutoCancel(true);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify((int) (id % 100000) + 10, b.build());
        } catch (Throwable ignore) {
        }
    }

    private static String speedText(long bps) {
        if (bps <= 0) return "";
        return String.format(Locale.US, "%.1f MB/s", bps / 1048576.0);
    }

    private Notification build() {
        int n = FastDl.activeCount();
        FastDl.Task t = FastDl.firstActive();
        Notification.Builder b = builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        String sp = speedText(FastDl.activeSpeed());
        if (n <= 1 && t != null) {
            b.setContentTitle(t.name);
            if (t.total > 0) {
                int pct = (int) (t.done.get() * 100 / t.total);
                b.setProgress(100, pct, false);
                b.setContentText(pct + "%" + (sp.isEmpty() ? "" : " \u00b7 " + sp));
            } else {
                b.setProgress(0, 0, true);
                b.setContentText(sp.isEmpty() ? "Starting..." : sp);
            }
        } else {
            b.setContentTitle(n + " downloads");
            b.setProgress(0, 0, true);
            b.setContentText(sp);
        }
        return b.build();
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (FastDl.activeCount() == 0) {
                running = false;
                if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
                else stopForeground(true);
                stopSelf();
                return;
            }
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                nm.notify(NID, build());
            } catch (Throwable ignore) {
            }
            h.postDelayed(this, 1000);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification n = build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(NID, n);
        } catch (Throwable e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (wl == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "roohu:download");
                wl.acquire(6 * 60 * 60 * 1000L);
            }
        } catch (Throwable ignore) {
        }
        if (!running) {
            running = true;
            h.postDelayed(tick, 1000);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacks(tick);
        try {
            if (wl != null && wl.isHeld()) wl.release();
        } catch (Throwable ignore) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
