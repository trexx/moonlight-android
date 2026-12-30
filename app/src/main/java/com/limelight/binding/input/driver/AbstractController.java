package com.limelight.binding.input.driver;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;

import com.limelight.nvstream.jni.MoonBridge;

/**
 * Base class for controllers this app drives over USB itself, bypassing Android's input stack.
 *
 * <p>Taking a device over is only worth it when the kernel driver is absent or worse than what
 * we can do directly — no rumble, no motion sensors, wrong button mapping. {@link UsbDriverService}
 * owns that decision and the device lifecycle; subclasses only implement the wire protocol.
 *
 * <p>The pattern is: parse a report into the protected state fields below, then call
 * {@link #reportInput()} (and {@link #reportMotion()} for sensor-capable pads) to push the whole
 * state onward. State is cumulative between reports, so a subclass only has to write the fields
 * its report actually carries.
 *
 * <p>Subclasses run their own reader thread, so the reporting methods are called off the UI
 * thread and the state fields are written from that thread.
 */
public abstract class AbstractController {

    // Identity assigned by UsbDriverService, unrelated to Android's InputDevice IDs
    private final int deviceId;
    private final int vendorId;
    private final int productId;

    /** {@link #getPlayerNumber()} before the host has been told about this pad. */
    public static final int NO_PLAYER_NUMBER = -1;

    // The host's player number for this pad, 0-based. Assigned by ControllerHandler when the pad is
    // numbered, which is on its first input report, or without one if it is the only pad that waits
    // for a number or a TV remote is used. Cleared when the pad goes away. Written on the driver or
    // the main thread, read on the UI thread by the game menu, hence volatile. Lives here rather than
    // only on the handler's context so the menu, which holds the controller and nothing else, need not
    // reach into the handler's maps.
    private volatile int playerNumber = NO_PLAYER_NUMBER;

    private UsbDriverListener listener;

    // Keeps the announcement of a controller and that of its removal in this order
    private final Object announcementLock = new Object();
    private boolean removed;

    // Current controller state, written by the subclass's parser and read by reportInput().
    // Buttons are a bitfield of ControllerPacket.*_FLAG values.
    protected int buttonFlags, supportedButtonFlags;
    // Triggers are 0.0 to 1.0; sticks are -1.0 to 1.0 with Y positive downwards, as in Android
    protected float leftTrigger, rightTrigger;
    protected float rightStickX, rightStickY;
    protected float leftStickX, leftStickY;
    // Motion state in the protocol's units: deg/s and m/s^2. See reportMotion().
    protected float gyroX, gyroY, gyroZ;
    protected float accelX, accelY, accelZ;
    // MoonBridge.LI_CCAP_* bitfield advertised to the host, set by the subclass's constructor
    protected short capabilities;
    // MoonBridge.LI_CTYPE_*, which tells the host which button glyphs to display
    protected byte type;

    /** @return this driver's own controller ID, as assigned by {@link UsbDriverService} */
    public int getControllerId() {
        return deviceId;
    }

    /**
     * @return the host's player number for this pad, 0-based, or {@link #NO_PLAYER_NUMBER} until
     *         it has one. It is what the game on the host calls this pad, so it is what the game
     *         menu calls it too.
     */
    public int getPlayerNumber() {
        return playerNumber;
    }

    /** For {@code ControllerHandler}, which owns the numbering. */
    public void setPlayerNumber(int playerNumber) {
        this.playerNumber = playerNumber;
    }

    /** @return the USB vendor ID of the physical device */
    public int getVendorId() {
        return vendorId;
    }

    /** @return the USB product ID of the physical device */
    public int getProductId() {
        return productId;
    }

    /** @return bitfield of the buttons this controller physically has */
    public int getSupportedButtonFlags() {
        return supportedButtonFlags;
    }

    /** @return {@code MoonBridge.LI_CCAP_*} bitfield of rumble and motion capabilities */
    public short getCapabilities() {
        return capabilities;
    }

    /** @return {@code MoonBridge.LI_CTYPE_*} identifying the controller family to the host */
    public byte getType() {
        return type;
    }

    /**
     * Sets or clears a button in {@link #buttonFlags}.
     *
     * @param data the raw masked report bits; any non-zero value counts as pressed, so callers
     *             can pass the result of masking a report byte without normalising it first
     */
    protected void setButtonFlag(int buttonFlag, int data) {
        if (data != 0) {
            buttonFlags |= buttonFlag;
        }
        else {
            buttonFlags &= ~buttonFlag;
        }
    }

