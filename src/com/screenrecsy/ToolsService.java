package com.screenrecsy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/** "Markup only": floating red drawing tools without recording (use any other screen recorder). */
public class ToolsService extends Service implements OverlayController.Callbacks {
    static final String ACTION_START = "com.screenrecsy.TOOLS_START";
    static final String ACTION_STOP = "com.screenrecsy.TOOLS_STOP";
    private static final String CH = "markup";
    private static final int NOTIF = 3;

    static volatile boolean running;
    static Runnable listener;

    private final Handler main = new Handler(Looper.getMainLooper());
    private OverlayController overlay;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(a)) { close(); return START_NOT_STICKY; }
        if (!running) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel ch = new NotificationChannel(CH, "Markup tools", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
            try {
                startForeground(NOTIF, buildNotification());
            } catch (Throwable t) {
                Log.e("ScreenRecsy", "tools fg", t);
            }
            if (!Settings.canDrawOverlays(this)) { close(); return START_NOT_STICKY; }
            try {
                overlay = new OverlayController(this, this, false);
                overlay.show();
                running = true;
            } catch (Throwable t) {
                Log.e("ScreenRecsy", "tools overlay", t);
                close();
                return START_NOT_STICKY;
            }
            notifyState();
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stop = PendingIntent.getService(this, 11,
                new Intent(this, ToolsService.class).setAction(ACTION_STOP), pf);
        PendingIntent open = PendingIntent.getActivity(this, 12,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), pf);
        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_pen)
                .setColor(0xFFFF3B30)
                .setContentTitle("Markup tools are on")
                .setContentText("Tap the side tab to draw")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_close), "Close", stop).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private void close() {
        if (overlay != null) { overlay.destroy(); overlay = null; }
        running = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyState();
    }

    @Override public void onStopRequested() { close(); }

    @Override public void onPauseToggle() { }

    @Override
    public void onDestroy() {
        if (overlay != null) { overlay.destroy(); overlay = null; }
        running = false;
        notifyState();
        super.onDestroy();
    }

    private void notifyState() {
        main.post(new Runnable() { public void run() { Runnable l = listener; if (l != null) l.run(); } });
    }
}
