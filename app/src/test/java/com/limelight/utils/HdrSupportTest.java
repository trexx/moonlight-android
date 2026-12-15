package com.limelight.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import android.view.Display.HdrCapabilities;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for the HDR10 decision shared by the stream and the settings screen.
 *
 * <p>The {@code HDR_TYPE_*} values are compile-time constants, so javac inlines them and the stub
 * {@code Display} class is never loaded.
 */
class HdrSupportTest {

    @Test
    @DisplayName("HDR10 anywhere in the list counts")
    void findsHdr10() {
        assertTrue(HdrSupport.containsHdr10(new int[] {HdrCapabilities.HDR_TYPE_HDR10}));
        assertTrue(HdrSupport.containsHdr10(new int[] {
                HdrCapabilities.HDR_TYPE_HLG,
                HdrCapabilities.HDR_TYPE_DOLBY_VISION,
                HdrCapabilities.HDR_TYPE_HDR10}));
    }

    @Test
    @DisplayName("other HDR formats alone do not: the stream sends HDR10")
    void otherFormatsAreNotEnough() {
        assertFalse(HdrSupport.containsHdr10(new int[] {
                HdrCapabilities.HDR_TYPE_HLG,
                HdrCapabilities.HDR_TYPE_DOLBY_VISION,
                HdrCapabilities.HDR_TYPE_HDR10_PLUS}));
    }

    @Test
    @DisplayName("an SDR display reports no types")
    void sdrDisplay() {
        assertFalse(HdrSupport.containsHdr10(new int[0]));
    }
}
