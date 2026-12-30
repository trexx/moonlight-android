package com.limelight.binding.input.driver;

/**
 * How often USB pads that failed while plugged in may be claimed again.
 *
 * <p>One transfer that fails says little, and without a second attempt the pad stayed dead until it
 * was unplugged. A pad that keeps failing would come and go on the host all evening, so there are at
 * most {@link #MAX_RETAKES} attempts in {@link #WINDOW_MS}.
 *
 * <p>Pure, and not thread safe: used on the main thread only.
 */
final class RetakeLimit {

    static final int MAX_RETAKES = 5;
    static final long WINDOW_MS = 60_000;

    // The times of the last attempts, the oldest at next
    private final long[] times = new long[MAX_RETAKES];
    private int count;
    private int next;

    /** @return true if a pad may be claimed again now, which then counts as an attempt */
    boolean tryRetake(long nowMs) {
        if (count == MAX_RETAKES && nowMs - times[next] < WINDOW_MS) {
            return false;
        }

        times[next] = nowMs;
        next = (next + 1) % MAX_RETAKES;
        count = Math.min(count + 1, MAX_RETAKES);
        return true;
    }
}
