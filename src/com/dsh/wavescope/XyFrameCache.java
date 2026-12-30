package com.dsh.wavescope;

import java.io.IOException;
import java.util.ArrayDeque;

/**
 * Off-thread 60 fps XY geometry pre-renderer for imported files.
 *
 * The decoded PCM is already available as a random-access file. A background
 * thread keeps a small window of upcoming 1/60 s frames converted into
 * phosphor-bitmap coordinates, so the UI thread only copies and draws points.
 * Every frame holds all samples in its 1/60 s interval; nothing is resampled.
 */
final class XyFrameCache {
    static final int FPS = 60;
    private static final int PREFETCH_FRAMES = 90;

    private static final class Transform {
        final float cx;
        final float cy;
        final float gainX;
        final float gainY;
        final float cell;
        final boolean swap;
        final boolean mirrorX;
        final boolean mirrorY;
        final boolean pixelMode;

        Transform(float cx, float cy, float gainX, float gainY, float cell,
                  boolean swap, boolean mirrorX, boolean mirrorY, boolean pixelMode) {
            this.cx = cx;
            this.cy = cy;
            this.gainX = gainX;
            this.gainY = gainY;
            this.cell = cell;
            this.swap = swap;
            this.mirrorX = mirrorX;
            this.mirrorY = mirrorY;
            this.pixelMode = pixelMode;
        }

        boolean sameAs(Transform o) {
            return o != null
                    && Float.compare(cx, o.cx) == 0
                    && Float.compare(cy, o.cy) == 0
                    && Float.compare(gainX, o.gainX) == 0
                    && Float.compare(gainY, o.gainY) == 0
                    && Float.compare(cell, o.cell) == 0
                    && swap == o.swap
                    && mirrorX == o.mirrorX
                    && mirrorY == o.mirrorY
                    && pixelMode == o.pixelMode;
        }
    }

    private static final class FrameData {
        long index;
        int count;
        float[] points;
        float peakDb;
    }

    private final PcmFileSource source;
    private final int sampleRate;
    private final int channels;
    private final long totalFrames;
    private final int totalXyFrames;
    private final Object lock = new Object();
    private final ArrayDeque<FrameData> ready = new ArrayDeque<>();
    private final ArrayDeque<FrameData> spare = new ArrayDeque<>();

    private Thread thread;
    private volatile boolean running;
    private Transform transform;
    private long nextIndex = -1L;
    private long requestedFrame = -1L;
    private volatile float lastPeakDb = -120.0f;
    private short[] pcmScratch = new short[0];

