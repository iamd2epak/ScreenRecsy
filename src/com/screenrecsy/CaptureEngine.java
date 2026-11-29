package com.screenrecsy;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * Screen video (H.264, hardware) + optional system audio and/or mic (mixed, AAC 48 kHz stereo)
 * muxed into MP4. Supports pause/resume and rolls to a new file before 4 GB.
 */
final class CaptureEngine {
    interface Files {
        ParcelFileDescriptor open(int part) throws Exception;
        void finished(int part, boolean ok);
    }

    interface ErrorListener { void onEngineError(String msg); }

    private static final String TAG = "ScreenRecsy";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHUNK_FRAMES = 1024;              // stereo frames per audio read
    private static final long MAX_PART_BYTES = 3_800_000_000L;

    private final EncoderConfig cfg;
    private final MediaProjection projection;
    private final boolean wantSystem, wantMic;
    private final Files files;
    private final ErrorListener errors;

    private MediaCodec video, audio;
    private Surface inputSurface;
    private AudioRecord sysRec, micRec;
    private boolean hasAudio;

    private final Object mux = new Object();
    private MediaMuxer muxer;
    private ParcelFileDescriptor pfd;
    private int part = 1;
    private boolean muxStarted;
    private int vTrack = -1, aTrack = -1;
    private MediaFormat vFormat, aFormat;
    private long partBytes;
    private boolean syncRequested;
    private final ArrayList<Object[]> pending = new ArrayList<>();
    private long lastVPts = -1, lastAPts = -1;

    // pause bookkeeping (microseconds, System.nanoTime clock)
    private volatile boolean paused;
    private volatile long pauseStartUs = Long.MAX_VALUE, resumeUs = 0, pauseOffsetUs = 0, prevOffsetUs = 0;
    private volatile boolean needKeyFrame;

    private volatile boolean stopping;
    private Thread vThread, aThread;
    boolean systemAudioActive, micActive;

    CaptureEngine(EncoderConfig cfg, MediaProjection projection, boolean wantSystem, boolean wantMic,
                  Files files, ErrorListener errors) {
        this.cfg = cfg;
        this.projection = projection;
        this.wantSystem = wantSystem;
        this.wantMic = wantMic;
        this.files = files;
        this.errors = errors;
    }

