package com.limelight.nvstream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for how long a launch waits for the one before it. */
class PendingLaunchTest {

    private final PendingLaunch pending = new PendingLaunch();

    @Test
    @DisplayName("without an earlier launch there is no wait")
    void nothingPending() {
        assertEquals(0, pending.remainingMs("host", 1000));
    }

    @Test
    @DisplayName("a launch that never connected holds up the next one for the rest of the time")
    void waits() {
        pending.onAccepted("host", 1000);
        assertEquals(PendingLaunch.HOLD_MS, pending.remainingMs("host", 1000));
        assertEquals(PendingLaunch.HOLD_MS - 4000, pending.remainingMs("host", 5000));
        assertEquals(0, pending.remainingMs("host", 1000 + PendingLaunch.HOLD_MS));
        assertEquals(0, pending.remainingMs("host", 1_000_000));
    }

    @Test
    @DisplayName("a launch that connected holds up nothing")
    void connected() {
        pending.onAccepted("host", 1000);
        pending.onConnected();
        assertEquals(0, pending.remainingMs("host", 1001));
    }

    @Test
    @DisplayName("another host does not wait")
    void otherHost() {
        pending.onAccepted("host", 1000);
        assertEquals(0, pending.remainingMs("other", 1001));
        assertEquals(0, pending.remainingMs(null, 1001));
    }

    @Test
    @DisplayName("the time runs from the last launch")
    void lastLaunchCounts() {
        pending.onAccepted("host", 1000);
        pending.onAccepted("host", 3000);
        assertEquals(PendingLaunch.HOLD_MS - 1000, pending.remainingMs("host", 4000));
    }
}