    XyFrameCache(PcmFileSource source) {
        this.source = source;
        this.sampleRate = source.sampleRate;
        this.channels = source.channels;
        this.totalFrames = source.totalFrames;
        long frames = totalFrames <= 0L ? 1L
                : (totalFrames * FPS + sampleRate - 1L) / sampleRate;
        this.totalXyFrames = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, frames));
    }

    int getSampleRate() {
        return sampleRate;
    }

    int getChannels() {
        return channels;
    }

    int getFrameCount() {
        return totalXyFrames;
    }

    float getLastPeakDb() {
        return lastPeakDb;
    }

    int frameIndexAt(long positionUs) {
        long index = Math.max(0L, positionUs) * FPS / 1_000_000L;
        if (index >= totalXyFrames) index = totalXyFrames - 1L;
        return (int) index;
    }

    void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
            thread = new Thread(this::run, "WaveScope-XY");
            thread.setDaemon(true);
            thread.start();
        }
    }

    void stop() {
        Thread t;
        synchronized (lock) {
            running = false;
            lock.notifyAll();
            while (!ready.isEmpty()) recycle(ready.pollFirst());
            nextIndex = -1L;
            t = thread;
            thread = null;
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void setTransform(float cx, float cy, float gainX, float gainY, float cell,
                      boolean swap, boolean mirrorX, boolean mirrorY, boolean pixelMode) {
        Transform next = new Transform(cx, cy, gainX, gainY, cell,
                swap, mirrorX, mirrorY, pixelMode);
        synchronized (lock) {
            if (next.sameAs(transform)) return;
            transform = next;
            while (!ready.isEmpty()) recycle(ready.pollFirst());
            nextIndex = requestedFrame >= 0L ? requestedFrame : -1L;
            lock.notifyAll();
        }
    }

    void requestFrame(long index) {
        final long wanted = clampIndex(index);
        synchronized (lock) {
            if (wanted == requestedFrame && !ready.isEmpty()) return;
            requestedFrame = wanted;
            while (!ready.isEmpty() && ready.peekFirst().index < wanted) {
                recycle(ready.pollFirst());
            }
            if (ready.isEmpty() || ready.peekFirst().index > wanted) {
                while (!ready.isEmpty()) recycle(ready.pollFirst());
                nextIndex = wanted;
            } else if (nextIndex < wanted) {
                nextIndex = wanted;
            }
            lock.notifyAll();
        }
    }

    /**
     * Copies the newest {@code maxPoints} points of one pre-rendered frame.
     *
     * @return number of points copied (0 when the frame is not ready yet)
     */
    int copyFrame(long index, float[] dst, int maxPoints) {
        final long wanted = clampIndex(index);
        synchronized (lock) {
            while (!ready.isEmpty() && ready.peekFirst().index < wanted) {
                recycle(ready.pollFirst());
            }
            FrameData frame = find(wanted);
            if (frame == null) return 0;
            ready.remove(frame);
            int n = Math.min(frame.count, Math.min(maxPoints, dst.length / 2));
            int from = frame.count - n;
            System.arraycopy(frame.points, from * 2, dst, 0, n * 2);
            lastPeakDb = frame.peakDb;
            recycle(frame);
            return n;
        }
    }

    private FrameData find(long index) {
        for (FrameData f : ready) {
            if (f.index == index) return f;
            if (f.index > index) break;
        }
        return null;
    }

    private long clampIndex(long index) {
        if (index < 0L) return 0L;
        long last = totalXyFrames - 1L;
        return Math.min(index, last);
    }

    private void recycle(FrameData frame) {
        if (frame == null) return;
        if (spare.size() < PREFETCH_FRAMES + 4) {
            frame.index = -1L;
            frame.count = 0;
            spare.addLast(frame);
        }
    }

    private FrameData obtain(long index, int points) {
        FrameData f;
        synchronized (lock) {
            f = spare.pollFirst();
        }
        if (f == null) f = new FrameData();
        int needed = points * 2;
        if (f.points == null || f.points.length < needed) {
            f.points = new float[Math.max(256, needed)];
        }
        f.index = index;
        f.count = 0;
        f.peakDb = -120.0f;
        return f;
    }

    private void run() {
        while (true) {
            Transform t;
            long idx;
            synchronized (lock) {
                while (running && (transform == null || nextIndex < 0L
                        || ready.size() >= PREFETCH_FRAMES)) {
                    try {
                        lock.wait(50L);
                    } catch (InterruptedException e) {
                        if (!running) return;
                    }
                    if (!running) return;
                }
                if (!running) return;
                if (nextIndex < requestedFrame) nextIndex = requestedFrame;
                t = transform;
                idx = nextIndex;
            }

            FrameData frame = produce(idx, t);
            if (frame == null) {
                synchronized (lock) {
                    running = false;
                    thread = null;
                }
                return;
            }

            synchronized (lock) {
                if (running && transform == t && idx == nextIndex
                        && ready.size() < PREFETCH_FRAMES) {
                    ready.addLast(frame);
                    nextIndex = idx + 1L;
                    lock.notifyAll();
                } else {
                    recycle(frame);
                }
            }
        }
    }

    private FrameData produce(long index, Transform t) {
        final long start;
        final long end;
        try {
            start = sampleFrame(index);
            end = sampleFrame(index + 1L);
        } catch (ArithmeticException e) {
            return null;
        }
        int count = (int) Math.max(0L, Math.min(end, totalFrames) - start);
        FrameData frame = obtain(index, count);
        if (count <= 0) {
            return frame;
        }

        int delay = channels >= 2 ? 0 : Math.max(1, Math.round(sampleRate * 0.0005f));
        long readStart = Math.max(0L, start - delay);
        int readFrames = (int) Math.min(end, totalFrames) - (int) readStart;
        int samples = readFrames * channels;
        if (pcmScratch.length < samples) pcmScratch = new short[samples];
        try {
            int got = source.readFrames(readStart, readFrames, pcmScratch);
            if (got < readFrames) readFrames = got;
        } catch (IOException | RuntimeException e) {
            synchronized (lock) {
                running = false;
            }
            return null;
        }
        if (readFrames <= 0) return frame;

        float[] points = frame.points;
        int maxAbs = 0;
        int n = 0;
        final float invScale = 1.0f / 32768.0f;
        for (int k = 0; k < count; k++) {
            long i = start + k;
            if (i >= readStart + readFrames) break;
            int base = (int) (i - readStart) * channels;
            if (base + channels > readFrames * channels) break;
            float xv;
            float yv;
            if (channels >= 2) {
                xv = pcmScratch[base] * invScale;
                yv = pcmScratch[base + 1] * invScale;
            } else {
                long delayed = i - delay;
                if (delayed < 0L) delayed = 0L;
                if (delayed < readStart) delayed = readStart;
                int dbase = (int) (delayed - readStart);
                if (dbase >= readFrames) break;
                xv = pcmScratch[dbase] * invScale;
                yv = pcmScratch[base] * invScale;
            }
            int abs = Math.abs((int) pcmScratch[base]);
            if (channels >= 2) {
                int absR = Math.abs((int) pcmScratch[base + 1]);
                if (absR > abs) abs = absR;
            }
            if (abs > maxAbs) maxAbs = abs;
            if (t.swap) {
                float tmp = xv;
                xv = yv;
                yv = tmp;
            }
            if (t.mirrorX) xv = -xv;
            if (t.mirrorY) yv = -yv;
            float px = t.cx + xv * t.gainX;
            float py = t.cy - yv * t.gainY;
            if (t.pixelMode && t.cell > 0.0f) {
                px = Math.round(px / t.cell) * t.cell;
                py = Math.round(py / t.cell) * t.cell;
            }
            points[n * 2] = px;
            points[n * 2 + 1] = py;
            n++;
        }
        frame.count = n;
        frame.peakDb = maxAbs > 0
                ? 20.0f * (float) Math.log10(maxAbs / 32768.0f) : -120.0f;
        return frame;
    }

    private long sampleFrame(long index) {
        return (long) Math.floor(index * (double) sampleRate / FPS);
    }
}
