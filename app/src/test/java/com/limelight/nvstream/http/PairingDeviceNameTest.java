package com.limelight.nvstream.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests for the pairing device name.
 *
 * <p>The cases that matter most are the two supported boxes: both model names contain spaces, which
 * is exactly what upstream's validation rejects, so these are the inputs that decide whether the
 * feature does anything at all on this fork's hardware.
 */
class PairingDeviceNameTest {

    @Test
    @DisplayName("The Shield's model name keeps its words, joined by underscores")
    void shieldModel() {
        assertEquals("SHIELD_Android_TV", PairingDeviceName.from("SHIELD Android TV"));
    }

    @Test
    @DisplayName("A model name with nothing unsafe in it passes through unchanged")
    void plainModel() {
        assertEquals("Pixel-9", PairingDeviceName.from("Pixel-9"));
    }

    @Test
    @DisplayName("Leading and trailing whitespace is dropped rather than turned into underscores")
    void trimsWhitespace() {
        assertEquals("Box_R_4K", PairingDeviceName.from("  Box R 4K \t"));
    }

    /**
     * Each of these would end the devicename value early, start a new argument or a fragment, or be
     * decoded into something else by a host whose query parser decodes.
     */
    @ParameterizedTest
    @ValueSource(strings = {"&", "=", "?", "#", "%", "+"})
    @DisplayName("Query metacharacters are replaced")
    void replacesQueryMetacharacters(String c) {
        assertEquals("a_b", PairingDeviceName.from("a" + c + "b"));
    }

    @Test
    @DisplayName("Control and non-ASCII characters are replaced")
    void replacesNonPrintable() {
        assertEquals("a_b_c", PairingDeviceName.from("a\u0001béc"));
    }

    @Test
    @DisplayName("The result never contains a character a host could misparse")
    void resultIsAlwaysQuerySafe() {
        String name = PairingDeviceName.from("x &=?#%+ÿ\u007f\u0000y");
        for (char c : name.toCharArray()) {
            assertFalse(c <= 0x20 || c >= 0x7F || "&=?#%+".indexOf(c) >= 0,
                    "unsafe character U+" + Integer.toHexString(c) + " in " + name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "小米", "&&&"})
    @DisplayName("A model with no usable letters or digits falls back to the shared default")
    void fallsBackWhenNothingUsable(String model) {
        assertEquals(PairingDeviceName.DEFAULT, PairingDeviceName.from(model));
    }

    @Test
    @DisplayName("A missing model falls back to the shared default")
    void nullModel() {
        assertEquals(PairingDeviceName.DEFAULT, PairingDeviceName.from(null));
    }
}
