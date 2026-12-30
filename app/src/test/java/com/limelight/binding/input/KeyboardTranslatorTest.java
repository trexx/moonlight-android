package com.limelight.binding.input;

import android.view.KeyEvent;

import com.limelight.nvstream.input.KeyboardPacket;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the static half of the keyboard translation. The other half reads the layout of an
 * attached keyboard and needs a device; {@link KeyLocationTable} holds the part of it that does not.
 */
class KeyboardTranslatorTest {

    private static final int NO_SCANCODE = -1;

    @Test
    @DisplayName("the numpad's Enter is the same key code as the main one, marked as the second")
    void numpadEnter() {
        assertEquals(0x0D, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_ENTER, 28));
        assertEquals(0x0D, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_NUMPAD_ENTER, 96));

        assertEquals(0, KeyboardTranslator.getImpliedModifiers(KeyEvent.KEYCODE_ENTER));
        assertEquals(KeyboardPacket.MODIFIER_EXTENDED,
                KeyboardTranslator.getImpliedModifiers(KeyEvent.KEYCODE_NUMPAD_ENTER));
    }

    @Test
    @DisplayName("the extra key of ISO keyboards is not a backslash")
    void isoKey() {
        assertEquals(0xDC, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_BACKSLASH, 43));
        assertEquals(0xE2, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_BACKSLASH, 86));
        // Layouts may give it another keycode
        assertEquals(0xE2, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_PLUS, 86));
    }

    @Test
    @DisplayName("Print Screen and Menu reach the host as the keys it knows")
    void printScreenAndMenu() {
        assertEquals(0x2C, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_SYSRQ, 99));
        assertEquals(0x5D, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_MENU, 127));
        assertEquals(0x5D, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_UNKNOWN, 127));
    }

    @Test
    @DisplayName("the plus key of soft keyboards brings its own Shift")
    void plus() {
        assertEquals(0xBB, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_PLUS, NO_SCANCODE));
        assertEquals(KeyboardPacket.MODIFIER_SHIFT,
                KeyboardTranslator.getImpliedModifiers(KeyEvent.KEYCODE_PLUS));
    }

    @Test
    @DisplayName("letters, digits and function keys are ranges")
    void ranges() {
        assertEquals('A', KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_A, NO_SCANCODE));
        assertEquals('Z', KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_Z, NO_SCANCODE));
        assertEquals('0', KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_0, NO_SCANCODE));
        assertEquals(0x60, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_NUMPAD_0, NO_SCANCODE));
        assertEquals(0x7B, KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_F12, NO_SCANCODE));
    }

    @Test
    @DisplayName("a key nothing is known about has no code")
    void unknown() {
        assertTrue(KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_UNKNOWN, NO_SCANCODE) < 0);
        assertTrue(KeyboardTranslator.toWindowsKey(KeyEvent.KEYCODE_UNKNOWN, 1000) < 0);
    }
}
