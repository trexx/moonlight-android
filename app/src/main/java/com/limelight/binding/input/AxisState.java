package com.limelight.binding.input;

/**
 * What a pad's hat and trigger axes do to its state.
 *
 * <p>A pad may send its D-pad and triggers as axes, as keys, or as both, and may report an axis it
 * never moves. So an axis only decides once it has moved. Until then the keys do, and a stick event,
 * which carries all axes, must not release a direction or trigger that a key holds.
 *
 * <p>Static methods without state, because they run for every joystick event.
 */
final class AxisState {

    private AxisState() {}

    /** @return true if this hat axis has a direction pressed, so that it is in use from now on */
    static boolean isHatPressed(float value) {
        return value < -0.5 || value > 0.5;
    }

    /**
     * @param used true if the axis is in use, this event included
     * @return the buttons with the two directions of this axis as it says
     */
    static int applyHat(int buttons, float value, boolean used, int negativeFlag, int positiveFlag) {
        if (!used) {
            return buttons;
        }

        buttons &= ~(negativeFlag | positiveFlag);
        if (value < -0.5) {
            buttons |= negativeFlag;
        }
        else if (value > 0.5) {
            buttons |= positiveFlag;
        }
        return buttons;
    }

    /**
     * @param held the trigger's current value
     * @param used true if the axis is in use, this event included
     * @param idleNegative true if the axis rests at -1 instead of 0
     * @return the trigger's new value, unsigned
     */
    static byte applyTrigger(byte held, float value, boolean used, boolean idleNegative, float deadzone) {
        // Android reports 0 for an axis that has not moved yet, even one that rests at -1
        if (!used) {
            return held;
        }

        if (idleNegative) {
            value = (value + 1) / 2;
        }
        return value <= deadzone ? 0 : (byte) (value * 0xFF);
    }

    /** @return the trigger that is pressed further. They are unsigned, so 0xFF is not -1. */
    static byte maxTrigger(byte a, byte b) {
        return (a & 0xFF) > (b & 0xFF) ? a : b;
    }
}
