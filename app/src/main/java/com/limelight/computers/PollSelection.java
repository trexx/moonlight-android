package com.limelight.computers;

/**
 * Decides which of a host's addresses to use while all of them are being asked at once.
 *
 * <p>The addresses have an order of preference, the local one first: streaming over the internet
 * address from inside the same network is slower or does not work. But a preferred address that is
 * dead, such as the local one when away from home, says so only by timing out, which takes seconds, and
 * the host was shown as offline until then although another address had answered. So a better address
 * gets {@link #GRACE_MS} after the first answer to come in as well.
 *
 * <p>Not thread-safe. No Android types, so the tests can run it.
 */
final class PollSelection {

    /** A host in the same network that is awake answers in well under this. */
    static final long GRACE_MS = 600;

    /** Not decided yet. */
    static final int UNDECIDED = -1;
    /** No address works. */
    static final int NONE = -2;

    private final boolean[] finished;
    private final boolean[] answered;
    private boolean anyAnswer;
    private long firstAnswerAt;

    /** @param count the number of addresses. They are known by their index, the best one first. */
    PollSelection(int count) {
        finished = new boolean[count];
        answered = new boolean[count];
    }

    /** An address has answered, or failed to. */
    void onFinished(int index, boolean answer, long nowMs) {
        finished[index] = true;
        answered[index] = answer;
        if (answer && !anyAnswer) {
            anyAnswer = true;
            firstAnswerAt = nowMs;
        }
    }

    /** @return the address to use, {@link #UNDECIDED} or {@link #NONE} */
    int select(long nowMs) {
        boolean graceOver = anyAnswer && nowMs - firstAnswerAt >= GRACE_MS;
        for (int i = 0; i < finished.length; i++) {
            if (answered[i]) {
                return i;
            }
            if (!finished[i] && !graceOver) {
                return UNDECIDED;
            }
        }
        return NONE;
    }

    /**
     * @return how long to wait for the next answer before asking {@link #select} again, or 0 if only
     *         an answer can change anything
     */
    long waitMs(long nowMs) {
        return anyAnswer ? Math.max(1, firstAnswerAt + GRACE_MS - nowMs) : 0;
    }
}
