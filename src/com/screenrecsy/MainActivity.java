package com.screenrecsy;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity implements RecorderService.StateListener {
    private static final int REQ_PERMS = 10, REQ_CAPTURE = 11;

    // palette
    private static final int BG = 0xFF0E0E12, CARD = 0xFF17171D, LINE = 0xFF23232B;
    private static final int TEXT = 0xFFF4F4F6, SUB = 0xFF8B8B96, RED = 0xFFFF3B30;

    private static final int MODE_RECORD = 0, MODE_MARKUP = 1;

    private float d;
    private int mode;
    private Typeface medium;

    private TextView segRecord, segMarkup;
    private FrameLayout mainBtn;
    private View mainInner;
    private ImageView mainIcon;
    private TextView mainLabel, mainHint;
    private LinearLayout audioGroup;
    private TextView tapsValue;

    private boolean pendingOverlayCheck;
    private Intent pendingCapture;
    private int pendingCode;
    private boolean lastRecording;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        d = getResources().getDisplayMetrics().density;
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        mode = Prefs.mode(this);
        buildUi();
        RecorderService.listener = this;
        ToolsService.listener = new Runnable() { public void run() { refresh(); } };
        showLastCrash();
        UpdateChecker.check(this, false);
    }

    @Override
    protected void onDestroy() {
        if (RecorderService.listener == this) RecorderService.listener = null;
        ToolsService.listener = null;
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        RecorderService.listener = this;
        lastRecording = RecorderService.recording;
        refresh();
        if (pendingCapture != null) {
            final Intent data = pendingCapture;
            final int code = pendingCode;
            pendingCapture = null;
            getWindow().getDecorView().postDelayed(new Runnable() {
                @Override public void run() { startRecorderService(code, data); }
            }, 300);
            return;
        }
        if (pendingOverlayCheck) {
            pendingOverlayCheck = false;
            if (Settings.canDrawOverlays(this)) continueAfterOverlay();
        }
    }

    // ------------------------------------------------------------------ UI

    private int dp(float v) { return Math.round(v * d); }

    private GradientDrawable rounded(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(bold ? medium : Typeface.DEFAULT);
        t.setIncludeFontPadding(false);
        return t;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(top);
        return p;
    }

    private void buildUi() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root);
        scroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                int top = in.getSystemWindowInsetTop(), bottom = in.getSystemWindowInsetBottom();
                root.setPadding(dp(20), top + dp(14), dp(20), bottom + dp(20));
                return in;
            }
        });
        root.setPadding(dp(20), dp(14), dp(20), dp(20));

        // header
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(getString(R.string.app_name), 22, TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        ImageView help = icon(R.drawable.ic_help, SUB, 22);
        help.setPadding(dp(8), dp(8), dp(8), dp(8));
        help.setBackground(rounded(0x00000000, 20));
        help.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        header.addView(help, new LinearLayout.LayoutParams(dp(40), dp(40)));
        root.addView(header, lp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0));

        // segmented mode switch
        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(rounded(CARD, 14));
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        segRecord = segButton("Record");
        segMarkup = segButton("Markup only");
        segRecord.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMode(MODE_RECORD); }
        });
        segMarkup.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMode(MODE_MARKUP); }
        });
        seg.addView(segRecord, new LinearLayout.LayoutParams(0, dp(38), 1f));
        seg.addView(segMarkup, new LinearLayout.LayoutParams(0, dp(38), 1f));
        root.addView(seg, lp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 22));

        // main button
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        mainBtn = new FrameLayout(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(0x00000000);
        ring.setStroke(dp(3), 0x33FFFFFF);
        mainBtn.setBackground(ring);
        mainInner = new View(this);
        mainBtn.addView(mainInner, new FrameLayout.LayoutParams(dp(118), dp(118), Gravity.CENTER));
        mainIcon = new ImageView(this);
        mainBtn.addView(mainIcon, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
        mainBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onMainButton(); }
        });
        mainBtn.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start();
                else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL)
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                return false;
            }
        });
        center.addView(mainBtn, new LinearLayout.LayoutParams(dp(136), dp(136)));
        mainLabel = text("", 17, TEXT, true);
        center.addView(mainLabel, lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 18));
        mainHint = text("", 13, SUB, false);
        mainHint.setGravity(Gravity.CENTER);
        center.addView(mainHint, lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 8));
        LinearLayout.LayoutParams clp = lp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 44);
        clp.bottomMargin = dp(40);
        root.addView(center, clp);

        // settings
        audioGroup = new LinearLayout(this);
        audioGroup.setOrientation(LinearLayout.VERTICAL);
        audioGroup.addView(sectionLabel("AUDIO"));
        LinearLayout audioCard = card();
        audioCard.addView(switchRow(R.drawable.ic_volume, "System sound", "system_audio", Prefs.systemAudio(this)));
        audioCard.addView(divider());
        audioCard.addView(switchRow(R.drawable.ic_mic, "Microphone", "mic", Prefs.mic(this)));
        audioGroup.addView(audioCard);
        root.addView(audioGroup);

        root.addView(sectionLabel("WHILE PRESENTING"));
        LinearLayout more = card();
        more.addView(switchRow(R.drawable.ic_moon, "Silence notifications", "dnd", Prefs.dnd(this)));
        more.addView(divider());
        more.addView(tapsRow());
        root.addView(more);

        setContentView(scroll);
        styleSegments();
    }

    private ImageView icon(int res, int tint, int size) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(res);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return iv;
    }

    private TextView segButton(String s) {
        TextView t = text(s, 14, SUB, true);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 12, SUB, true);
        t.setLetterSpacing(0.08f);
        t.setPadding(dp(6), dp(22), 0, dp(10));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 18));
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        p.leftMargin = dp(56);
        v.setLayoutParams(p);
        return v;
    }

    private LinearLayout rowBase(int iconRes, String title) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), 0, dp(14), 0);
        row.setMinimumHeight(dp(56));
        FrameLayout chip = new FrameLayout(this);
        chip.setBackground(rounded(0xFF24242C, 10));
        chip.addView(icon(iconRes, TEXT, 18), new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        row.addView(chip, new LinearLayout.LayoutParams(dp(30), dp(30)));
        TextView t = text(title, 15, TEXT, false);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = dp(14);
        row.addView(t, tp);
        return row;
    }

    private View switchRow(int iconRes, String title, final String key, boolean value) {
        LinearLayout row = rowBase(iconRes, title);
        final Switch sw = new Switch(this);
        sw.setChecked(value);
        int[][] st = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(st, new int[]{0xFFFFFFFF, 0xFFB9B9C2}));
        sw.setTrackTintList(new ColorStateList(st, new int[]{RED, 0xFF3A3A44}));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                Prefs.set(MainActivity.this, key, on);
                if (on && key.equals("dnd")) askDndAccess();
            }
        });
        row.addView(sw);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sw.toggle(); }
        });
        return row;
    }

    private View tapsRow() {
        LinearLayout row = rowBase(R.drawable.ic_touch, "Show taps");
        tapsValue = text("", 14, SUB, false);
        row.addView(tapsValue);
        ImageView chev = icon(R.drawable.ic_chevron, SUB, 20);
        row.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(20)));
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openShowTaps(); }
        });
        return row;
    }

    private void setMode(int m) {
        if (RecorderService.recording || ToolsService.running) {
            Toast.makeText(this, "Stop the current session first", Toast.LENGTH_SHORT).show();
            return;
        }
        mode = m;
        Prefs.setMode(this, m);
        styleSegments();
        refresh();
    }

    private void styleSegments() {
        segRecord.setBackground(mode == MODE_RECORD ? rounded(0xFF2A2A33, 11) : null);
        segMarkup.setBackground(mode == MODE_MARKUP ? rounded(0xFF2A2A33, 11) : null);
        segRecord.setTextColor(mode == MODE_RECORD ? TEXT : SUB);
        segMarkup.setTextColor(mode == MODE_MARKUP ? TEXT : SUB);
        audioGroup.setVisibility(mode == MODE_RECORD ? View.VISIBLE : View.GONE);
    }

    private void refresh() {
        if (mainInner == null) return;
        boolean rec = RecorderService.recording, tools = ToolsService.running;
        if (rec) mode = MODE_RECORD;
        else if (tools) mode = MODE_MARKUP;
        styleSegments();

        GradientDrawable inner = new GradientDrawable();
        inner.setShape(GradientDrawable.OVAL);
        if (mode == MODE_RECORD) {
            if (rec) {
                inner.setColor(0xFF24242C);
                mainIcon.setImageResource(R.drawable.ic_stop);
                mainIcon.setImageTintList(ColorStateList.valueOf(RED));
                mainIcon.setVisibility(View.VISIBLE);
                mainLabel.setText(RecorderService.paused ? "Paused" : "Recording");
                mainHint.setText("Tap to stop & save");
            } else {
                inner.setColor(RED);
                mainIcon.setVisibility(View.GONE);
                mainLabel.setText("Start recording");
                EncoderConfig c = EncoderConfig.create(this);
                mainHint.setText(c.width + " × " + c.height + "  ·  " + c.fps + " fps  ·  "
                        + String.format(Locale.US, "~%.0f GB/hr", c.gbPerHour()));
            }
        } else {
            inner.setColor(tools ? 0xFF24242C : 0xFF2A2A33);
            mainIcon.setImageResource(tools ? R.drawable.ic_power : R.drawable.ic_pen);
            mainIcon.setImageTintList(ColorStateList.valueOf(tools ? RED : TEXT));
            mainIcon.setVisibility(View.VISIBLE);
            mainLabel.setText(tools ? "Markup is on" : "Start markup");
            mainHint.setText(tools ? "Tap to close the tools" : "Floating tools only — record with any app");
        }
        mainInner.setBackground(inner);
        updateTapsValue();
    }

    // ------------------------------------------------------------------ help / dialogs

    private void showHelp() {
        new AlertDialog.Builder(this)
                .setTitle("Quick guide  ·  v" + UpdateChecker.currentVersion(this))
                .setMessage("Side tab\n"
                        + "Tap to open tools · drag to move · swipe right to hide.\n\n"
                        + "Tools\n"
                        + "Pen, Arrow, Pointer, Box, Circle. Tap the active tool again to use the screen. "
                        + "Tools shrink after 3 s or when you touch outside.\n\n"
                        + "Clear\n"
                        + "Small bin under the tab while drawing · ✕ clears and closes.\n\n"
                        + "Recording\n"
                        + "Pause / resume / stop from the panel or the notification. "
                        + "Videos are saved in Movies/" + getString(R.string.app_name) + ".\n\n"
                        + "Markup only\n"
                        + "Use the tools with your phone's own recorder — choose “Entire screen” there.")
                .setPositiveButton("Got it", null)
                .setNeutralButton("Check for updates", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dd, int w) { UpdateChecker.check(MainActivity.this, true); }
                })
                .show();
    }

    private void showLastCrash() {
        final SharedPreferences sp = getSharedPreferences("crash", MODE_PRIVATE);
        final String log = sp.getString("log", null);
        if (log == null) return;
        sp.edit().remove("log").apply();
        TextView tv = new TextView(this);
        tv.setText(log);
        tv.setTextIsSelectable(true);
        tv.setTextSize(11);
        tv.setPadding(dp(18), dp(8), dp(18), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Something went wrong last time")
                .setView(sv)
                .setPositiveButton("Copy report", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dd, int w) {
                        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("crash", log));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private int showTapsState() {
        try { return Settings.System.getInt(getContentResolver(), "show_touches", 0) != 0 ? 1 : 0; }
        catch (Throwable t) { return -1; }
    }

    private void updateTapsValue() {
        if (tapsValue == null) return;
        int st = showTapsState();
        tapsValue.setText(st == 1 ? "On  " : st == 0 ? "Off  " : "");
        tapsValue.setTextColor(st == 1 ? 0xFF5BD178 : SUB);
    }

    private void openShowTaps() {
        new AlertDialog.Builder(this)
                .setTitle("Show taps")
                .setMessage("Android lets only you switch this on.\n\n"
                        + "Developer options → turn on “Show taps”.\n\n"
                        + "Don't see Developer options? Settings → About phone → tap “Build number” 7 times.")
                .setPositiveButton("Open", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dd, int w) {
                        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); }
                        catch (Exception e) {
                            try { startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)); }
                            catch (Exception ignored) { }
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void askDndAccess() {
        if (getSystemService(android.app.NotificationManager.class).isNotificationPolicyAccessGranted()) return;
        new AlertDialog.Builder(this)
                .setTitle("Allow Do Not Disturb")
                .setMessage("Notifications are silenced only while you record and come back when you stop.\n\nTurn on " + getString(R.string.app_name) + " on the next screen.")
                .setPositiveButton("Open", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dd, int w) {
                        try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); }
                        catch (Exception ignored) { }
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    // ------------------------------------------------------------------ flow

    private void onMainButton() {
        if (mode == MODE_MARKUP) {
            if (ToolsService.running) {
                startService(new Intent(this, ToolsService.class).setAction(ToolsService.ACTION_STOP));
            } else {
                ensureOverlay();
            }
            return;
        }
        if (RecorderService.recording) {
            startService(new Intent(this, RecorderService.class).setAction(RecorderService.ACTION_STOP));
            return;
        }
        ArrayList<String> need = new ArrayList<>();
        boolean wantAudio = Prefs.systemAudio(this) || Prefs.mic(this);
        if (wantAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
            return;
        }
        ensureOverlay();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_PERMS) return;
        if ((Prefs.systemAudio(this) || Prefs.mic(this))
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            Toast.makeText(this, "Audio permission off — video will be silent", Toast.LENGTH_LONG).show();
        ensureOverlay();
    }

    private void ensureOverlay() {
        if (Settings.canDrawOverlays(this)) {
            continueAfterOverlay();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Allow display over apps")
                .setMessage("Needed for the floating tools. Turn on " + getString(R.string.app_name) + " on the next screen, then come back.")
                .setPositiveButton("Open", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dd, int w) {
                        pendingOverlayCheck = true;
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                        }
                    }
                })
                .setNegativeButton(mode == MODE_RECORD ? "Record without tools" : "Cancel",
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dd, int w) {
                                if (mode == MODE_RECORD) requestCapture();
                            }
                        })
                .show();
    }

    private void continueAfterOverlay() {
        if (mode == MODE_MARKUP) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 99);
            startForegroundService(new Intent(this, ToolsService.class).setAction(ToolsService.ACTION_START));
            mainBtn.postDelayed(new Runnable() { public void run() { moveTaskToBack(true); } }, 250);
        } else {
            requestCapture();
        }
    }

    private void requestCapture() {
        if (ToolsService.running)
            startService(new Intent(this, ToolsService.class).setAction(ToolsService.ACTION_STOP));
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        try {
            startActivityForResult(i, REQ_CAPTURE);
        } catch (Exception e) {
            Toast.makeText(this, "Screen capture not available on this device", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) return;
        mainHint.setText("Starting…");
        pendingCode = res;
        pendingCapture = data;
    }

    private void startRecorderService(int code, Intent data) {
        Intent svc = new Intent(this, RecorderService.class)
                .setAction(RecorderService.ACTION_START)
                .putExtra(RecorderService.EXTRA_CODE, code)
                .putExtra(RecorderService.EXTRA_DATA, data);
        try {
            startForegroundService(svc);
        } catch (Exception e) {
            String m = "Couldn't start — " + e.getMessage();
            mainHint.setText(m);
            Toast.makeText(this, m, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRecordingState(boolean recording, String error) {
        boolean was = lastRecording;
        lastRecording = recording;
        refresh();
        if (error != null) {
            mainHint.setText(error);
            Toast.makeText(this, error, Toast.LENGTH_LONG).show();
        } else if (recording && !was) {
            moveTaskToBack(true);
        }
    }
}
