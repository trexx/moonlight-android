package com.limelight.ui;

/**
 * Decides when the stream's window takes part in soft keyboard input.
 *
 * <p>While a window can receive text, Android sends its stick and captured mouse events to the
 * keyboard's process first and delivers them only when that answers. Nobody types during a game, so
 * the window stays out of it, with {@code FLAG_ALT_FOCUSABLE_IM}, until the keyboard is asked for.
 *
 * <p>Opening takes a few steps, because Android ignores a request to show the keyboard until the
 * window manager and the keyboard have both noticed that the window accepts text again, and nothing
 * reports that moment. So the request is repeated until the keyboard is visible.
 *
 * <p>Pure, and used on the main thread only. The caller makes the window join, calls {@link #next}
 * after the delays given here, and carries out what it returns.
 */
public final class SoftKeyboardFocus {

    /** What to do now. */
    public enum Step {
        /** Ask Android to show the keyboard, and call again after {@link #RETRY_MS}. */
        SHOW,
        /** Take the window out of soft keyboard input again. */
        LEAVE,
        /** The keyboard is open. */
        NOTHING
    }

    /** From making the window join to the first {@link #next}. */
    public static final int JOIN_MS = 100;
    public static final int RETRY_MS = 200;
    /** From the keyboard closing to {@link #next}, so that its closing animation is over. */
    public static final int CLOSE_MS = 500;

    static final int ATTEMPTS = 5;

    private int attemptsLeft;
    private boolean visible;

    /** The user asked for the keyboard. Make the window join first. */
    public void open() {
        attemptsLeft = ATTEMPTS;
    }

    /**
     * @return true if the keyboard has just closed. Call {@link #next} after {@link #CLOSE_MS} then,
     *         instead of any call that is still due.
     */
    public boolean onVisibility(boolean nowVisible) {
        boolean closed = visible && !nowVisible;
        visible = nowVisible;
        if (closed) {
            attemptsLeft = 0;
        }
        return closed;
    }

    /** @return what to do now */
    public Step next() {
        if (visible) {
            return Step.NOTHING;
        }
        if (attemptsLeft == 0) {
            return Step.LEAVE;
        }
        attemptsLeft--;
        return Step.SHOW;
    }
}