    /**
     * Reports that this controller's audio sub-device has gone away — on a pad with a headphone
     * jack, that the headset was pulled.
     *
     * @see UsbDriverListener#audioDeviceRemoved
     */
    protected void reportAudioDeviceRemoved() {
        listener.audioDeviceRemoved(this);
    }

    /** Pushes the current button, stick and trigger state to the listener. */
    protected void reportInput() {
        listener.reportControllerState(deviceId, buttonFlags, leftStickX, leftStickY,
                rightStickX, rightStickY, leftTrigger, rightTrigger);
    }

    /**
     * Reports the current motion sensor state. Subclasses that set LI_CCAP_GYRO or
     * LI_CCAP_ACCEL are responsible for populating the fields in the protocol's units:
     * deg/s for gyro, and m/s^2 (inclusive of gravity) for accel.
     */
    protected void reportMotion() {
        listener.reportControllerMotion(deviceId, MoonBridge.LI_MOTION_TYPE_GYRO, gyroX, gyroY, gyroZ);
        listener.reportControllerMotion(deviceId, MoonBridge.LI_MOTION_TYPE_ACCEL, accelX, accelY, accelZ);
    }

    /**
     * Reports battery state. Only for subclasses that set {@code LI_CCAP_BATTERY_STATE}; the host
     * displays whatever arrives, so a subclass that cannot determine a real percentage should send
     * {@link MoonBridge#LI_BATTERY_PERCENTAGE_UNKNOWN} rather than a plausible-looking guess.
     */
    protected void reportBattery(byte batteryState, byte batteryPercentage) {
        listener.reportControllerBattery(deviceId, batteryState, batteryPercentage);
    }

    /**
     * Gives every interface back. Android's own driver takes them over again only after this: closing
     * the connection is not enough, whether we had been driving the pad or failed to start.
     */
    static void releaseInterfaces(UsbDevice device, UsbDeviceConnection connection) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            connection.releaseInterface(device.getInterface(i));
        }
    }

    /**
     * Claims the USB interfaces and starts the reader thread.
     *
     * @return true if the device was claimed. On false nothing is left claimed, the caller closes the
     *         connection, and {@link #stop()} will not be called.
     */
    public abstract boolean start();

    /**
     * Stops the reader thread, releases the claimed interfaces and closes the connection, so
     * that Android's own driver can take the device back. Must tolerate being called twice and
     * from either the reader thread or the service.
     */
    public abstract void stop();

    /**
     * @param deviceId identity assigned by {@link UsbDriverService}
     * @param listener sink for input, motion and device lifecycle events
     */
    public AbstractController(int deviceId, UsbDriverListener listener, int vendorId, int productId) {
        this.deviceId = deviceId;
        this.listener = listener;
        this.vendorId = vendorId;
        this.productId = productId;
    }

    /**
     * Sets the rumble motors. Called from the host's rumble callback, not the reader thread.
     *
     * @param lowFreqMotor  heavy motor intensity, 0 to 65535 as an unsigned short
     * @param highFreqMotor light motor intensity, 0 to 65535 as an unsigned short
     */
    public abstract void rumble(short lowFreqMotor, short highFreqMotor);

    /**
     * Sets the trigger rumble motors, on controllers that have them. Implementations without
     * them ignore this rather than approximating it with the main motors.
     */
    public abstract void rumbleTriggers(short leftTrigger, short rightTrigger);

    /** Announces that this controller is gone, so the host drops its slot. */
    protected void notifyDeviceRemoved() {
        synchronized (announcementLock) {
            removed = true;
        }
        listener.deviceRemoved(this);
    }

    /**
     * Announces that this controller is ready for input. Called once the device is fully
     * initialised rather than when it is claimed, so the host doesn't see a controller that
     * cannot yet report anything.
     *
     * <p>Does nothing if the controller is gone already. The reader threads get here about a second
     * after the claim, and it can be unplugged at any time in that second. An announcement after the
     * removal would leave a pad behind that nothing ever removes.
     */
    protected void notifyDeviceAdded() {
        synchronized (announcementLock) {
            if (!removed) {
                listener.deviceAdded(this);
            }
        }
    }
}
