package com.limelight.binding.input.driver;

import android.view.InputDevice;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for which of Android's input devices keep our USB drivers off a pad. */
class UsbInputRecognitionTest {

    @Test
    @DisplayName("a gamepad node does")
    void gamepad() {
        assertTrue(UsbInputRecognition.isGamepad(
                InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_KEYBOARD, true));
        assertTrue(UsbInputRecognition.isGamepad(InputDevice.SOURCE_GAMEPAD, false));
    }

    @Test
    @DisplayName("a joystick does if it has the A button")
    void joystick() {
        assertTrue(UsbInputRecognition.isGamepad(InputDevice.SOURCE_JOYSTICK, true));
        assertFalse(UsbInputRecognition.isGamepad(InputDevice.SOURCE_JOYSTICK, false));
    }

    @Test
    @DisplayName("a receiver's keyboard or mouse does not, though it shares bits with a gamepad")
    void keyboardAndMouse() {
        assertFalse(UsbInputRecognition.isGamepad(InputDevice.SOURCE_KEYBOARD, false));
        assertFalse(UsbInputRecognition.isGamepad(InputDevice.SOURCE_KEYBOARD, true));
        assertFalse(UsbInputRecognition.isGamepad(InputDevice.SOURCE_MOUSE, true));
        assertFalse(UsbInputRecognition.isGamepad(
                InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD | InputDevice.SOURCE_MOUSE, false));
    }
}
