package com.limelight.nvstream;

/**
 * Remembers a launch the host accepted but which never became a stream, and so how long the next one
 * has to wait.
 *
 * <p>Sunshine keeps one accepted launch at a time until the stream's control connection comes up, or
 * for 10 s ({@code ping_timeout}). A second launch in that time is answered with success and then
 * ignored, so the stream fails with the first one's keys. Trying again after a failed or cancelled start
 * therefore failed too, until 10 s had passed.
 *
 * <p>The host is identified by its certificate, because it can have several addresses. Only the last
 * launch is kept: with two hosts in 10 s, the first may fail as it did before.
 *
 * <p>No Android types, so the tests can run it. Any thread may use it.
 */
final class PendingLaunch {

    /** Sunshine's 10 s, and a little for the time its answer was on the way */
    static final long HOLD_MS = 10_500;

    private Object host;
    private long acceptedAt;

    /** The host has just agreed to start a stream. */
    synchronized void onAccepted(Object host, long nowMs) {
        this.host = host;
        acceptedAt = nowMs;
    }

    /** The control connection is up, so the host has let go of the launch. */
    synchronized void onConnected() {
        host = null;
    }

    /** @return how long until this host takes another launch, 0 if it does now */
    synchronized long remainingMs(Object host, long nowMs) {
        if (host == null || !host.equals(this.host)) {
            return 0;
        }
        return Math.max(0, acceptedAt + HOLD_MS - nowMs);
    }
}