    /** Sets up encoders, audio and the first output file. Returns the surface to render the screen into. */
    Surface prepare(boolean useProfile) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(EncoderConfig.MIME, cfg.width, cfg.height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / cfg.fps);
        f.setInteger("max-bframes", 0);
        if (useProfile && cfg.profile >= 0) {
            f.setInteger(MediaFormat.KEY_PROFILE, cfg.profile);
            f.setInteger(MediaFormat.KEY_LEVEL, cfg.level);
        }
        video = MediaCodec.createEncoderByType(EncoderConfig.MIME);
        try {
            video.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = video.createInputSurface();
        } catch (Exception e) {
            video.release();
            video = null;
            throw e;
        }
        setupAudio();
        pfd = files.open(part);
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        return inputSurface;
    }

    @SuppressLint("MissingPermission")
    private void setupAudio() {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int buf = Math.max(minBuf, CHUNK_FRAMES * 4 * 8);
        if (wantSystem) {
            try {
                AudioPlaybackCaptureConfiguration pc = new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
                sysRec = new AudioRecord.Builder()
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                        .setBufferSizeInBytes(buf)
                        .setAudioPlaybackCaptureConfig(pc)
                        .build();
                if (sysRec.getState() != AudioRecord.STATE_INITIALIZED) { sysRec.release(); sysRec = null; }
            } catch (Throwable t) {
                Log.w(TAG, "system audio unavailable", t);
                sysRec = null;
            }
        }
        if (wantMic) {
            try {
                int mb = Math.max(AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), CHUNK_FRAMES * 2 * 8);
                micRec = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                        .setBufferSizeInBytes(mb)
                        .build();
                if (micRec.getState() != AudioRecord.STATE_INITIALIZED) { micRec.release(); micRec = null; }
            } catch (Throwable t) {
                Log.w(TAG, "mic unavailable", t);
                micRec = null;
            }
        }
        systemAudioActive = sysRec != null;
        micActive = micRec != null;
        hasAudio = systemAudioActive || micActive;
        if (!hasAudio) return;
        try {
            MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * 4 * 2);
            audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audio.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Throwable t) {
            Log.e(TAG, "AAC encoder failed", t);
            if (audio != null) { audio.release(); audio = null; }
            releaseRecords();
            systemAudioActive = micActive = hasAudio = false;
        }
    }

    void start() {
        video.start();
        if (hasAudio) {
            audio.start();
            if (sysRec != null) sysRec.startRecording();
            if (micRec != null) micRec.startRecording();
        }
        vThread = new Thread(new Runnable() { public void run() { videoLoop(); } }, "rec-video");
        vThread.start();
        if (hasAudio) {
            aThread = new Thread(new Runnable() { public void run() { audioLoop(); } }, "rec-audio");
            aThread.setPriority(Thread.MAX_PRIORITY);
            aThread.start();
        }
    }

    void pause() {
        if (paused) return;
        pauseStartUs = nowUs();
        paused = true;
    }

    void resume() {
        if (!paused) return;
        long now = nowUs();
        prevOffsetUs = pauseOffsetUs;
        pauseOffsetUs += now - pauseStartUs;
        resumeUs = now;
        needKeyFrame = true;
        requestSync();
        paused = false;
    }

    /** Stops everything and finalizes the current file. Returns true if the last part has data. */
    boolean stop() {
        stopping = true;
        try { video.signalEndOfInputStream(); } catch (Exception ignored) { }
        join(aThread);
        join(vThread);
        boolean ok;
        synchronized (mux) {
            ok = muxStarted;
            try { if (muxStarted) muxer.stop(); } catch (Exception e) { Log.e(TAG, "muxer stop", e); ok = false; }
            try { muxer.release(); } catch (Exception ignored) { }
            muxStarted = false;
            closePfd();
        }
        try { video.stop(); } catch (Exception ignored) { }
        try { video.release(); } catch (Exception ignored) { }
        if (audio != null) {
            try { audio.stop(); } catch (Exception ignored) { }
            try { audio.release(); } catch (Exception ignored) { }
        }
        releaseRecords();
        if (inputSurface != null) inputSurface.release();
        files.finished(part, ok);
        return ok;
    }

    /** Releases everything without saving (used when start fails). */
    void abort() {
        stopping = true;
        try { if (video != null) video.release(); } catch (Exception ignored) { }
        try { if (audio != null) audio.release(); } catch (Exception ignored) { }
        try { if (muxer != null) muxer.release(); } catch (Exception ignored) { }
        releaseRecords();
        if (inputSurface != null) inputSurface.release();
        if (pfd != null) { closePfd(); files.finished(part, false); }
    }

    private void releaseRecords() {
        if (sysRec != null) { try { sysRec.stop(); } catch (Exception ignored) { } sysRec.release(); sysRec = null; }
        if (micRec != null) { try { micRec.stop(); } catch (Exception ignored) { } micRec.release(); micRec = null; }
    }

    // ------------------------------------------------------------------ video

    private void videoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                int idx = video.dequeueOutputBuffer(info, 20_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (mux) { vFormat = video.getOutputFormat(); maybeStartMuxer(); }
                } else if (idx >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        handleVideo(video.getOutputBuffer(idx), info);
                    }
                    video.releaseOutputBuffer(idx, false);
                    if (eos) break;
                } else if (stopping && idx == MediaCodec.INFO_TRY_AGAIN_LATER && eosWaitExpired()) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "video loop", t);
            if (!stopping) errors.onEngineError("Video encoder error");
        }
    }

    private long stopSeenAt;

    private boolean eosWaitExpired() {
        if (stopSeenAt == 0) stopSeenAt = System.currentTimeMillis();
        return System.currentTimeMillis() - stopSeenAt > 1500;
    }

    private void handleVideo(ByteBuffer buf, MediaCodec.BufferInfo info) {
        long pts = info.presentationTimeUs;
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (paused && pts >= pauseStartUs) return;           // captured while paused
        if (pts >= pauseStartUs && pts < resumeUs) return;    // late frame from the pause window
        if (needKeyFrame) {
            if (!key) return;
            needKeyFrame = false;
        }
        long out = pts >= resumeUs ? pts - pauseOffsetUs : pts - prevOffsetUs;
        synchronized (mux) {
            if (out <= lastVPts) return;
            lastVPts = out;
            if (muxStarted && partBytes > MAX_PART_BYTES) {
                if (key) rotateLocked();
                else if (!syncRequested) { syncRequested = true; requestSync(); }
            }
            write(true, buf, info, out);
        }
    }

    private void requestSync() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            video.setParameters(b);
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ audio

    /** Simple FIFO of 16-bit samples, bounded so latency never builds up. */
    private static final class Fifo {
        final short[] buf;
        int count;
        Fifo(int cap) { buf = new short[cap]; }
        void fill(AudioRecord rec, short[] tmp) {
            if (rec == null) return;
            while (true) {
                int r = rec.read(tmp, 0, tmp.length, AudioRecord.READ_NON_BLOCKING);
                if (r <= 0) return;
                if (count + r > buf.length) {               // too much backlog: drop oldest
                    int drop = count + r - buf.length;
                    System.arraycopy(buf, drop, buf, 0, count - drop);
                    count -= drop;
                }
                System.arraycopy(tmp, 0, buf, count, r);
                count += r;
                if (r < tmp.length) return;
            }
        }
        /** Pops n samples into dst, padding silence if not enough data arrived. */
        void pop(short[] dst, int n) {
            int take = Math.min(n, count);
            System.arraycopy(buf, 0, dst, 0, take);
            for (int i = take; i < n; i++) dst[i] = 0;
            System.arraycopy(buf, take, buf, 0, count - take);
            count -= take;
        }
    }

    /**
     * Wall-clock paced audio: produces exactly real-time audio even when nothing is playing
     * (system capture delivers no data during silence), so audio never drifts from video.
     */
    private void audioLoop() {
        Fifo sysF = new Fifo(CHUNK_FRAMES * 2 * 8), micF = new Fifo(CHUNK_FRAMES * 8);
        short[] tmp = new short[CHUNK_FRAMES * 2];
        short[] sys = new short[CHUNK_FRAMES * 2];
        short[] mic = new short[CHUNK_FRAMES];
        byte[] bytes = new byte[CHUNK_FRAMES * 4];
        long consumed = 0, encoded = 0;
        final long baseUs = nowUs();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (!stopping) {
                sysF.fill(sysRec, tmp);
                micF.fill(micRec, tmp);
                long due = (nowUs() - baseUs) * SAMPLE_RATE / 1_000_000;
                if (consumed + CHUNK_FRAMES > due) {
                    drainAudio(info, false);
                    try { Thread.sleep(5); } catch (InterruptedException ignored) { }
                    continue;
                }
                sysF.pop(sys, CHUNK_FRAMES * 2);
                micF.pop(mic, CHUNK_FRAMES);
                consumed += CHUNK_FRAMES;
                if (paused) continue;
                for (int i = 0; i < CHUNK_FRAMES; i++) {
                    int m = mic[i];
                    short l = clip(sys[2 * i] + m), r = clip(sys[2 * i + 1] + m);
                    bytes[4 * i] = (byte) (l & 0xff);
                    bytes[4 * i + 1] = (byte) ((l >> 8) & 0xff);
                    bytes[4 * i + 2] = (byte) (r & 0xff);
                    bytes[4 * i + 3] = (byte) ((r >> 8) & 0xff);
                }
                long pts = baseUs + encoded * 1_000_000 / SAMPLE_RATE;
                encoded += CHUNK_FRAMES;
                feedAudio(bytes, bytes.length, pts, false);
                drainAudio(info, false);
            }
            feedAudio(bytes, 0, baseUs + encoded * 1_000_000 / SAMPLE_RATE, true);
            drainAudio(info, true);
        } catch (Throwable t) {
            Log.e(TAG, "audio loop", t);
        }
    }

    private void feedAudio(byte[] data, int len, long pts, boolean eos) {
        int idx = audio.dequeueInputBuffer(eos ? 100_000 : 20_000);
        if (idx < 0) return;
        ByteBuffer in = audio.getInputBuffer(idx);
        in.clear();
        if (len > 0) in.put(data, 0, Math.min(len, in.remaining()));
        audio.queueInputBuffer(idx, 0, eos ? 0 : Math.min(len, in.capacity()), pts,
                eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
    }

    private void drainAudio(MediaCodec.BufferInfo info, boolean untilEos) {
        long deadline = System.currentTimeMillis() + 1500;
        while (true) {
            int idx = audio.dequeueOutputBuffer(info, untilEos ? 10_000 : 0);
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized (mux) { aFormat = audio.getOutputFormat(); maybeStartMuxer(); }
            } else if (idx >= 0) {
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    synchronized (mux) {
                        long pts = info.presentationTimeUs;
                        if (pts <= lastAPts) pts = lastAPts + 1;
                        lastAPts = pts;
                        write(false, audio.getOutputBuffer(idx), info, pts);
                    }
                }
                audio.releaseOutputBuffer(idx, false);
                if (eos) return;
            } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos || System.currentTimeMillis() > deadline) return;
            }
        }
    }

    // ------------------------------------------------------------------ muxer (call with mux lock)

    private void maybeStartMuxer() {
        if (muxStarted || vFormat == null || (hasAudio && aFormat == null)) return;
        vTrack = muxer.addTrack(vFormat);
        if (hasAudio) aTrack = muxer.addTrack(aFormat);
        muxer.start();
        muxStarted = true;
        // flush samples that arrived before the muxer could start (video starts at a key frame)
        boolean sawKey = false;
        for (Object[] p : pending) {
            boolean isVideo = (Boolean) p[0];
            MediaCodec.BufferInfo bi = (MediaCodec.BufferInfo) p[2];
            if (isVideo && !sawKey) {
                if ((bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) continue;
                sawKey = true;
            }
            ByteBuffer b = (ByteBuffer) p[1];
            muxer.writeSampleData(isVideo ? vTrack : aTrack, b, bi);
            partBytes += bi.size;
        }
        pending.clear();
    }

    private void write(boolean isVideo, ByteBuffer buf, MediaCodec.BufferInfo info, long pts) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        bi.set(0, info.size, pts, info.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        buf.position(info.offset);
        buf.limit(info.offset + info.size);
        if (!muxStarted) {
            if (pending.size() > 600) return;
            ByteBuffer copy = ByteBuffer.allocateDirect(info.size);
            copy.put(buf);
            copy.flip();
            pending.add(new Object[]{isVideo, copy, bi});
            return;
        }
        muxer.writeSampleData(isVideo ? vTrack : aTrack, buf, bi);
        partBytes += info.size;
    }

    /** New file part; called on a video key frame. */
    private void rotateLocked() {
        try {
            muxer.stop();
            muxer.release();
            closePfd();
            files.finished(part, true);
            part++;
            pfd = files.open(part);
            muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            vTrack = muxer.addTrack(vFormat);
            if (hasAudio) aTrack = muxer.addTrack(aFormat);
            muxer.start();
            partBytes = 0;
            syncRequested = false;
        } catch (Exception e) {
            Log.e(TAG, "rotate failed", e);
            muxStarted = false;
            errors.onEngineError("Could not start next file part");
        }
    }

    // ------------------------------------------------------------------ util

    private void closePfd() {
        try { if (pfd != null) pfd.close(); } catch (Exception ignored) { }
    }

    private static short clip(int v) {
        return (short) (v > 32767 ? 32767 : (v < -32768 ? -32768 : v));
    }

    private static long nowUs() { return System.nanoTime() / 1000; }

    private static void join(Thread t) {
        if (t == null) return;
        try { t.join(3000); } catch (InterruptedException ignored) { }
    }
}
