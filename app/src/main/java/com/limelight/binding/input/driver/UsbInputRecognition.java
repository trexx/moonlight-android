package com.limelight.binding.input.driver;

import android.view.InputDevice;

/**
 * Whether one of Android's input devices means that Android drives a USB pad itself.
 *
 * <p>Receivers for wireless pads often have a keyboard or mouse interface under the same vendor and
 * product ID as the pad. Android takes that one even if it cannot drive the pad, and counting it left
 * the pad to nobody.
 */
final class UsbInputRecognition {

    private UsbInputRecognition() {}

    /**
     * @param sources from {@link InputDevice#getSources()}
     * @param hasButtonA whether the device can send {@code KEYCODE_BUTTON_A}. A joystick without it is
     *                   something like a wheel or a keyboard with a dial.
     */
    static boolean isGamepad(int sources, boolean hasButtonA) {
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                ((sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && hasButtonA);
    }
}
