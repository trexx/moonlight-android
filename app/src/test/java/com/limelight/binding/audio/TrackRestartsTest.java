package com.limelight.binding.audio;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for how often a dead audio track is replaced. */
class TrackRestartsTest {

    private final TrackRestarts restarts = new TrackRestarts();

    @Test
    @DisplayName("the first failure is answered at once, whatever the clock says")
    void firstAtOnce() {
        assertTrue(restarts.tryRestart(5));
    }

    @Test
    @DisplayName("after that there is one attempt a second")
    void oncePerSecond() {
        restarts.tryRestart(10_000);
        assertFalse(restarts.tryRestart(10_005));
        assertFalse(restarts.tryRestart(10_999));
        assertTrue(restarts.tryRestart(11_000));
        assertFalse(restarts.tryRestart(11_001));
    }

    @Test
    @DisplayName("only attempts that worked are counted")
    void count() {
        restarts.tryRestart(0);
        assertEquals(0, restarts.getRestarts());
        restarts.tryRestart(1000);
        restarts.onRestarted();
        assertEquals(1, restarts.getRestarts());
    }
}
