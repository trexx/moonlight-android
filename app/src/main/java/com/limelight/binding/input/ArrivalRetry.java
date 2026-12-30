package com.limelight.binding.input;

/**
 * Decides what one attempt to report a controller's arrival to the host means, for
 * {@code ControllerHandler.reportControllerArrival()}.
 *
 * <p>A controller that sends input is assigned at once, which can be before the stream is up: the USB
 * driver service starts from {@code Game.onCreate()}, long before the connection, and a Pro
 * Controller reports ~120 times a second from the moment it is claimed. An arrival sent then fails
 * (moonlight-common-c returns -2 while the input stream is not initialised), so it stays pending and
 * is retried with the controller's next input and once when the stream is up, until the host takes it.
 *
 * <p>The outcome carries both what the controller context should remember and whether the caller
 * should log. Only the two transitions are logged - the first deferral and the eventual success -
 * because a pending arrival is retried on every report, and a line per attempt would flood logcat
 * at ~120 lines a second until the stream is up.
 *
 * <p>Split out so the decision can be tested on a JVM: {@code ControllerHandler} needs an
 * {@code InputManager} and a live connection. It touches no Android type and does not log; the
 * caller logs, as {@code FramePacingSelector}'s caller does.
 *
 * <p>Also answers whether a device has an arrival to send at all, and whether the host knows a
 * controller yet, which holds a USB pad's battery back until its arrival has gone out.
 *
 * <p>Latency: {@link #outcome} runs on the input path, but only for a controller whose arrival is
 * still pending, which means only before the stream is up. It is one static call returning a
 * preallocated constant: no allocation and no dispatch. {@link #hostKnows} runs once per battery
 * change, off the input path.
 */
final class ArrivalRetry {

    /** What one attempt to send an arrival amounted to. */
    enum Outcome {
        /** Sent on the first attempt, the normal case once the stream is up. Nothing to log. */
        SENT(false, false),
        /** The first attempt failed. Pending from now on; log once. */
        DEFERRED(true, true),
        /** A retry failed too. Still pending; already logged when it was deferred. */
        STILL_PENDING(true, false),
        /** A retry succeeded. No longer pending; log once. */
        SENT_AFTER_RETRY(false, true);

        /** Whether the arrival must be retried with the controller's next input. */
        final boolean pending;
        /** Whether this attempt changed the pending state, and so deserves a log line. */
        final boolean shouldLog;

        Outcome(boolean pending, boolean shouldLog) {
            this.pending = pending;
            this.shouldLog = shouldLog;
        }
    }

    private ArrivalRetry() {
    }

    /**
     * Whether the host knows this controller yet, so that a report about it can go out. A battery
     * event for a controller the host has no arrival for fails while the stream is not up, the
     * same as the arrival does, or is filed under a player number the controller has not
     * claimed. Nothing retries a battery event, so one sent too early is lost until the level
     * next moves. The caller holds it until this is true instead.
     *
     * @param assigned       whether the controller has a player number
     * @param arrivalPending whether its arrival is still waiting to be retried
     */
    static boolean hostKnows(boolean assigned, boolean arrivalPending) {
        return assigned && !arrivalPending;
    }

    /**
     * Whether the host needs to be told about this device. The host keeps the first arrival for a
     * player number and ignores the rest, so one from a TV remote or from the touchpad half of a pad
     * would give player 1 the wrong type, without rumble or motion.
     *
     * @param hasSticks      whether this is a pad and not something that shares a pad's number
     * @param numberPresent  whether its number is in the mask sent with every packet. If not, the host
     *                       would remove the controller again with the first packet.
     * @param padHasNumber   whether a pad already has this number
     */
    static boolean isNeeded(boolean hasSticks, boolean numberPresent, boolean padHasNumber) {
        return hasSticks || (numberPresent && !padHasNumber);
    }

    /**
     * @param wasPending whether an earlier attempt for this controller had already failed
     * @param sent whether the host took this attempt
     */
    static Outcome outcome(boolean wasPending, boolean sent) {
        if (sent) {
            return wasPending ? Outcome.SENT_AFTER_RETRY : Outcome.SENT;
        }
        return wasPending ? Outcome.STILL_PENDING : Outcome.DEFERRED;
    }
}
