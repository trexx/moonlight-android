package com.limelight.binding.audio;

/**
 * When a dead audio track is replaced, and how often that has happened.
 *
 * <p>The output a track played on can go away while the stream runs, when the TV or receiver is switched
 * or renegotiates its HDMI connection. It can take a while until there is a new one, so the first
 * attempt may fail. Opening a track takes tens of milliseconds on the thread that decodes the audio,
 * which is why there is at most one attempt per {@link #INTERVAL_MS}.
 *
 * <p>Pure, and used on the audio decode thread only.
 */
final class TrackRestarts {

    static final long INTERVAL_MS = 1000;

    private boolean attempted;
    private long lastAttempt;
    private int restarts;

    /** @return true if a new track may be opened now, which then counts as an attempt */
    boolean tryRestart(long nowMs) {
        if (attempted && nowMs - lastAttempt < INTERVAL_MS) {
            return false;
        }
        attempted = true;
        lastAttempt = nowMs;
        return true;
    }

    /** An attempt has worked. */
    void onRestarted() {
        restarts++;
    }

    int getRestarts() {
        return restarts;
    }
}
