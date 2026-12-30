package com.limelight.nvstream;

import java.util.concurrent.Semaphore;

/**
 * One connection's claim on moonlight-core, which holds global state and can serve one at a time.
 *
 * <p>Starting takes seconds and runs on its own thread, and the user can leave at any moment. This
 * settles who gives the claim back: if {@link #stop} comes first, {@link #acquire} fails and there is
 * nothing to undo. Otherwise the caller of {@code stop()} is told that the claim is held, and ends what
 * was started.
 *
 * <p>{@link #release} gives back only what this connection holds. {@code NvConnection.stop()} used to
 * release without asking, so a stop that came before the claim, or a second one, let two connections
 * into moonlight-core together.
 *
 * <p>No Android types and no logging, so the tests can run it.
 */
final class ConnectionSlot {

    private final Semaphore core;
    private boolean held;
    private volatile boolean stopped;

    /** @param core the semaphore shared by all connections, with one permit */
    ConnectionSlot(Semaphore core) {
        this.core = core;
    }

    /**
     * Waits until no other connection uses moonlight-core.
     *
     * @return true if this connection has it now, false if it was stopped
     */
    boolean acquire() throws InterruptedException {
        core.acquire();
        synchronized (this) {
            if (stopped) {
                core.release();
                return false;
            }
            held = true;
            return true;
        }
    }

    /**
     * Stops this connection for good.
     *
     * @return true if it holds moonlight-core, so there may be something to end there. If false, it
     *         never will.
     */
    synchronized boolean stop() {
        stopped = true;
        notifyAll();
        return held;
    }

    boolean isStopped() {
        return stopped;
    }

    synchronized boolean isHeld() {
        return held;
    }

    /** Lets the next connection in, if this one was in. */
    synchronized void release() {
        if (held) {
            held = false;
            core.release();
        }
    }

    /** Like {@code Thread.sleep()}, but {@link #stop} ends it at once. */
    synchronized void sleep(long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000;
        long left;
        while (!stopped && (left = end - System.nanoTime()) > 0) {
            // Rounded up, because wait(0) waits forever
            wait(left / 1_000_000 + 1);
        }
    }
}
