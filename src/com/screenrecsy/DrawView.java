package com.screenrecsy;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/** Full-screen transparent canvas: red freehand pen, rectangle, circle. */
final class DrawView extends View {
    static final int PEN = 0, RECT = 1, CIRCLE = 2, ARROW = 3, POINTER = 4;

    private static final class Shape {
        final int type;
        final Path path = new Path();
        final RectF rect = new RectF();
        float sx, sy, ex, ey;
        Shape(int t) { type = t; }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final ArrayList<Shape> shapes = new ArrayList<>();
    private Shape cur;
    private float lx, ly;
    private final float minSize, headLen;
    private final Path tmp = new Path();
    int tool = PEN;

    // presentation pointer (no marks, fades after finger lifts)
    private final Path cursor = new Path();
    private final Paint cursorFill = new Paint(Paint.ANTI_ALIAS_FLAG), cursorEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float px, py;
    private int pAlpha;
    private final Runnable fade = new Runnable() {
        @Override public void run() {
            pAlpha -= 40;
            if (pAlpha < 0) pAlpha = 0;
            invalidate();
            if (pAlpha > 0) postDelayed(this, 30);
        }
    };

    DrawView(Context c) {
        super(c);
        float d = c.getResources().getDisplayMetrics().density;
        paint.setColor(0xFFFF2A2A);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3.5f * d);   // fixed: clearly visible on video, not heavy
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        minSize = 6 * d;
        headLen = 15 * d;
        float k = 1.25f * d;   // cursor tip at (0,0)
        cursor.moveTo(0, 0);
        cursor.lineTo(0, 22 * k);
        cursor.lineTo(5.5f * k, 16.5f * k);
        cursor.lineTo(9.5f * k, 25.5f * k);
        cursor.lineTo(13f * k, 24f * k);
        cursor.lineTo(9f * k, 15f * k);
        cursor.lineTo(16.5f * k, 15f * k);
        cursor.close();
        cursorFill.setColor(0xFFFF2A2A);
        cursorFill.setStyle(Paint.Style.FILL);
        cursorEdge.setColor(0xFFFFFFFF);
        cursorEdge.setStyle(Paint.Style.STROKE);
        cursorEdge.setStrokeWidth(1.6f * d);
        cursorEdge.setStrokeJoin(Paint.Join.ROUND);
    }

    void undo() {
        if (!shapes.isEmpty()) { shapes.remove(shapes.size() - 1); invalidate(); }
    }

    void clear() { shapes.clear(); cur = null; invalidate(); }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        if (tool == POINTER) {
            int a = e.getActionMasked();
            removeCallbacks(fade);
            px = x; py = y;
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) postDelayed(fade, 350);
            else pAlpha = 255;
            invalidate();
            return true;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cur = new Shape(tool);
                cur.sx = x; cur.sy = y;
                lx = x; ly = y;
                cur.ex = x; cur.ey = y;
                if (tool == PEN) cur.path.moveTo(x, y);
                else cur.rect.set(x, y, x, y);
                invalidate();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                cur = null; // ignore multi-touch
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (cur == null) return true;
                if (cur.type == PEN) {
                    int n = e.getHistorySize();
                    for (int i = 0; i < n; i++) penTo(e.getHistoricalX(i), e.getHistoricalY(i));
                    penTo(x, y);
                } else {
                    cur.ex = x; cur.ey = y;
                    cur.rect.set(Math.min(cur.sx, x), Math.min(cur.sy, y), Math.max(cur.sx, x), Math.max(cur.sy, y));
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (cur != null) {
                    if (cur.type == PEN) {
                        cur.path.lineTo(x, y);
                        shapes.add(cur);
                    } else if (cur.rect.width() > minSize || cur.rect.height() > minSize) {
                        shapes.add(cur);
                    }
                    cur = null;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                cur = null;
                invalidate();
                return true;
        }
        return true;
    }

    private void penTo(float x, float y) {
        cur.path.quadTo(lx, ly, (x + lx) / 2f, (y + ly) / 2f);
        lx = x; ly = y;
    }

    @Override
    protected void onDraw(Canvas c) {
        for (int i = 0; i < shapes.size(); i++) drawShape(c, shapes.get(i));
        if (cur != null) drawShape(c, cur);
        if (pAlpha > 0) {
            c.save();
            c.translate(px, py);
            cursorFill.setAlpha(pAlpha);
            cursorEdge.setAlpha(pAlpha);
            c.drawPath(cursor, cursorFill);
            c.drawPath(cursor, cursorEdge);
            c.restore();
        }
    }

    private void drawShape(Canvas c, Shape s) {
        if (s.type == PEN) c.drawPath(s.path, paint);
        else if (s.type == RECT) c.drawRect(s.rect, paint);
        else if (s.type == CIRCLE) c.drawOval(s.rect, paint);
        else drawArrow(c, s);
    }

    private void drawArrow(Canvas c, Shape s) {
        float dx = s.ex - s.sx, dy = s.ey - s.sy;
        float len = (float) Math.hypot(dx, dy);
        if (len < 1) return;
        double a = Math.atan2(dy, dx);
        float h = Math.min(headLen, len * 0.45f);
        double w = Math.toRadians(28);
        tmp.rewind();
        tmp.moveTo(s.sx, s.sy);
        tmp.lineTo(s.ex, s.ey);
        tmp.moveTo((float) (s.ex - h * Math.cos(a - w)), (float) (s.ey - h * Math.sin(a - w)));
        tmp.lineTo(s.ex, s.ey);
        tmp.lineTo((float) (s.ex - h * Math.cos(a + w)), (float) (s.ey - h * Math.sin(a + w)));
        c.drawPath(tmp, paint);
    }
}
