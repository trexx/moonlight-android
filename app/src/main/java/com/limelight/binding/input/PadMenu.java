package com.limelight.binding.input;

import com.limelight.nvstream.input.ControllerPacket;

/**
 * What a pad on one of our USB drivers does with the stream menu: opens it, moves around in it, and
 * keeps the game out of both.
 *
 * <p>Android sends the keys of its own pads to the window in front, so those stop reaching the game
 * when the menu opens. The USB drivers know nothing about windows. This decides for each report
 * whether the game gets it.
 *
 * <p>After the menu closes, the pad stays out of the game until every button is up. The button that
 * closed the menu would otherwise be pressed in the game too.
 *
 * <p>Runs for every report of the pad, so it allocates nothing. Not thread safe: the caller holds a
 * lock, because the menu opens and closes on the main thread.
 */
final class PadMenu {

    /** What to do with a report. */
    enum Step {
        /** Send it to the host. */
        PLAY,
        /** Send it to the host, and open the menu. */
        PLAY_AND_OPEN,
        /** Drop it. */
        IGNORE,
        /** Drop it, and move up, move down, choose or go back in the menu. */
        UP, DOWN, SELECT, BACK
    }

    /** How long Start has to be held, as for a pad that Android drives. */
    static final int HOLD_MS = 750;

    /** How far a stick has to be pushed to move in the menu, and to be let go before it does again. */
    static final float STICK_PRESSED = 0.6f;
    static final float STICK_RELEASED = 0.4f;

    private enum Start { UP, ALONE, IN_COMBINATION }

    private boolean menuOpen;
    private boolean waitingForRelease;

    // The buttons of the last report
    private int held;

    // A stick that was held as the menu opened does not count until it was let go
    private boolean stickIgnored;
    private int stickDirection;

    private Start start = Start.UP;
    private long startDownMs;

    /** The caller has to send the host a pad at rest, or the game goes on with whatever is held. */
    void onMenuOpened() {
        menuOpen = true;
        stickIgnored = true;
        stickDirection = 0;
        start = Start.UP;
    }

    void onMenuClosed() {
        menuOpen = false;
        waitingForRelease = held != 0;
    }

    /**
     * @param stickY the left stick, 1 when pushed up
     * @param canOpen false if the setting for opening the menu with Start is off
     */
    Step onReport(int buttons, float stickY, long nowMs, boolean canOpen) {
        if (menuOpen) {
            return inMenu(buttons, stickY);
        }

        held = buttons;
        if (waitingForRelease) {
            if (buttons != 0) {
                return Step.IGNORE;
            }
            waitingForRelease = false;
        }

        if ((buttons & ControllerPacket.PLAY_FLAG) == 0) {
            boolean open = start == Start.ALONE && buttons == 0 && nowMs - startDownMs > HOLD_MS;
            start = Start.UP;
            return open && canOpen ? Step.PLAY_AND_OPEN : Step.PLAY;
        }

        if (buttons != ControllerPacket.PLAY_FLAG) {
            // And it still is one when the other button is let go first
            start = Start.IN_COMBINATION;
        }
        else if (start == Start.UP) {
            start = Start.ALONE;
            startDownMs = nowMs;
        }
        return Step.PLAY;
    }

    private Step inMenu(int buttons, float stickY) {
        int pressed = buttons & ~held;
        held = buttons;

        // The stick counts as the D-pad, once per push
        if (Math.abs(stickY) < STICK_RELEASED) {
            stickIgnored = false;
            stickDirection = 0;
        }
        else if (Math.abs(stickY) > STICK_PRESSED && !stickIgnored) {
            int direction = stickY > 0 ? ControllerPacket.UP_FLAG : ControllerPacket.DOWN_FLAG;
            if (direction != stickDirection) {
                stickDirection = direction;
                pressed |= direction;
            }
        }

        if ((pressed & ControllerPacket.B_FLAG) != 0) {
            return Step.BACK;
        }
        if ((pressed & ControllerPacket.A_FLAG) != 0) {
            return Step.SELECT;
        }
        if ((pressed & ControllerPacket.UP_FLAG) != 0) {
            return Step.UP;
        }
        if ((pressed & ControllerPacket.DOWN_FLAG) != 0) {
            return Step.DOWN;
        }
        return Step.IGNORE;
    }
}
