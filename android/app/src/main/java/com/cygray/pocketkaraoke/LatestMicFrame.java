package com.cygray.pocketkaraoke;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** A short FIFO that favors fresh PCM. No socket call holds the monitor. */
final class LatestMicFrame {
    static final long STALLED_WRITE_NS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long MAX_PACKET_AGE_NS = TimeUnit.MILLISECONDS.toNanos(30);
    private static final int PACKETS = 3; // ~15 ms; room for regular capture bursts.
    private final byte[][] frames;
    private final LongSupplier now;
    private final int[] lengths = new int[PACKETS];
    private final long[] capturedAt = new long[PACKETS];
    private int head;
    private int size;
    private boolean closed;

    LatestMicFrame(int capacity) {
        this(capacity, System::nanoTime);
    }

    LatestMicFrame(int capacity, LongSupplier now) {
        frames = new byte[PACKETS][capacity];
        this.now = now;
    }

    synchronized void offer(byte[] data, int count) {
        if (closed) return;
        if (size == PACKETS) {
            head = (head + 1) % PACKETS;
            size--;
        }
        int tail = (head + size) % PACKETS;
        System.arraycopy(data, 0, frames[tail], 0, count);
        lengths[tail] = count;
        capturedAt[tail] = now.getAsLong();
        size++;
        notifyAll();
    }

    synchronized int take(byte[] target) throws InterruptedException {
        for (;;) {
            while (size == 0 && !closed) wait();
            if (closed) return 0;
            int slot = head;
            head = (head + 1) % PACKETS;
            size--;
            if (now.getAsLong() - capturedAt[slot] >= MAX_PACKET_AGE_NS) continue;
            int count = lengths[slot];
            System.arraycopy(frames[slot], 0, target, 0, count);
            return count;
        }
    }

    synchronized void close() {
        closed = true;
        size = 0;
        notifyAll();
    }
}
