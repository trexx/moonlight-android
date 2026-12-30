package com.limelight.binding.input;

/**
 * Keeps a button pressed on the host for at least {@link #MIN_HOLD_MS}, so that a game which reads its
 * input once per frame cannot miss a short tap.
 *
 * <p>The release of a short tap waits here. So does everything the pad sends after it, in order:
 * letting a second press of the same button through first would turn two taps into one, and the
 * release would then let go of a button that is held. Without a short tap nothing waits.
 *
 * <p>All times are uptimes in milliseconds. The hold is measured on the events' own times, because
 * what counts is the time between the two packets, and both events took about as long to get here. A
 * press that had to wait itself went out later than its event says, and its hold begins only then.
 *
 * <p>One instance per pad, used on the main thread only. It allocates nothing after it is created.
 *
 * @param <T> the event, {@code KeyEvent} in the app
 */
final class TapQueue<T> {

    static final int MIN_HOLD_MS = 25;

    // Far more than a pad can send in the time that anything waits
    static final int CAPACITY = 32;

    private final Object[] events = new Object[CAPACITY];
    private final boolean[] isPress = new boolean[CAPACITY];
    // When the button was pressed, for a release as well
    private final long[] pressedAt = new long[CAPACITY];
    // The earliest time for the event by what was known when it arrived. Its press can still be waiting
    // in front of it, so nextTime() looks again.
    private final long[] notBefore = new long[CAPACITY];
    private int first;
    private int size;

    // The last time that anything had to wait: from when, and when the last press in it was sent. A
    // press from in between was sent at the end of that time or before it.
    private long waitingSince;
    private long delayedPressSentAt;

    /**
     * @return true if the press has to wait, and is in the queue now. False if the caller should send
     *         it at once.
     */
    boolean offerPress(T event, long nowMs) {
        return size != 0 && add(event, true, nowMs, nowMs);
    }

    /**
     * @param downTime when the button went down, by the event
     * @param eventTime when it went up, by the event
     * @return as for {@link #offerPress}
     */
    boolean offerRelease(T event, long downTime, long eventTime, long nowMs) {
        long pressed = nowMs - eventTime + downTime;
        long earliest = releaseTime(pressed);
        if (size == 0) {
            if (earliest <= nowMs) {
                return false;
            }
            waitingSince = nowMs;
        }
        return add(event, false, pressed, earliest);
    }

    /** @return the earliest time to let go of a button that was pressed at this time */
    private long releaseTime(long pressed) {
        boolean pressWaited = pressed >= waitingSince && pressed < delayedPressSentAt;
        return (pressWaited ? delayedPressSentAt : pressed) + MIN_HOLD_MS;
    }

    private boolean add(T event, boolean press, long pressed, long earliest) {
        if (size == CAPACITY) {
            return false;
        }

        int index = (first + size) % CAPACITY;
        events[index] = event;
        isPress[index] = press;
        pressedAt[index] = pressed;
        notBefore[index] = earliest;
        size++;
        return true;
    }

    /** @return true if nothing more fits, and the caller has to take everything out first */
    boolean isFull() {
        return size == CAPACITY;
    }

    boolean isEmpty() {
        return size == 0;
    }

    /** @return when {@link #poll} will have the next event. Only if the queue is not empty. */
    long nextTime() {
        return isPress[first] ? notBefore[first] : Math.max(notBefore[first], releaseTime(pressedAt[first]));
    }

    /** @return the next event if its time has come, taken out of the queue, or null */
    T poll(long nowMs) {
        return size == 0 || nowMs < nextTime() ? null : remove(nowMs);
    }

    /** @return the next event, whether or not its time has come, or null */
    T pollEarly(long nowMs) {
        return size == 0 ? null : remove(nowMs);
    }

    @SuppressWarnings("unchecked")
    private T remove(long nowMs) {
        if (isPress[first]) {
            delayedPressSentAt = nowMs;
        }

        T event = (T) events[first];
        events[first] = null;
        first = (first + 1) % CAPACITY;
        size--;
        return event;
    }
}
