package com.limelight.binding.input.driver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for how often a USB pad that failed may be claimed again. */
class RetakeLimitTest {

    private final RetakeLimit limit = new RetakeLimit();

    @Test
    @DisplayName("allows five in a minute and not a sixth")
    void limits() {
        for (int i = 0; i < RetakeLimit.MAX_RETAKES; i++) {
            assertTrue(limit.tryRetake(i * 1000));
        }
        assertFalse(limit.tryRetake(5000));
        assertFalse(limit.tryRetake(RetakeLimit.WINDOW_MS - 1));
    }

    @Test
    @DisplayName("each attempt is forgotten a minute after it was made")
    void window() {
        for (int i = 0; i < RetakeLimit.MAX_RETAKES; i++) {
            limit.tryRetake(i * 1000);
        }
        assertTrue(limit.tryRetake(RetakeLimit.WINDOW_MS));
        assertFalse(limit.tryRetake(RetakeLimit.WINDOW_MS + 999));
        assertTrue(limit.tryRetake(RetakeLimit.WINDOW_MS + 1000));
    }

    @Test
    @DisplayName("a refused attempt does not count")
    void refusedDoesNotCount() {
        for (int i = 0; i < RetakeLimit.MAX_RETAKES; i++) {
            limit.tryRetake(0);
        }
        for (int i = 0; i < 10; i++) {
            assertFalse(limit.tryRetake(1000));
        }
        assertTrue(limit.tryRetake(RetakeLimit.WINDOW_MS));
    }

    @Test
    @DisplayName("an occasional failure is always allowed another attempt")
    void occasional() {
        for (int i = 0; i < 50; i++) {
            assertTrue(limit.tryRetake(i * 20_000L));
        }
    }
}
