package com.screenrecsy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;

/**
 * Right-edge floating control.
 * BUBBLE : small, low opacity; drag up/down, swipe right to tuck away, tap to open tools.
 * TUCKED : thin edge strip; tap / swipe left to bring the bubble back.
 * PANEL  : compact 2-column tools. Auto-shrinks to BUBBLE after 3 s without touch
 *          (an active drawing tool stays ON). Tap the active tool again to turn drawing off.
 * While a tool is active, a separate small low-opacity "clear all" button sits under the bubble.
 */
final class OverlayController {
    interface Callbacks {
        void onStopRequested();
        void onPauseToggle();
    }

    private static final int BUBBLE = 0, TUCKED = 1, PANEL = 2;
    private static final int RED = 0xFFFF3B30;
    private static final long AUTO_HIDE_MS = 3000;
    private static final float BUBBLE_ALPHA = 0.55f, CLEAR_ALPHA = 0.5f;

    private final Context ctx;
    private final WindowManager wm;
    private final Callbacks cb;
    private final boolean recordMode;
    private final SharedPreferences prefs;
    private final float d;
    private final int slop;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final FrameLayout control;
    private final WindowManager.LayoutParams ctrlLp;
    private final FrameLayout clearWin;
    private final WindowManager.LayoutParams clearLp;
    private DrawView drawView;
    private WindowManager.LayoutParams drawLp;
    private boolean drawAttached, controlAttached, clearAttached;

    private FrameLayout bubble;
    private View bubbleDot;
    private ImageView bubbleIcon;
    private View tucked;
    private LinearLayout panel;
    private ImageButton bPen, bArrow, bRect, bCircle, bPointer, bPause;
    private int state = BUBBLE;
    private int bubbleY;
    private int activeTool = -1;
    private boolean paused;

    private final Runnable autoHide = new Runnable() {
        @Override public void run() { if (state == PANEL) setState(BUBBLE); }
    };

