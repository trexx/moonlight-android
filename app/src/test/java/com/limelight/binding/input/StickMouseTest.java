package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for the pointer speed of a pad that is being used as a mouse. */
class StickMouseTest {

    private static final short FULL = 0x7FFE;
    private static final short HALF = 0x3FFF;

    private static int[] move(StickMouse mouse, int stickX, int stickY, int steps, int stepMs) {
        int[] total = new int[2];
        for (int i = 0; i < steps; i++) {
            if (mouse.step((short) stickX, (short) stickY, stepMs)) {
                total[0] += mouse.getX();
                total[1] += mouse.getY();
            }
        }
        return total;
    }

    @Test
    @DisplayName("full deflection covers the full speed in a second, however it is divided")
    void fullSpeed() {
        assertEquals(1280, move(new StickMouse(), FULL, 0, 20, 50)[0], 1);
        assertEquals(1280, move(new StickMouse(), FULL, 0, 125, 8)[0], 1);
        assertEquals(1280, move(new StickMouse(), 0, FULL, 125, 8)[1], 1);
    }

    @Test
    @DisplayName("half deflection is an eighth of the speed")
    void cubic() {
        assertEquals(160, move(new StickMouse(), HALF, 0, 125, 8)[0], 1);
    }

    @Test
    @DisplayName("both directions are the same speed")
    void symmetric() {
        assertEquals(-160, move(new StickMouse(), -HALF, 0, 125, 8)[0], 1);
        assertEquals(-160, move(new StickMouse(), 0, -HALF, 125, 8)[1], 1);
    }

    @Test
    @DisplayName("movement below a pixel per step adds up")
    void slowMovement() {
        // A quarter: 20 pixels a second, so a pixel about every third step
        StickMouse mouse = new StickMouse();
        assertFalse(mouse.step((short) (FULL / 4), (short) 0, 16));
        assertEquals(20, move(mouse, FULL / 4, 0, 62, 16)[0], 1);
    }

    @Test
    @DisplayName("nothing moves at rest, and what was left is dropped")
    void rest() {
        StickMouse mouse = new StickMouse();
        // 0.64 pixels
        assertFalse(mouse.step(HALF, (short) 0, 4));
        assertFalse(mouse.step((short) 0, (short) 0, 16));
        assertFalse(mouse.step(HALF, (short) 0, 4));
        assertTrue(mouse.step(HALF, (short) 0, 4));
    }

    @Test
    @DisplayName("a late step does not make the pointer jump")
    void lateStep() {
        StickMouse mouse = new StickMouse();
        assertTrue(mouse.step(FULL, (short) 0, 5000));
        assertEquals(128, mouse.getX());
    }
}
