package com.limelight.nvstream;

import java.util.function.BooleanSupplier;

/**
 * The retry loop around the app launch stage, split from {@link NvConnection} so that every way
 * it can end is reachable from a JVM test.
 *
 * <p>A host that has just woken up can accept the connection while Sunshine is still
 * initialising, and the launch then fails in a way that succeeds moments later. That is what the
 * retries are for, and only failures that can be that are retried. A host that answered with a
 * specific reason - this client is not paired, the app is not in its list, the running session
 * belongs to another device - will give the same answer in two seconds, so those fail at once.
 *
 * <p>The decision used to belong to the listener: {@code stageFailed()} returned whether to
 * retry, and {@code Game} said yes to any failure without an error code. But only this loop knows
 * how many attempts are left, and once the budget ran out it returned without reporting anything,
 * because the listener had answered "retry" to the last failure as well. The stream then sat on
 * "Waiting for the host to be ready…" for good, with no dialog and no way forward but Back. Here
 * {@link #run} reports exactly one final failure whenever it gives up, which the tests pin.
 *
 * <p>If the user leaves in the meantime the loop ends without a report, as there is nobody left to
 * tell. An attempt that is under way checks for itself before it launches or quits anything.
 *
 * <p>No logging, so the tests can run it: the caller reports through {@link Reporter}.
 */
final class LaunchRetry {
    /** Attempts in total, the first included. */
    static final int ATTEMPTS = 5;
    /** Pause between attempts, long enough for a waking host to move on. */
    static final long RETRY_DELAY_MS = 2000;

    private LaunchRetry() {
    }

    /**
     * Why one launch attempt failed.
     *
     * @param message   text for the user, or null if the failure has none of its own
     * @param portFlags {@code MoonBridge.ML_PORT_FLAG_*} bits for the ports the failure implicates
     * @param errorCode the host's HTTP error code, or 0 if it did not send one
     * @param retryable whether trying again could succeed (see the class comment)
     */
    record Failure(String message, int portFlags, int errorCode, boolean retryable) {
        /** The host gave a specific reason that a retry would only repeat. */
        static Failure definitive(String message) {
            return new Failure(message, 0, 0, false);
        }

        /** A failure with no specific reason, which a host that is still starting can cause. */
        static Failure retryable(String message) {
            return new Failure(message, 0, 0, true);
        }
    }

    /** One launch attempt. */
    interface Attempt {
        /** @return null if the app is running and the stream may begin, else why not */
        Failure run();
    }

    /** Where the loop's progress goes. */
    interface Reporter {
        /** Attempt {@code attempt} (1-based) failed and another follows after the delay. */
        void retrying(Failure failure, int attempt);

        /**
         * The launch has failed for good, on attempt {@code attempt} (1-based). Called at most
         * once per {@link #run}.
         */
        void failed(Failure failure, int attempt);
    }

    /** Waits between attempts, and returns early if the connection is stopped. */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * Runs attempts until one succeeds, one fails for good, {@link #ATTEMPTS} have failed, or the
     * connection is stopped. An interrupt counts as a stop.
     *
     * @param stopped whether the connection has been stopped
     * @return true if an attempt succeeded, even if the connection was stopped during it
     */
    static boolean run(Attempt attempt, Reporter reporter, Sleeper sleeper, BooleanSupplier stopped) {
        for (int attemptNumber = 1; !stopped.getAsBoolean(); attemptNumber++) {
            Failure failure = attempt.run();
            if (failure == null) {
                return true;
            }

            if (stopped.getAsBoolean()) {
                return false;
            }

            if (!failure.retryable() || attemptNumber >= ATTEMPTS) {
                reporter.failed(failure, attemptNumber);
                return false;
            }

            reporter.retrying(failure, attemptNumber);
            try {
                sleeper.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
