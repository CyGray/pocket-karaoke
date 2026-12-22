package com.cygray.pocketkaraoke;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Standalone regression test, no Android device or dependencies required. */
public final class LatestMicFrameTest {
    public static void main(String[] args) throws InterruptedException {
        AtomicLong time = new AtomicLong();
        LatestMicFrame queue = new LatestMicFrame(2, time::get);
        byte[] packet = new byte[2];
        for (int marker = 1; marker <= 5; marker++) {
            queue.offer(new byte[]{(byte) marker, 0}, 2);
        }
        for (int marker = 3; marker <= 5; marker++) {
            if (queue.take(packet) != 2 || packet[0] != marker) {
                throw new AssertionError("Queue replayed stale audio or reordered fresh PCM");
            }
        }
        queue.offer(new byte[]{6, 0}, 2);
        time.set(TimeUnit.MILLISECONDS.toNanos(31));
        queue.offer(new byte[]{7, 0}, 2);
        if (queue.take(packet) != 2 || packet[0] != 7) {
            throw new AssertionError("Queue replayed an expired frame");
        }
        queue.offer(new byte[]{8, 0}, 2);
        queue.close();
        if (queue.take(packet) != 0) {
            throw new AssertionError("Queue replayed audio after disconnect");
        }
    }
}
