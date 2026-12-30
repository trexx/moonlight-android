package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for the widest display mode a stream may choose. */
class DisplayModeLimitTest {

    @Test
    @DisplayName("a 4K stream does not go beyond 3840")
    void uhd() {
        assertEquals(3840, DisplayModeLimit.widest(3840, 3840));
        assertEquals(3840, DisplayModeLimit.widest(3840, 1920));
    }

    @Test
    @DisplayName("nor does a smaller one")
    void smaller() {
        assertEquals(3840, DisplayModeLimit.widest(1920, 3840));
        assertEquals(3840, DisplayModeLimit.widest(2560, 1920));
    }

    @Test
    @DisplayName("a stream that needs 4096 gets it")
    void dciStream() {
        assertEquals(4096, DisplayModeLimit.widest(4096, 3840));
        assertEquals(4096, DisplayModeLimit.widest(3841, 3840));
    }

    @Test
    @DisplayName("a display that is at 4096 already may stay there")
    void dciDisplay() {
        assertEquals(4096, DisplayModeLimit.widest(3840, 4096));
    }

    @Test
    @DisplayName("8K is only for streams above 4K")
    void eightK() {
        assertEquals(3840, DisplayModeLimit.widest(3840, 7680));
        assertEquals(Integer.MAX_VALUE, DisplayModeLimit.widest(7680, 3840));
    }
}