    OverlayController(Context base, Callbacks cb, boolean recordMode) {
        this.recordMode = recordMode;
        Context c = base;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Display disp = base.getSystemService(android.hardware.display.DisplayManager.class)
                        .getDisplay(Display.DEFAULT_DISPLAY);
                c = base.createDisplayContext(disp)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            } catch (Exception ignored) { c = base; }
        }
        this.ctx = c;
        this.cb = cb;
        this.wm = c.getSystemService(WindowManager.class);
        this.prefs = base.getSharedPreferences("overlay", Context.MODE_PRIVATE);
        this.d = c.getResources().getDisplayMetrics().density;
        this.slop = ViewConfiguration.get(c).getScaledTouchSlop();

        control = new FrameLayout(ctx) {
            @Override public boolean dispatchTouchEvent(MotionEvent e) {
                // touch anywhere outside the open panel -> shrink it back (drawing tool stays as it is)
                if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    if (state == PANEL) setState(BUBBLE);
                    return false;
                }
                return super.dispatchTouchEvent(e);
            }
        };
        ctrlLp = baseParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
        ctrlLp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        ctrlLp.gravity = Gravity.TOP | Gravity.END;
        bubbleY = prefs.getInt("y", (int) (screenH() * 0.35f));
        ctrlLp.y = clampY(bubbleY, dp(64));

        clearWin = new FrameLayout(ctx);
        clearLp = baseParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
        clearLp.gravity = Gravity.TOP | Gravity.END;

        buildBubble();
        buildTucked();
        buildPanel();
        buildClear();
    }

    void show() {
        setState(BUBBLE);
        if (!controlAttached) {
            wm.addView(control, ctrlLp);
            controlAttached = true;
        }
    }

    void setPaused(boolean p) {
        paused = p;
        if (bPause == null) return;
        bPause.setImageResource(p ? R.drawable.ic_play : R.drawable.ic_pause);
        bPause.setContentDescription(p ? "Resume recording" : "Pause recording");
        updateBubbleLook();
    }

    void destroy() {
        handler.removeCallbacksAndMessages(null);
        try { if (drawAttached) wm.removeView(drawView); } catch (Exception ignored) { }
        try { if (clearAttached) wm.removeView(clearWin); } catch (Exception ignored) { }
        try { if (controlAttached) wm.removeView(control); } catch (Exception ignored) { }
        drawAttached = clearAttached = controlAttached = false;
    }

    // ---------------- window params ----------------

    private WindowManager.LayoutParams baseParams(int w, int h) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= 30) {
            lp.setFitInsetsTypes(0);
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return lp;
    }

    // ---------------- views ----------------

    private GradientDrawable leftRounded(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadii(new float[]{r, r, 0, 0, 0, 0, r, r});
        return g;
    }

    private void buildBubble() {
        FrameLayout b = new FrameLayout(ctx);
        b.setBackground(leftRounded(0xD91C1C22, dp(26)));
        b.setLayoutParams(new FrameLayout.LayoutParams(dp(38), dp(52)));
        bubbleDot = new View(ctx);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER);
        dlp.leftMargin = dp(2);
        b.addView(bubbleDot, dlp);
        bubbleIcon = new ImageView(ctx);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER);
        ilp.leftMargin = dp(2);
        b.addView(bubbleIcon, ilp);
        b.setAlpha(BUBBLE_ALPHA);
        b.setContentDescription("Open tools");
        b.setOnTouchListener(new EdgeTouch(true));
        bubble = b;
        updateBubbleLook();
    }

    /** Red dot = recording, grey pause = paused, red tool icon = drawing tool is ON. */
    private void updateBubbleLook() {
        if (bubbleDot == null) return;
        if (activeTool >= 0) {
            bubbleDot.setVisibility(View.GONE);
            bubbleIcon.setVisibility(View.VISIBLE);
            bubbleIcon.setImageResource(iconFor(activeTool));
            bubbleIcon.setImageTintList(ColorStateList.valueOf(0xFFFF6A60));
        } else if (paused) {
            bubbleDot.setVisibility(View.GONE);
            bubbleIcon.setVisibility(View.VISIBLE);
            bubbleIcon.setImageResource(R.drawable.ic_pause);
            bubbleIcon.setImageTintList(ColorStateList.valueOf(0xFFFFC233));
        } else if (!recordMode) {
            bubbleDot.setVisibility(View.GONE);
            bubbleIcon.setVisibility(View.VISIBLE);
            bubbleIcon.setImageResource(R.drawable.ic_pen);
            bubbleIcon.setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
        } else {
            bubbleIcon.setVisibility(View.GONE);
            bubbleDot.setVisibility(View.VISIBLE);
            GradientDrawable dg = new GradientDrawable();
            dg.setShape(GradientDrawable.OVAL);
            dg.setColor(RED);
            bubbleDot.setBackground(dg);
        }
    }

    private int iconFor(int tool) {
        switch (tool) {
            case DrawView.RECT: return R.drawable.ic_rect;
            case DrawView.CIRCLE: return R.drawable.ic_circle;
            case DrawView.ARROW: return R.drawable.ic_arrow;
            case DrawView.POINTER: return R.drawable.ic_pointer;
            default: return R.drawable.ic_pen;
        }
    }

    private void buildTucked() {
        FrameLayout t = new FrameLayout(ctx);
        t.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(64)));
        View bar = new View(ctx);
        bar.setBackground(leftRounded(0xCCB0B0B8, dp(4)));
        t.addView(bar, new FrameLayout.LayoutParams(dp(6), dp(56), Gravity.END | Gravity.CENTER_VERTICAL));
        t.setAlpha(0.45f);
        t.setContentDescription("Show recorder button");
        t.setOnTouchListener(new EdgeTouch(false));
        tucked = t;
    }

    /** Panel root that restarts the 3 s auto-shrink timer on every touch. */
    private final class TimedPanel extends LinearLayout {
        TimedPanel(Context c) { super(c); }
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            restartAutoHide();
            return super.dispatchTouchEvent(e);
        }
    }

    private void buildPanel() {
        LinearLayout p = new TimedPanel(ctx);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackground(leftRounded(0xE61C1C22, dp(18)));
        p.setPadding(dp(5), dp(5), dp(3), dp(5));

        LinearLayout r1 = row(p), r2 = row(p), r3 = row(p);
        bPen = tool(r1, R.drawable.ic_pen, "Pen", DrawView.PEN);
        bArrow = tool(r1, R.drawable.ic_arrow, "Arrow", DrawView.ARROW);
        bPointer = tool(r1, R.drawable.ic_pointer, "Pointer", DrawView.POINTER);
        bRect = tool(r2, R.drawable.ic_rect, "Rectangle", DrawView.RECT);
        bCircle = tool(r2, R.drawable.ic_circle, "Circle", DrawView.CIRCLE);

        ImageButton undo = button(r2, R.drawable.ic_undo, "Undo");
        undo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (drawView != null) drawView.undo(); }
        });
        ImageButton close = button(r3, R.drawable.ic_close, "Turn off drawing and clear");
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toolOff(); setState(BUBBLE); }
        });

        if (recordMode) {
            bPause = button(r3, R.drawable.ic_pause, "Pause recording");
            bPause.setImageTintList(ColorStateList.valueOf(0xFFFFC233));
            bPause.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { cb.onPauseToggle(); }
            });
            ImageButton stop = button(r3, R.drawable.ic_stop, "Stop recording");
            GradientDrawable sbg = new GradientDrawable();
            sbg.setShape(GradientDrawable.OVAL);
            sbg.setColor(RED);
            stop.setBackground(sbg);
            stop.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { cb.onStopRequested(); }
            });
        } else {
            ImageButton off = button(r3, R.drawable.ic_power, "Close markup tools");
            off.setImageTintList(ColorStateList.valueOf(0xFFFF6A60));
            off.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { cb.onStopRequested(); }
            });
        }
        panel = p;
    }

    private LinearLayout row(LinearLayout p) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        p.addView(r);
        return r;
    }

    private ImageButton tool(LinearLayout p, int icon, String desc, final int t) {
        ImageButton b = button(p, icon, desc);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (activeTool == t) toolOff();   // tap active tool again -> drawing off
                else selectTool(t);
            }
        });
        return b;
    }

    private ImageButton button(LinearLayout p, int icon, String desc) {
        ImageButton b = new ImageButton(ctx);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setBackground(null);
        b.setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
        b.setContentDescription(desc);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(38), dp(38));
        lp.setMargins(dp(1), dp(1), dp(1), dp(1));
        p.addView(b, lp);
        return b;
    }

    private void buildClear() {
        FrameLayout b = new FrameLayout(ctx);
        b.setBackground(leftRounded(0xD91C1C22, dp(20)));
        ImageView ic = new ImageView(ctx);
        ic.setImageResource(R.drawable.ic_clear_all);
        ic.setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER);
        ilp.leftMargin = dp(2);
        b.addView(ic, ilp);
        b.setAlpha(CLEAR_ALPHA);
        b.setContentDescription("Clear all marks");
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (drawView != null) drawView.clear(); }
        });
        clearWin.addView(b, new FrameLayout.LayoutParams(dp(34), dp(40)));
    }

    private void highlight() {
        ImageButton[] bs = {bPen, bArrow, bPointer, bRect, bCircle};
        int[] ts = {DrawView.PEN, DrawView.ARROW, DrawView.POINTER, DrawView.RECT, DrawView.CIRCLE};
        for (int i = 0; i < bs.length; i++) {
            if (ts[i] == activeTool) {
                GradientDrawable g = new GradientDrawable();
                g.setShape(GradientDrawable.OVAL);
                g.setColor(0x40FF3B30);
                g.setStroke(Math.max(1, dp(1)), RED);
                bs[i].setBackground(g);
                bs[i].setImageTintList(ColorStateList.valueOf(0xFFFF6A60));
            } else {
                bs[i].setBackground(null);
                bs[i].setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
            }
        }
        updateBubbleLook();
    }

    // ---------------- behaviour ----------------

    private void selectTool(int t) {
        activeTool = t;
        if (drawView == null) {
            drawView = new DrawView(ctx);
            drawLp = baseParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        drawView.tool = t;
        if (!drawAttached) {
            wm.addView(drawView, drawLp);
            drawAttached = true;
            // keep the controls above the drawing layer
            if (controlAttached) {
                wm.removeViewImmediate(control);
                wm.addView(control, ctrlLp);
            }
            if (clearAttached) {
                wm.removeViewImmediate(clearWin);
                clearAttached = false;
            }
        }
        highlight();
        updateClearButton();
    }

    /** Drawing OFF: marks cleared, drawing layer removed -> screen usable again. */
    private void toolOff() {
        activeTool = -1;
        if (drawView != null) drawView.clear();
        if (drawAttached) {
            try { wm.removeView(drawView); } catch (Exception ignored) { }
            drawAttached = false;
        }
        highlight();
        updateClearButton();
    }

    private void setState(int s) {
        state = s;
        handler.removeCallbacks(autoHide);
        control.removeAllViews();
        View v = s == BUBBLE ? bubble : s == TUCKED ? tucked : panel;
        v.setTranslationX(0);
        control.addView(v);
        if (s == PANEL) {
            int ph = dp(40) * 3 + dp(12);
            ctrlLp.y = clampY(bubbleY - dp(34), ph);
            restartAutoHide();
        } else {
            ctrlLp.y = clampY(bubbleY, dp(64));
        }
        if (controlAttached) wm.updateViewLayout(control, ctrlLp);
        updateClearButton();
    }

    private void restartAutoHide() {
        handler.removeCallbacks(autoHide);
        if (state == PANEL) handler.postDelayed(autoHide, AUTO_HIDE_MS);
    }

    /** Separate small "clear all" button: only while a tool is ON and the panel is closed. */
    private void updateClearButton() {
        boolean want = activeTool >= 0 && state == BUBBLE && drawAttached;
        if (want) {
            clearLp.y = Math.min(ctrlLp.y + dp(62), screenH() - dp(80));
            if (!clearAttached) {
                wm.addView(clearWin, clearLp);
                clearAttached = true;
            } else {
                wm.updateViewLayout(clearWin, clearLp);
            }
        } else if (clearAttached) {
            try { wm.removeView(clearWin); } catch (Exception ignored) { }
            clearAttached = false;
        }
    }

    private final class EdgeTouch implements View.OnTouchListener {
        private final boolean isBubble;
        private float downX, downY;
        private int startY;
        private boolean dragging, horizontal;

        EdgeTouch(boolean isBubble) { this.isBubble = isBubble; }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startY = ctrlLp.y;
                    dragging = false;
                    if (isBubble) v.setAlpha(0.9f);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        dragging = true;
                        horizontal = Math.abs(dx) > Math.abs(dy);
                    }
                    if (dragging) {
                        if (horizontal) {
                            if (isBubble) v.setTranslationX(Math.max(0, dx));
                        } else {
                            ctrlLp.y = clampY(startY + (int) dy, dp(64));
                            bubbleY = ctrlLp.y;
                            wm.updateViewLayout(control, ctrlLp);
                            updateClearButton();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (isBubble) v.setAlpha(BUBBLE_ALPHA);
                    boolean cancel = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                    if (!dragging) {
                        if (!cancel) setState(isBubble ? PANEL : BUBBLE);
                    } else if (horizontal) {
                        if (isBubble && dx > dp(22)) setState(TUCKED);
                        else if (!isBubble && dx < -dp(12)) setState(BUBBLE);
                        else v.animate().translationX(0).setDuration(120).start();
                    } else {
                        prefs.edit().putInt("y", bubbleY).apply();
                    }
                    return true;
            }
            return false;
        }
    }

    // ---------------- helpers ----------------

    private int screenH() {
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getCurrentWindowMetrics().getBounds();
            return b.height();
        }
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        return m.heightPixels;
    }

    private int clampY(int y, int h) {
        int min = dp(40);
        int max = screenH() - h - dp(40);
        if (max < min) max = min;
        return Math.max(min, Math.min(max, y));
    }

    private int dp(float v) { return Math.round(v * d); }
}
