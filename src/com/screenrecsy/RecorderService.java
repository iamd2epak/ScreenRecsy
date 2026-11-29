package com.screenrecsy;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

public class RecorderService extends Service implements OverlayController.Callbacks {
    static final String ACTION_START = "com.screenrecsy.START";
    static final String ACTION_STOP = "com.screenrecsy.STOP";
    static final String ACTION_PAUSE = "com.screenrecsy.PAUSE";
    static final String ACTION_RESUME = "com.screenrecsy.RESUME";
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";

    private static final String TAG = "ScreenRecsy";
    private static final String CH_REC = "recording";
    private static final String CH_DONE = "saved";
    private static final int NOTIF_REC = 1, NOTIF_DONE = 2;
    private static final String FOLDER = "Movies/ScreenRecsy";

    interface StateListener { void onRecordingState(boolean recording, String error); }

    static volatile boolean recording;
    static volatile boolean paused;
    static StateListener listener;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay display;
    private CaptureEngine engine;
    private OverlayController overlay;
    private PowerManager.WakeLock wakeLock;
    private EncoderConfig cfg;
    private boolean audioPerm, wantSystem, wantMic;
    private long startWall, startElapsed, pausedAt, pausedTotal;
    private String baseName;
    private final ArrayList<Uri> partUris = new ArrayList<>();
    private Uri firstUri;
    private int savedParts;
    private int prevDndFilter = -1;
    private boolean stopping;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) { stopRecording(); return START_NOT_STICKY; }
        if (ACTION_PAUSE.equals(action)) { setPaused(true); return START_NOT_STICKY; }
        if (ACTION_RESUME.equals(action)) { setPaused(false); return START_NOT_STICKY; }
        if (ACTION_START.equals(action) && !recording) {
            createChannels();
            startWall = System.currentTimeMillis();
            wantSystem = Prefs.systemAudio(this);
            wantMic = Prefs.mic(this);
            audioPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (audioPerm && (wantSystem || wantMic)) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            String fgErr = null;
            try {
                startForeground(NOTIF_REC, buildRecNotification(), type);
            } catch (Throwable e) {
                Log.e(TAG, "startForeground (audio) failed", e);
                audioPerm = false;
                try {
                    startForeground(NOTIF_REC, buildRecNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                } catch (Throwable e2) {
                    fgErr = e2.getClass().getSimpleName() + ": " + e2.getMessage();
                }
            }
            if (fgErr != null) {
                notifyState(false, "Start failed — " + fgErr);
                stopSelf();
                return START_NOT_STICKY;
            }
            int code = intent.getIntExtra(EXTRA_CODE, 0);
            Intent data = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(EXTRA_DATA, Intent.class)
                    : intent.<Intent>getParcelableExtra(EXTRA_DATA);
            String err;
            try {
                err = startRecording(code, data);
            } catch (Throwable t) {
                Log.e(TAG, "startRecording crashed", t);
                err = "Start failed — " + t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            if (err != null) {
                cleanupAfterFailure();
                notifyState(false, err);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------------ start

    private final CaptureEngine.Files files = new CaptureEngine.Files() {
        @Override public ParcelFileDescriptor open(int part) throws Exception {
            String name = baseName + (part > 1 ? "_part" + part : "") + ".mp4";
            Uri u = createOutput(name);
            if (u == null) throw new IllegalStateException("Cannot create video file (storage full?)");
            while (partUris.size() < part) partUris.add(null);
            partUris.set(part - 1, u);
            if (part == 1) firstUri = u;
            return getContentResolver().openFileDescriptor(u, "rwt");
        }

        @Override public void finished(int part, boolean ok) {
            if (part - 1 >= partUris.size()) return;
            Uri u = partUris.get(part - 1);
            if (u == null) return;
            if (ok) publish(u); else discard(u);
        }
    };

    private final CaptureEngine.ErrorListener engineErrors = new CaptureEngine.ErrorListener() {
        @Override public void onEngineError(final String msg) {
            main.post(new Runnable() { public void run() {
                toast(msg + " — saving what was recorded");
                stopRecording();
            } });
        }
    };

    private String startRecording(int code, Intent data) throws Exception {
        if (data == null) return "Screen capture permission missing";
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) return "Could not start screen capture";
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(new Runnable() { public void run() { stopRecording(); } }); }
        }, main);

        cfg = EncoderConfig.create(this);
        baseName = "ScreenRecsy_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(startWall));

        boolean sys = wantSystem && audioPerm, mic = wantMic && audioPerm;
        Surface surface = null;
        EncoderConfig[] tries = {cfg, cfg, cfg.safe()};
        for (int i = 0; i < tries.length && surface == null; i++) {
            EncoderConfig c = tries[i];
            engine = new CaptureEngine(c, projection, sys, mic, files, engineErrors);
            try {
                surface = engine.prepare(i == 0);
                cfg = c;
            } catch (Exception e) {
                Log.w(TAG, "prepare failed try " + i, e);
                engine.abort();
                engine = null;
            }
        }
        if (engine == null) return "This phone's encoder refused the settings";

        display = projection.createVirtualDisplay("ScreenRecsy", cfg.width, cfg.height, cfg.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main);
        engine.start();
        startElapsed = SystemClock.elapsedRealtime();
        pausedTotal = 0;
        paused = false;
        recording = true;

        try {
            PowerManager pm = getSystemService(PowerManager.class);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScreenRecsy:rec");
            wakeLock.acquire(6 * 60 * 60 * 1000L);
        } catch (Throwable t) { wakeLock = null; }

        enableDnd();

        if (Settings.canDrawOverlays(this)) {
            try {
                overlay = new OverlayController(this, this, true);
                overlay.show();
            } catch (Exception e) {
                Log.e(TAG, "overlay failed", e);
                overlay = null;
            }
        }
        getSystemService(NotificationManager.class).notify(NOTIF_REC, buildRecNotification());
        if ((wantSystem || wantMic) && !audioPerm) toast("Audio permission off — recording without sound");
        else if (wantSystem && !engine.systemAudioActive) toast("System sound not available — recording without it");
        else if (wantMic && !engine.micActive) toast("Mic busy — recording without mic");
        notifyState(true, null);
        return null;
    }

    // ------------------------------------------------------------------ pause / stop

    @Override public void onStopRequested() { stopRecording(); }

    @Override public void onPauseToggle() { setPaused(!paused); }

    private long activeMillis() {
        long now = SystemClock.elapsedRealtime();
        return now - startElapsed - pausedTotal - (paused ? now - pausedAt : 0);
    }

    private void setPaused(boolean p) {
        if (!recording || engine == null || p == paused) return;
        if (p) { engine.pause(); pausedAt = SystemClock.elapsedRealtime(); }
        else { engine.resume(); pausedTotal += SystemClock.elapsedRealtime() - pausedAt; }
        paused = p;
        if (overlay != null) overlay.setPaused(paused);
        getSystemService(NotificationManager.class).notify(NOTIF_REC, buildRecNotification());
        notifyState(true, null);
    }

    private void stopRecording() {
        if (!recording) {
            if (!stopping) stopSelfSafely();
            return;
        }
        recording = false;
        stopping = true;
        final long secs = activeMillis() / 1000;
        paused = false;
        if (overlay != null) { overlay.destroy(); overlay = null; }
        restoreDnd();
        if (display != null) { display.setSurface(null); }
        final CaptureEngine e = engine;
        engine = null;
        // finalize the file off the main thread
        new Thread(new Runnable() { public void run() {
            if (e != null) e.stop();
            main.post(new Runnable() { public void run() { finishStop(secs); } });
        } }, "rec-stop").start();
    }

    private void finishStop(long secs) {
        if (display != null) { display.release(); display = null; }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) { }
            projection = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (savedParts > 0) {
            String dur = String.format(Locale.US, "%d:%02d", secs / 60, secs % 60);
            String msg = "Saved " + dur + (savedParts > 1 ? " (" + savedParts + " parts)" : "") + " → " + FOLDER;
            toast(msg);
            showSavedNotification(msg);
        } else {
            toast("Recording too short — nothing saved");
        }
        stopping = false;
        notifyState(false, null);
        stopSelfSafely();
    }

    private void stopSelfSafely() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void cleanupAfterFailure() {
        recording = false;
        if (overlay != null) { overlay.destroy(); overlay = null; }
        restoreDnd();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (engine != null) { engine.abort(); engine = null; }
        if (display != null) { display.release(); display = null; }
        if (projection != null) { try { projection.stop(); } catch (Exception ignored) { } projection = null; }
    }

    @Override
    public void onDestroy() {
        if (recording) stopRecording();
        restoreDnd();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ Do Not Disturb

    private void enableDnd() {
        if (!Prefs.dnd(this)) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (!nm.isNotificationPolicyAccessGranted()) return;
            int cur = nm.getCurrentInterruptionFilter();
            if (cur == NotificationManager.INTERRUPTION_FILTER_ALL || cur == NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
                prevDndFilter = cur == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
                        ? NotificationManager.INTERRUPTION_FILTER_ALL : cur;
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS);
            }
        } catch (Throwable t) { Log.w(TAG, "dnd", t); }
    }

    private void restoreDnd() {
        if (prevDndFilter < 0) return;
        try {
            getSystemService(NotificationManager.class).setInterruptionFilter(prevDndFilter);
        } catch (Throwable t) { Log.w(TAG, "dnd restore", t); }
        prevDndFilter = -1;
    }

    // ------------------------------------------------------------------ files

    private Uri createOutput(String name) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, FOLDER);
        v.put(MediaStore.Video.Media.DATE_TAKEN, startWall);
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        try {
            return getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        } catch (Exception e) {
            Log.e(TAG, "insert failed", e);
            return null;
        }
    }

    private void publish(Uri uri) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.IS_PENDING, 0);
        try {
            getContentResolver().update(uri, v, null, null);
            savedParts++;
        } catch (Exception e) { Log.e(TAG, "publish failed", e); }
    }

    private void discard(Uri uri) {
        try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ notifications

    private void createChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel rec = new NotificationChannel(CH_REC, "Recording", NotificationManager.IMPORTANCE_LOW);
        rec.setShowBadge(false);
        rec.setSound(null, null);
        nm.createNotificationChannel(rec);
        NotificationChannel done = new NotificationChannel(CH_DONE, "Saved recordings", NotificationManager.IMPORTANCE_DEFAULT);
        done.setSound(null, null);
        nm.createNotificationChannel(done);
    }

    private String audioLabel() {
        boolean s = wantSystem && audioPerm, m = wantMic && audioPerm;
        if (s && m) return "System + Mic";
        if (s) return "System sound";
        if (m) return "Mic";
        return "No audio";
    }

    private Notification buildRecNotification() {
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, RecorderService.class).setAction(ACTION_STOP), pf);
        PendingIntent pausePi = PendingIntent.getService(this, 4,
                new Intent(this, RecorderService.class).setAction(paused ? ACTION_RESUME : ACTION_PAUSE), pf);
        PendingIntent openPi = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), pf);
        String text = cfg != null ? cfg.width + "×" + cfg.height + " • " + audioLabel() : "Starting…";
        Notification.Builder b = new Notification.Builder(this, CH_REC)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(0xFFFF3B30)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(openPi);
        if (recording && paused) {
            long s = activeMillis() / 1000;
            b.setContentTitle("❚❚ Paused")
                    .setContentText(String.format(Locale.US, "%d:%02d recorded • tap Resume to continue", s / 60, s % 60))
                    .setUsesChronometer(false)
                    .setShowWhen(false);
        } else {
            long base = System.currentTimeMillis() - (recording ? activeMillis() : 0);
            b.setContentTitle("● Recording screen")
                    .setContentText(text)
                    .setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(base);
        }
        if (recording) {
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, paused ? R.drawable.ic_play : R.drawable.ic_pause),
                    paused ? "Resume" : "Pause", pausePi).build());
        }
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stop), "Stop & Save", stopPi).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private void showSavedNotification(String msg) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        if (firstUri == null) return;
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(firstUri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 3, view,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(0xFFFF3B30)
                .setContentTitle("Recording saved")
                .setContentText(msg + " • Tap to play")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        getSystemService(NotificationManager.class).notify(NOTIF_DONE, n);
    }

    // ------------------------------------------------------------------ misc

    private void notifyState(final boolean rec, final String err) {
        main.post(new Runnable() {
            @Override public void run() {
                StateListener l = listener;
                if (l != null) l.onRecordingState(rec, err);
                else if (err != null) toast(err);
            }
        });
    }

    private void toast(final String s) {
        main.post(new Runnable() {
            @Override public void run() { Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show(); }
        });
    }
}
