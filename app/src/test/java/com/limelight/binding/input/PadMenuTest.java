package com.limelight.binding.input;

import com.limelight.binding.input.PadMenu.Step;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.limelight.nvstream.input.ControllerPacket.A_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.BACK_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.B_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.DOWN_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.PLAY_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.UP_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.X_FLAG;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for how a USB-driven pad opens the stream menu, uses it, and gets back to the game. */
class PadMenuTest {

    private final PadMenu menu = new PadMenu();
    private long now = 1000;

    private Step report(int buttons) {
        return report(buttons, 0);
    }

    private Step report(int buttons, float stickY) {
        return menu.onReport(buttons, stickY, now, true);
    }

    @Test
    @DisplayName("holding Start opens the menu when it is let go")
    void holdStart() {
        assertEquals(Step.PLAY, report(PLAY_FLAG));
        now += 400;
        assertEquals(Step.PLAY, report(PLAY_FLAG));
        now += 400;
        assertEquals(Step.PLAY_AND_OPEN, report(0));
        assertEquals(Step.PLAY, report(0));
    }

    @Test
    @DisplayName("a short press of Start is the game's alone")
    void shortStart() {
        report(PLAY_FLAG);
        now += PadMenu.HOLD_MS;
        assertEquals(Step.PLAY, report(0));
    }

    @Test
    @DisplayName("Start in a combination does not open it, in whatever order they are let go")
    void combination() {
        report(PLAY_FLAG);
        report(PLAY_FLAG | BACK_FLAG);
        report(PLAY_FLAG);
        now += 1000;
        assertEquals(Step.PLAY, report(0));

        report(X_FLAG);
        report(X_FLAG | PLAY_FLAG);
        now += 1000;
        assertEquals(Step.PLAY, report(X_FLAG));

        // And the next plain hold works again
        report(0);
        report(PLAY_FLAG);
        now += 1000;
        assertEquals(Step.PLAY_AND_OPEN, report(0));
    }

    @Test
    @DisplayName("the setting turns it off")
    void settingOff() {
        menu.onReport(PLAY_FLAG, 0, now, false);
        assertEquals(Step.PLAY, menu.onReport(0, 0, now + 1000, false));
    }

    @Test
    @DisplayName("in the menu each press is one key and the game gets nothing")
    void navigate() {
        menu.onMenuOpened();
        assertEquals(Step.DOWN, report(DOWN_FLAG));
        assertEquals(Step.IGNORE, report(DOWN_FLAG));
        assertEquals(Step.IGNORE, report(0));
        assertEquals(Step.DOWN, report(DOWN_FLAG));
        assertEquals(Step.UP, report(UP_FLAG));
        assertEquals(Step.IGNORE, report(X_FLAG));
        assertEquals(Step.SELECT, report(A_FLAG));
        assertEquals(Step.BACK, report(B_FLAG));
    }

    @Test
    @DisplayName("a button that was held as the menu opened is not a key")
    void heldOnOpening() {
        report(A_FLAG);
        menu.onMenuOpened();
        assertEquals(Step.IGNORE, report(A_FLAG));
        assertEquals(Step.IGNORE, report(0));
        assertEquals(Step.SELECT, report(A_FLAG));
    }

    @Test
    @DisplayName("a stick moves once per push, and one held from the game has to be let go first")
    void stick() {
        menu.onMenuOpened();
        assertEquals(Step.IGNORE, report(0, -1));
        assertEquals(Step.IGNORE, report(0, 0.1f));
        assertEquals(Step.UP, report(0, 0.8f));
        assertEquals(Step.IGNORE, report(0, 0.5f));
        assertEquals(Step.IGNORE, report(0, 0.8f));
        assertEquals(Step.DOWN, report(0, -0.8f));
        assertEquals(Step.IGNORE, report(0, 0));
        assertEquals(Step.DOWN, report(0, -0.8f));
    }

    @Test
    @DisplayName("the button that closed the menu does not reach the game")
    void closing() {
        menu.onMenuOpened();
        assertEquals(Step.SELECT, report(A_FLAG));
        menu.onMenuClosed();
        assertEquals(Step.IGNORE, report(A_FLAG));
        assertEquals(Step.IGNORE, report(A_FLAG | X_FLAG));
        assertEquals(Step.IGNORE, report(X_FLAG));
        assertEquals(Step.PLAY, report(0));
        assertEquals(Step.PLAY, report(X_FLAG));
    }

    @Test
    @DisplayName("a pad with nothing held plays at once when the menu was closed by something else")
    void closedElsewhere() {
        menu.onMenuOpened();
        report(DOWN_FLAG);
        report(0);
        menu.onMenuClosed();
        assertEquals(Step.PLAY, report(A_FLAG));
    }
}
