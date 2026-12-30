package com.limelight.binding.input;

/**
 * Turns the position of one stick into mouse or scroll wheel movement, for a pad that is being used
 * as a mouse.
 *
 * <p>The speed grows with the cube of the deflection, so small movements stay precise. Mouse
 * movement goes out in whole pixels. What is left of a step is added to the next one: at one step
 * per frame most of them are below a pixel, and dropping those would stop the slow movements.
 *
 * <p>One instance per stick, used on the main thread only. Pure: the caller says how much time has
 * passed.
 */
final class StickMouse {

    /** At full deflection. */
    static final double PIXELS_PER_SECOND = 1280;

    /** A step after a longer pause than this moves no further, so the pointer cannot jump. */
    static final int MAX_STEP_MS = 100;

    // What ControllerHandler scales a fully deflected stick to
    private static final double FULL_DEFLECTION = 0x7FFE;

    private double restX, restY;
    private short x, y;

    /**
     * @param stickX the stick's position as it is sent to the host
     * @param elapsedMs since the last call
     * @return true if there is whole-pixel movement, in {@link #getX} and {@link #getY}
     */
    boolean step(short stickX, short stickY, long elapsedMs) {
        double deflectionX = stickX / FULL_DEFLECTION;
        double deflectionY = stickY / FULL_DEFLECTION;
        double factor = (deflectionX * deflectionX + deflectionY * deflectionY) *
                PIXELS_PER_SECOND * Math.min(elapsedMs, MAX_STEP_MS) / 1000;

        // A stick at rest ends the movement, and with it what was left of the last step
        if (factor == 0) {
            restX = restY = 0;
        }

        restX += deflectionX * factor;
        restY += deflectionY * factor;
        x = (short) restX;
        y = (short) restY;
        restX -= x;
        restY -= y;
        return x != 0 || y != 0;
    }

    /** @return the movement of the last step, positive to the right */
    short getX() {
        return x;
    }

    /** @return the movement of the last step, positive for up */
    short getY() {
        return y;
    }
}
