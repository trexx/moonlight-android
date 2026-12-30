package com.limelight.computers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for which of a host's addresses is used. 0 is the local one, 1 the entered one, 2 IPv6. */
class PollSelectionTest {

    private static final long GRACE = PollSelection.GRACE_MS;

    private final PollSelection selection = new PollSelection(3);

    @Test
    @DisplayName("the best address is used as soon as it answers")
    void bestAnswers() {
        assertEquals(PollSelection.UNDECIDED, selection.select(0));
        assertEquals(0, selection.waitMs(0));
        selection.onFinished(0, true, 10);
        assertEquals(0, selection.select(10));
    }

    @Test
    @DisplayName("a dead local address holds up another one only for the grace time")
    void deadLocal() {
        selection.onFinished(1, true, 100);
        assertEquals(PollSelection.UNDECIDED, selection.select(100));
        assertEquals(GRACE, selection.waitMs(100));
        assertEquals(PollSelection.UNDECIDED, selection.select(100 + GRACE - 1));
        assertEquals(1, selection.select(100 + GRACE));
    }

    @Test
    @DisplayName("a better address that answers within the grace time wins")
    void betterInTime() {
        selection.onFinished(2, true, 100);
        selection.onFinished(1, true, 300);
        assertEquals(PollSelection.UNDECIDED, selection.select(300));
        selection.onFinished(0, true, 500);
        assertEquals(0, selection.select(500));
    }

    @Test
    @DisplayName("without the local one, the second best wins when the time is over")
    void secondBest() {
        selection.onFinished(2, true, 100);
        selection.onFinished(1, true, 300);
        // Counted from the first answer, so each one does not add another wait
        assertEquals(1, selection.select(100 + GRACE));
    }

    @Test
    @DisplayName("nothing waits for better addresses that have failed")
    void betterFailed() {
        selection.onFinished(0, false, 50);
        assertEquals(PollSelection.UNDECIDED, selection.select(50));
        selection.onFinished(1, true, 60);
        assertEquals(1, selection.select(60));
    }

    @Test
    @DisplayName("the host is offline only when every address has failed")
    void allFail() {
        selection.onFinished(0, false, 0);
        selection.onFinished(2, false, 0);
        assertEquals(PollSelection.UNDECIDED, selection.select(100_000));
        assertEquals(0, selection.waitMs(100_000));
        selection.onFinished(1, false, 0);
        assertEquals(PollSelection.NONE, selection.select(100_000));
    }

    @Test
    @DisplayName("a host with no addresses is offline")
    void noAddresses() {
        assertEquals(PollSelection.NONE, new PollSelection(0).select(0));
    }
}
