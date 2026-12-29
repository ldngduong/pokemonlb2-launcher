package me.magnum.melonds.legend;

import com.dsemu.drastic.DraSticJNI;

/** Counts the frames the DraStic core finishes. waitScreen returns each time the core completes a DS screen. */
final class DraSticFrames {
    // Both screens of one frame are signalled together. Fast forward at 4x leaves more than 4 ms between frames.
    // Without a limit the count stops at 400 frames per second.
    private static final long SAME_FRAME = 2_500_000L;
    // The core creates its screen lock while the game opens.
    private static final long START_DELAY = 3000;

    private final Object lock = new Object();
    private Thread worker;
    private volatile boolean stopped;
    private int frames;
    private long previous;
    private long longest;
    private long measuredFrom;

    void start() {
        if (worker != null || stopped) return;
        worker = new Thread(() -> {
            try {
                Thread.sleep(START_DELAY);
            } catch (InterruptedException closing) {
                return;
            }
            resume();
            while (!stopped) {
                DraSticJNI.waitScreen();
                add(System.nanoTime());
            }
        }, "legend-frame-counter");
        worker.setDaemon(true);
        worker.start();
    }

    private void add(long now) {
        synchronized (lock) {
            long gap = now - previous;
            if (gap < SAME_FRAME) return;
            previous = now;
            frames++;
            longest = Math.max(longest, gap);
        }
    }

    /** Forget the time the game was paused. */
    void resume() {
        synchronized (lock) {
            previous = measuredFrom = System.nanoTime();
            frames = 0;
            longest = 0;
        }
    }

    void resumeIfStarted() {
        if (measuring()) resume();
    }

    /** {frames per second, longest wait for a frame in ms} since the last call, or null before the first frame. */
    int[] measure() {
        synchronized (lock) {
            if (measuredFrom == 0) return null;
            long now = System.nanoTime();
            long time = Math.max(1, now - measuredFrom);
            int[] result = {Math.round(frames * 1e9f / time), (int) (Math.max(longest, now - previous) / 1_000_000)};
            measuredFrom = now;
            frames = 0;
            longest = 0;
            return result;
        }
    }

    /** Must end before the core frees its screen lock. Safe to call twice and from any thread. */
    void stop() {
        stopped = true;
        Thread waiting = worker;
        if (waiting == null || waiting == Thread.currentThread()) return;
        waiting.interrupt();
        boolean interrupted = false;
        while (waiting.isAlive()) {
            // A signal sent just before the thread starts to wait is lost, so repeat it.
            if (measuring()) DraSticJNI.signalScreen();
            try {
                waiting.join(4);
            } catch (InterruptedException closing) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private boolean measuring() {
        synchronized (lock) {
            return measuredFrom != 0;
        }
    }
}
