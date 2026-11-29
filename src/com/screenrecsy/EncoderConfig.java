package com.screenrecsy;

import android.content.Context;
import android.graphics.Rect;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Range;
import android.view.WindowManager;

/**
 * Picks the best recording settings this phone's hardware encoder can handle:
 * native screen resolution (sharp text when zoomed), 30 fps, H.264 High profile,
 * VBR bitrate tuned for screen content (~8-14 GB per hour).
 */
final class EncoderConfig {
    static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    static final int FPS = 30;
    static final double BITS_PER_PIXEL = 0.27;      // high quality for text / UI
    static final int MIN_BITRATE = 8_000_000;
    static final int MAX_BITRATE = 30_000_000;

    int width, height, dpi, fps, bitrate;
    int profile = -1, level = -1;
    int screenW, screenH;

    static EncoderConfig create(Context ctx) {
        EncoderConfig c = new EncoderConfig();
        WindowManager wm = ctx.getSystemService(WindowManager.class);
        int w, h;
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            w = b.width();
            h = b.height();
        } else {
            DisplayMetrics m = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(m);
            w = m.widthPixels;
            h = m.heightPixels;
        }
        c.screenW = w;
        c.screenH = h;
        c.dpi = ctx.getResources().getDisplayMetrics().densityDpi;
        c.fps = FPS;

        MediaCodecInfo enc = findEncoder();
        MediaCodecInfo.VideoCapabilities vc = null;
        MediaCodecInfo.CodecCapabilities caps = null;
        if (enc != null) {
            try {
                caps = enc.getCapabilitiesForType(MIME);
                vc = caps.getVideoCapabilities();
            } catch (Exception ignored) { }
        }

        int fw = even(w), fh = even(h);
        if (vc != null) {
            int wa = Math.max(2, vc.getWidthAlignment());
            int ha = Math.max(2, vc.getHeightAlignment());
            boolean found = false;
            for (double s = 1.0; s > 0.3 && !found; s -= 0.05) {
                int tw = align((int) Math.round(w * s), wa);
                int th = align((int) Math.round(h * s), ha);
                try {
                    if (vc.areSizeAndRateSupported(tw, th, FPS)) {
                        fw = tw; fh = th; found = true;
                    }
                } catch (Exception ignored) { }
            }
            if (!found) { // very unusual encoder: fall back to 1080p-class size
                double s = Math.min(1.0, 1920.0 / Math.max(w, h));
                fw = align((int) (w * s), 16);
                fh = align((int) (h * s), 16);
            }
        }
        c.width = fw;
        c.height = fh;

        long target = (long) (fw * (double) fh * FPS * BITS_PER_PIXEL);
        target = Math.max(MIN_BITRATE, Math.min(MAX_BITRATE, target));
        if (vc != null) {
            Range<Integer> br = vc.getBitrateRange();
            target = Math.max(br.getLower(), Math.min(br.getUpper(), target));
        }
        c.bitrate = (int) target;

        if (caps != null && caps.profileLevels != null) {
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh && pl.level > c.level) {
                    c.profile = pl.profile;
                    c.level = pl.level;
                }
            }
        }
        return c;
    }

    /** Safe fallback (1080p-class, 12 Mbps) if the device rejects the best config. */
    EncoderConfig safe() {
        EncoderConfig c = new EncoderConfig();
        double s = Math.min(1.0, 1920.0 / Math.max(screenW, screenH));
        c.width = align((int) (screenW * s), 16);
        c.height = align((int) (screenH * s), 16);
        c.screenW = screenW;
        c.screenH = screenH;
        c.dpi = dpi;
        c.fps = FPS;
        c.bitrate = 12_000_000;
        return c;
    }

    String summary() {
        return width + " × " + height + "  •  " + fps + " fps  •  " + (bitrate / 1_000_000) + " Mbps  •  H.264";
    }

    /** Rough worst-case GB per hour (VBR is usually lower on static slides). */
    double gbPerHour() {
        return (bitrate + 128_000) / 8.0 * 3600 / 1e9;
    }

    private static MediaCodecInfo findEncoder() {
        MediaCodecInfo pick = null;
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!ci.isEncoder()) continue;
            boolean ok = false;
            for (String t : ci.getSupportedTypes()) if (t.equalsIgnoreCase(MIME)) ok = true;
            if (!ok) continue;
            boolean hw = !ci.isSoftwareOnly();
            if (pick == null) pick = ci;
            else if (hw && pick.isSoftwareOnly()) pick = ci;
            if (hw) break;
        }
        return pick;
    }

    private static int even(int v) { return v & ~1; }

    private static int align(int v, int a) { return Math.max(a, (v / a) * a); }
}
