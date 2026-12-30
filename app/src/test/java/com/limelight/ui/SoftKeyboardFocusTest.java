package com.limelight.ui;

import com.limelight.ui.SoftKeyboardFocus.Step;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for when the stream's window joins and leaves soft keyboard input. */
class SoftKeyboardFocusTest {

    private final SoftKeyboardFocus focus = new SoftKeyboardFocus();

    @Test
    @DisplayName("asks once when the keyboard opens at once")
    void opens() {
        focus.open();
        assertEquals(Step.SHOW, focus.next());
        assertFalse(focus.onVisibility(true));
        assertEquals(Step.NOTHING, focus.next());
    }

    @Test
    @DisplayName("asks again while the keyboard is not there, then gives up and leaves")
    void retries() {
        focus.open();
        for (int i = 0; i < SoftKeyboardFocus.ATTEMPTS; i++) {
            assertEquals(Step.SHOW, focus.next());
        }
        assertEquals(Step.LEAVE, focus.next());
        assertEquals(Step.LEAVE, focus.next());
    }

    @Test
    @DisplayName("leaves after the keyboard closes, however few requests it took to open")
    void leavesAfterClosing() {
        focus.open();
        focus.next();
        focus.onVisibility(true);
        assertTrue(focus.onVisibility(false));
        assertEquals(Step.LEAVE, focus.next());
    }

    @Test
    @DisplayName("reports closing once, though the visibility is reported on every layout change")
    void closesOnce() {
        assertFalse(focus.onVisibility(false));
        focus.onVisibility(true);
        assertFalse(focus.onVisibility(true));
        assertTrue(focus.onVisibility(false));
        assertFalse(focus.onVisibility(false));
    }

    @Test
    @DisplayName("opens again when asked during the closing delay")
    void reopens() {
        focus.open();
        focus.next();
        focus.onVisibility(true);
        focus.onVisibility(false);

        focus.open();
        assertEquals(Step.SHOW, focus.next());
    }

    @Test
    @DisplayName("asking twice before it opens starts the count again")
    void askedTwice() {
        focus.open();
        focus.next();
        focus.open();
        for (int i = 0; i < SoftKeyboardFocus.ATTEMPTS; i++) {
            assertEquals(Step.SHOW, focus.next());
        }
        assertEquals(Step.LEAVE, focus.next());
    }
}
