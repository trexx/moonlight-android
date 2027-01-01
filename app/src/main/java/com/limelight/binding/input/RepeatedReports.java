package com.limelight.binding.input;

/**
 * Recognises a report from a USB-driven pad that says nothing new, so that it is not sent.
 *
 * <p>Such a pad reports on its own schedule whether or not anything changed; a Pro Controller does so
 * about 120 times a second once its motion sensor is on. Each of those became a JNI call, a queue
 * insert and a reliable packet, with the pad lying on the table. Pads that Android drives never had
 * this, because Android only delivers an event when something changes.
 *
 * <p>Skipping is safe because buttons and sticks are sent reliably: the host still has what was sent
 * last. That stops being true when something other than a report changes what the host was told for
 * this pad, such as the pad turning into a mouse. Call {@link #sendNext} then.
 *
 * <p>Compare the values as they are sent, after the deadzone, so that a stick that trembles inside it
 * counts as still.
 *
 * <p>Reports come from one thread at a time, which the caller's lock sees to. {@link #sendNext} may be
 * called from any thread, after the change it is about. No allocation: this runs for every report.
 */
final class RepeatedReports {

    private volatile boolean sendNext = true;

    private int buttons;
    private short leftStickX, leftStickY, rightStickX, rightStickY;
    private byte leftTrigger, rightTrigger;

    /** Makes the next report count as new, whatever it says. */
    void sendNext() {
        sendNext = true;
    }

    /** @return true if this report equals the one before it. If not, it is remembered. */
    boolean isRepeat(int buttons, short leftStickX, short leftStickY,
                     short rightStickX, short rightStickY,
                     byte leftTrigger, byte rightTrigger) {
        if (!sendNext && buttons == this.buttons &&
                leftStickX == this.leftStickX && leftStickY == this.leftStickY &&
                rightStickX == this.rightStickX && rightStickY == this.rightStickY &&
                leftTrigger == this.leftTrigger && rightTrigger == this.rightTrigger) {
            return true;
        }

        // Cleared before the caller sends, so that a change made meanwhile asks for one more
        sendNext = false;
        this.buttons = buttons;
        this.leftStickX = leftStickX;
        this.leftStickY = leftStickY;
        this.rightStickX = rightStickX;
        this.rightStickY = rightStickY;
        this.leftTrigger = leftTrigger;
        this.rightTrigger = rightTrigger;
        return false;
    }
}
