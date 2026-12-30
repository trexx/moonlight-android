package com.limelight.binding.video;

/**
 * How many times the decoder may be recovered before its errors are treated as fatal.
 *
 * <p>A codec that fails {@link #MAX_TRIES} times in a row is not going to start working, and trying
 * forever would leave the user watching a frozen frame instead of an error. One that fails now and
 * then and works in between is worth recovering every time, so the count starts again after
 * {@link #QUIET_MS} without a recovery. It used to run for the whole session, and the tenth hiccup in
 * an evening of play ended the stream.
 *
 * <p>Not thread safe. The caller holds the lock that recovery itself runs under.
 */
final class RecoveryBudget {

    static final int MAX_TRIES = 10;

    /** How long the decoder has to go without a recovery for the earlier ones to be forgotten. */
    static final long QUIET_MS = 60_000;

    private int tries;
    private long lastTryMs;

    /** @return true if the decoder has used up its tries and must not be recovered again */
    boolean isSpent(long nowMs) {
        forgetOldTries(nowMs);
        return tries >= MAX_TRIES;
    }

    /** Call for each recovery. @return its number, counted from 1 */
    int spend(long nowMs) {
        forgetOldTries(nowMs);
        lastTryMs = nowMs;
        return ++tries;
    }

    /** Forgets every recovery so far. For a restart we asked for, which says nothing about health. */
    void reset() {
        tries = 0;
    }

    private void forgetOldTries(long nowMs) {
        if (nowMs - lastTryMs >= QUIET_MS) {
            tries = 0;
        }
    }
}
