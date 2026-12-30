package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.limelight.nvstream.input.ControllerPacket.A_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.LEFT_FLAG;
import static com.limelight.nvstream.input.ControllerPacket.RIGHT_FLAG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for how hat and trigger axes combine with the keys that can report the same thing. */
class AxisStateTest {

    private static final float DEADZONE = 0.13f;

    private static int hat(int buttons, float value, boolean used) {
        return AxisState.applyHat(buttons, value, used, LEFT_FLAG, RIGHT_FLAG);
    }

    @Test
    @DisplayName("a D-pad key stays held while a hat that never moved reports zero")
    void unusedHatLeavesKeys() {
        assertEquals(LEFT_FLAG | A_FLAG, hat(LEFT_FLAG | A_FLAG, 0, false));
    }

    @Test
    @DisplayName("a hat in use decides both directions and nothing else")
    void usedHatDecides() {
        assertEquals(LEFT_FLAG | A_FLAG, hat(A_FLAG, -1, true));
        assertEquals(RIGHT_FLAG | A_FLAG, hat(LEFT_FLAG | A_FLAG, 1, true));
        assertEquals(A_FLAG, hat(RIGHT_FLAG | A_FLAG, 0, true));
    }

    @Test
    @DisplayName("a hat counts as pressed beyond half way")
    void hatThreshold() {
        assertTrue(AxisState.isHatPressed(1));
        assertTrue(AxisState.isHatPressed(-1));
        assertFalse(AxisState.isHatPressed(0.5f));
        assertFalse(AxisState.isHatPressed(0));
    }

    @Test
    @DisplayName("a trigger key stays held while an axis that never moved reports zero")
    void unusedTriggerLeavesKey() {
        assertEquals((byte) 0xFF, AxisState.applyTrigger((byte) 0xFF, 0, false, false, DEADZONE));
        assertEquals((byte) 0xFF, AxisState.applyTrigger((byte) 0xFF, 0, false, true, DEADZONE));
    }

    @Test
    @DisplayName("a trigger axis covers the whole range after its deadzone")
    void triggerRange() {
        assertEquals(0, AxisState.applyTrigger((byte) 5, 0, true, false, DEADZONE));
        assertEquals(0, AxisState.applyTrigger((byte) 5, DEADZONE, true, false, DEADZONE));
        assertEquals(127, AxisState.applyTrigger((byte) 0, 0.5f, true, false, DEADZONE));
        assertEquals((byte) 0xFF, AxisState.applyTrigger((byte) 0, 1, true, false, DEADZONE));
    }

    @Test
    @DisplayName("a trigger that rests at -1 is released there, and half pressed at 0")
    void triggerIdlesNegative() {
        assertEquals(0, AxisState.applyTrigger((byte) 5, -1, true, true, DEADZONE));
        assertEquals(127, AxisState.applyTrigger((byte) 0, 0, true, true, DEADZONE));
        assertEquals((byte) 0xFF, AxisState.applyTrigger((byte) 0, 1, true, true, DEADZONE));
    }

    @Test
    @DisplayName("a full trigger beats a light one, though it is negative as a byte")
    void maxTrigger() {
        assertEquals((byte) 0xFF, AxisState.maxTrigger((byte) 0xFF, (byte) 0x40));
        assertEquals((byte) 0xFF, AxisState.maxTrigger((byte) 0x40, (byte) 0xFF));
        assertEquals((byte) 0x80, AxisState.maxTrigger((byte) 0x7F, (byte) 0x80));
    }
}
