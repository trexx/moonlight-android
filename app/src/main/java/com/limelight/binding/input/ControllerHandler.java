package com.limelight.binding.input;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.hardware.BatteryState;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.input.InputManager;
import android.hardware.lights.Light;
import android.hardware.lights.LightState;
import android.hardware.lights.LightsManager;
import android.hardware.lights.LightsRequest;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.CombinedVibration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.Toast;

import com.limelight.GameMenu;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.binding.input.driver.AbstractController;
import com.limelight.binding.input.driver.UsbDriverListener;
import com.limelight.binding.input.driver.UsbDriverService;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.ControllerPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.ui.GameGestures;
import com.limelight.utils.Vector2d;

import org.cgutman.shieldcontrollerextensions.SceChargingState;
import org.cgutman.shieldcontrollerextensions.SceConnectionType;
import org.cgutman.shieldcontrollerextensions.SceManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns Android gamepad input into host controller packets.
 *
 * <p>Two input sources feed in here and are unified: Android's own {@link InputDevice} events, and
 * the controllers this app drives over USB itself (via {@link UsbDriverListener}). Each physical
 * controller gets a context object holding its calibration, quirks, capabilities and current
 * state, and each context is assigned a controller number the host sees as a distinct player.
 *
 * <p>Most of the size of this class is device compatibility. Android's gamepad abstraction leaks
 * badly — axis ranges and deadzones are frequently wrong or absent, buttons are mapped
 * differently per vendor, some pads report axes they don't have — so contexts are built by
 * probing the device and then applying per-vendor corrections.
 *
 * <p>It also synthesises the button combinations that give a controller-only user access to
 * things the pad has no button for: the special/select emulation combos, the mouse mode toggle,
 * and the on-screen game menu.
 *
 * <p>Events arrive on the UI thread. Rumble, motion and battery callbacks arrive from elsewhere
 * and hop back via {@code mainThreadHandler}.
 */
public class ControllerHandler implements InputManager.InputDeviceListener, UsbDriverListener {

    // How long after one bumper is released to still treat the other's release as simultaneous,
    // when detecting the bumper combination
    private static final int MAXIMUM_BUMPER_UP_DELAY_MS = 100;

    // Hold Start this long to toggle mouse emulation mode
    private static final int START_DOWN_TIME_MOUSE_MODE_MS = 750;

    // Flags for buttons currently being emulated by a combination rather than pressed directly.
    // Tracked so the release of the combination doesn't leave the emulated button stuck down.
    private static final int EMULATING_SPECIAL = 0x1;
    private static final int EMULATING_SELECT = 0x2;
    private static final int EMULATING_TOUCHPAD = 0x4;

    // How often a pad used as a mouse moves the pointer. About once per frame at 60 Hz.
    private static final int MOUSE_EMULATION_PERIOD_MS = 16;

    // How long to wait before a pad that was just attached is announced; see scheduleAnnouncement()
    private static final int ANNOUNCE_DELAY_MS = 2000;

    // Battery level is polled rather than pushed, so it's sampled at this interval
    private static final int BATTERY_RECHECK_INTERVAL_MS = 120 * 1000;

    // Android keycode to host button flag. Several keycodes map to the same flag because vendors
    // and kernel versions disagree about which one a given physical button produces.
    private static final Map<Integer, Integer> ANDROID_TO_LI_BUTTON_MAP = Map.ofEntries(
            Map.entry(KeyEvent.KEYCODE_BUTTON_A, ControllerPacket.A_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_B, ControllerPacket.B_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_X, ControllerPacket.X_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_Y, ControllerPacket.Y_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP, ControllerPacket.UP_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN, ControllerPacket.DOWN_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_LEFT, ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_RIGHT, ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP_LEFT, ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP_RIGHT, ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN_LEFT, ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN_RIGHT, ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_L1, ControllerPacket.LB_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_R1, ControllerPacket.RB_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBL, ControllerPacket.LS_CLK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBR, ControllerPacket.RS_CLK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_START, ControllerPacket.PLAY_FLAG),
            Map.entry(KeyEvent.KEYCODE_MENU, ControllerPacket.PLAY_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_SELECT, ControllerPacket.BACK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BACK, ControllerPacket.BACK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_MODE, ControllerPacket.SPECIAL_BUTTON_FLAG),

            // This is the Xbox Series X Share button
            Map.entry(KeyEvent.KEYCODE_MEDIA_RECORD, ControllerPacket.MISC_FLAG),

            // This is a weird one, but it's what Android does prior to 4.10 kernels
            // where DualShock/DualSense touchpads weren't mapped as separate devices.
            // https://android.googlesource.com/platform/frameworks/base/+/master/data/keyboards/Vendor_054c_Product_0ce6_fallback.kl
            // https://android.googlesource.com/platform/frameworks/base/+/master/data/keyboards/Vendor_054c_Product_09cc.kl
            Map.entry(KeyEvent.KEYCODE_BUTTON_1, ControllerPacket.TOUCHPAD_FLAG)

            // FIXME: Paddles?
    );

    private final DeviceTable<InputDeviceContext> inputDeviceContexts = new DeviceTable<>();
    private final DeviceTable<UsbDeviceContext> usbDeviceContexts = new DeviceTable<>();

    // What the in-game menu's battery label reads, by player number
    private final ControllerBatteries batteries = new ControllerBatteries();

    private final NvConnection conn;
    private final Activity activityContext;
    private final double stickDeadzone;

    // Residual deadzone applied when deadzone compensation is active, to reject stick drift
    private static final double COMPENSATED_CENTER_DEADZONE = 0.01;
    private final InputDeviceContext defaultContext = new InputDeviceContext();
    private final GameGestures gestures;
    private final InputManager inputManager;
    private final SceManager sceManager;
    private final Handler mainThreadHandler;
    private final HandlerThread backgroundHandlerThread;
    private final Handler backgroundThreadHandler;
    private volatile boolean gameMenuOpen;

    // Main thread only
    private boolean hostReady;
    private final Runnable announcement = this::announceOnlyPad;

    // Set on the main thread, read by the USB drivers' and the host's
    private volatile boolean stopped = false;

    private final PreferenceConfiguration prefConfig;

    // Guards playerSlots and the numbering of every context. A pad is numbered on whichever thread
    // its first input arrives, and two USB pads have two threads.
    private final Object numberingLock = new Object();
    private final PlayerSlots playerSlots;

    /**
     * Sets up device listening, rumble and sensor plumbing for a stream.
     *
     * @param gestures   callbacks for the gestures a controller can trigger, such as opening the
     *                   game menu or toggling the on-screen keyboard
     * @param prefConfig read once and cached; deadzone, multi-controller and mouse emulation
     *                   settings all come from here
     */
    public ControllerHandler(Activity activityContext, NvConnection conn, GameGestures gestures, PreferenceConfiguration prefConfig) {
        this.activityContext = activityContext;
        this.conn = conn;
        this.gestures = gestures;
        this.prefConfig = prefConfig;
        this.inputManager = (InputManager) activityContext.getSystemService(Context.INPUT_SERVICE);
        this.mainThreadHandler = new Handler(Looper.getMainLooper());

        // Create a HandlerThread to process battery state updates. These can be slow enough
        // that they lead to ANRs if we do them on the main thread.
        this.backgroundHandlerThread = new HandlerThread("ControllerHandler");
        this.backgroundHandlerThread.start();
        this.backgroundThreadHandler = new Handler(backgroundHandlerThread.getLooper());

        this.sceManager = new SceManager(activityContext);
        this.sceManager.start();

        int deadzonePercentage = prefConfig.deadzonePercentage;

        // A negative value is deadzone *compensation* rather than a deadzone, so it is
        // passed through unclamped. See handleDeadZone().
        this.stickDeadzone = (double)deadzonePercentage / 100.0;

        // Initialize the default context for events with no device
        defaultContext.leftStickXAxis = MotionEvent.AXIS_X;
        defaultContext.leftStickYAxis = MotionEvent.AXIS_Y;
        defaultContext.leftStickDeadzoneRadius = (float) stickDeadzone;
        defaultContext.rightStickXAxis = MotionEvent.AXIS_Z;
        defaultContext.rightStickYAxis = MotionEvent.AXIS_RZ;
        defaultContext.rightStickDeadzoneRadius = (float) stickDeadzone;
        defaultContext.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
        defaultContext.rightTriggerAxis = MotionEvent.AXIS_GAS;
        defaultContext.hatXAxis = MotionEvent.AXIS_HAT_X;
        defaultContext.hatYAxis = MotionEvent.AXIS_HAT_Y;
        defaultContext.controllerNumber = (short) 0;
        defaultContext.assignedControllerNumber = true;
        defaultContext.external = false;

        // Some devices (GPD XD) have a back button which sends input events
        // with device ID == 0. This hits the default context which would normally
        // consume these. Instead, let's ignore them since that's probably the
        // most likely case.
        defaultContext.ignoreBack = true;

        playerSlots = new PlayerSlots(getAttachedControllerMask(activityContext));

        // Register ourselves for input device notifications
        inputManager.registerInputDeviceListener(this, null);
    }

    /**
     * @return the axis's range, or null if this device doesn't have it as a joystick axis. Checked
     *         explicitly because devices report ranges for axes belonging to other sources.
     */
    private static InputDevice.MotionRange getMotionRangeForJoystickAxis(InputDevice dev, int axis) {
        InputDevice.MotionRange range;

        // First get the axis for SOURCE_JOYSTICK
        range = dev.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK);
        if (range == null) {
            // Now try the axis for SOURCE_GAMEPAD
            range = dev.getMotionRange(axis, InputDevice.SOURCE_GAMEPAD);
        }

        return range;
    }

    /**
     * {@inheritDoc} A pad gets its context and its number with its first input, or here if it is clear
     * which number it will have.
     */
    @Override
    public void onInputDeviceAdded(int deviceId) {
        scheduleAnnouncement();
    }

    /**
     * Call on the main thread when the host can take input. Announces the pad that is attached, so
     * that a game which looks for one as it starts finds it, with its real type.
     */
    public void onConnectionStarted() {
        hostReady = true;

        // USB drivers start long before the stream, so their arrivals may have failed so far
        retryPendingArrivals();
        announceOnlyPad();
    }

    private void retryPendingArrivals() {
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            if (usbDevices.valueAt(i).assignedControllerNumber) {
                announce(usbDevices.valueAt(i));
            }
        }
    }

    /**
     * A USB pad appears as Android's device first and leaves again when our driver claims it, which
     * takes a second. Wait that out, or the host would see a pad come and go.
     */
    private void scheduleAnnouncement() {
        mainThreadHandler.removeCallbacks(announcement);
        mainThreadHandler.postDelayed(announcement, ANNOUNCE_DELAY_MS);
    }

    /**
     * Numbers the attached pad that has no number yet, if there is exactly one. With several, the
     * number says who plays, and the pad that is used first becomes player 1.
     */
    private void announceOnlyPad() {
        if (stopped || !hostReady) {
            return;
        }

        int waiting = 0;
        InputDevice onlyInputDevice = null;
        UsbDeviceContext onlyUsbDevice = null;

        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev != null && isPad(dev)) {
                InputDeviceContext context = inputDeviceContexts.get(id);
                if (context == null || !context.assignedControllerNumber) {
                    waiting++;
                    onlyInputDevice = dev;
                }
            }
        }

        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            if (!usbDevices.valueAt(i).assignedControllerNumber) {
                waiting++;
                onlyUsbDevice = usbDevices.valueAt(i);
            }
        }

        if (waiting == 1) {
            announce(onlyUsbDevice != null ? onlyUsbDevice : getOrCreateContext(onlyInputDevice));
        }
    }

    /**
     * Numbers a controller and tells the host about it ahead of its first input.
     *
     * <p>With a packet, not the arrival alone. moonlight-common-c ends every arrival with a packet that
     * has the player at rest, and with multi-controller off another pad can be holding that player's
     * buttons. Our packet says so again.
     */
    private void announce(GenericControllerContext context) {
        if (context instanceof UsbDeviceContext usbContext) {
            // The lock for its reports, so that this one cannot go out after a newer one
            synchronized (usbContext.menu) {
                sendControllerInputPacket(context);
            }
        }
        else {
            sendControllerInputPacket(context);
        }
    }

    /**
     * Numbers every attached pad. For when a TV remote or the like is about to share player 1's
     * number: unless a pad has it already, the host would take the remote for the pad.
     */
    private void numberAttachedPads() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev != null && isPad(dev)) {
                assignControllerNumberIfNeeded(getOrCreateContext(dev));
            }
        }

        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            assignControllerNumberIfNeeded(usbDevices.valueAt(i));
        }
    }

    /** @return true for a gamepad that a player holds, and not for one half of another device */
    private static boolean isPad(InputDevice device) {
        return isExternal(device) && hasJoystickAxes(device) && hasGamepadButtons(device);
    }

    private InputDeviceContext getOrCreateContext(InputDevice device) {
        InputDeviceContext context = inputDeviceContexts.get(device.getId());
        if (context == null) {
            context = createInputDeviceContextForDevice(device);
            inputDeviceContexts.put(device.getId(), context);
        }
        return context;
    }

    /** {@inheritDoc} Frees the device's context and releases its controller number back to the pool. */
    @Override
    public void onInputDeviceRemoved(int deviceId) {
        InputDeviceContext context = inputDeviceContexts.get(deviceId);
        if (context != null) {
            LimeLog.info("Removed controller: "+context.name+" ("+deviceId+")");
            releaseControllerNumber(context);
            context.destroy();
            inputDeviceContexts.remove(deviceId);
        }
    }

    // This can happen when gaining/losing input focus with some devices.
    // Input devices that have a trackpad may gain/lose AXIS_RELATIVE_X/Y.
    /**
     * {@inheritDoc}
     *
     * <p>Rebuilds the context from scratch, since a change can alter the axis ranges and
     * capabilities the old context was built around.
     */
    @Override
    public void onInputDeviceChanged(int deviceId) {
        InputDevice device = InputDevice.getDevice(deviceId);
        if (device == null) {
            return;
        }

        // If we don't have a context for this device, we don't need to update anything
        InputDeviceContext existingContext = inputDeviceContexts.get(deviceId);
        if (existingContext == null) {
            return;
        }

        LimeLog.info("Device changed: "+existingContext.name+" ("+deviceId+")");

        // Migrate the existing context into this new one by moving any stateful elements
        InputDeviceContext newContext = createInputDeviceContextForDevice(device);
        newContext.migrateContext(existingContext);
        inputDeviceContexts.put(deviceId, newContext);
    }

    /**
     * Releases input focus: stops sensors, cancels rumble and detaches listeners, leaving the
     * contexts intact so the handler can be reused if the stream resumes.
     */
    public void stop() {
        if (stopped) {
            return;
        }

        // Stop new device contexts from being created or used
        stopped = true;
        mainThreadHandler.removeCallbacks(announcement);

        // Unregister our input device callbacks
        inputManager.unregisterInputDeviceListener(this);

        var inputDevices = inputDeviceContexts.snapshot();
        for (int i = 0; i < inputDevices.size(); i++) {
            InputDeviceContext deviceContext = inputDevices.valueAt(i);
            deviceContext.destroy();
        }

        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            UsbDeviceContext deviceContext = usbDevices.valueAt(i);
            deviceContext.destroy();
        }
    }

    /** Tears down everything {@link #stop()} left in place. The handler is unusable afterwards. */
    public void destroy() {
        if (!stopped) {
            stop();
        }

        sceManager.stop();
        backgroundHandlerThread.quit();
    }

    /**
     * @return true if the device reports the two analog sticks a gamepad would have. Some keyboards
     *         do too, and would take a player's place without ever moving a stick; a real pad that is
     *         also a keyboard has gamepad buttons.
     */
    private static boolean hasJoystickAxes(InputDevice device) {
        return (device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC || hasGamepadButtons(device)) &&
                (device.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
                getMotionRangeForJoystickAxis(device, MotionEvent.AXIS_X) != null &&
                getMotionRangeForJoystickAxis(device, MotionEvent.AXIS_Y) != null;
    }

    /** @return true if the device advertises the gamepad or joystick source */
    private static boolean hasGamepadButtons(InputDevice device) {
        return (device.getSources() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }

    /**
     * @return true if this device should be treated as a game controller rather than as a
     *         keyboard or remote. Deliberately stricter than Android's own source flags, which
     *         several TV remotes and virtual devices set without being usable as gamepads.
     */
    public static boolean isGameControllerDevice(InputDevice device) {
        if (device == null) {
            return true;
        }

        if (hasJoystickAxes(device) || hasGamepadButtons(device)) {
            // Has real joystick axes or gamepad buttons
            return true;
        }

        // HACK for https://issuetracker.google.com/issues/163120692
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
            if (device.getId() == -1) {
                // This "virtual" device could be input from any of the attached devices.
                // Look to see if any gamepads are connected.
                int[] ids = InputDevice.getDeviceIds();
                for (int id : ids) {
                    InputDevice dev = InputDevice.getDevice(id);
                    if (dev == null) {
                        // This device was removed during enumeration
                        continue;
                    }

                    // If there are any gamepad devices connected, we'll
                    // report that this virtual device is a gamepad.
                    if (hasJoystickAxes(dev) || hasGamepadButtons(dev)) {
                        return true;
                    }
                }
            }
        }

        // Otherwise, we'll try anything that claims to be a non-alphabetic keyboard
        return device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    /**
     * Counts the controllers available before a stream starts, so the host can be told how many
     * players to expect.
     *
     * @return bitmask with one bit set per attached controller, counting both Android input
     *         devices and USB devices this app would claim itself
     */
    public static short getAttachedControllerMask(Context context) {
        int count = 0;
        short mask = 0;

        // Count all input devices that are gamepads
        InputManager im = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
        for (int id : im.getInputDeviceIds()) {
            InputDevice dev = im.getInputDevice(id);
            if (dev == null) {
                continue;
            }

            if (hasJoystickAxes(dev)) {
                LimeLog.info("Counting InputDevice: "+dev.getName());
                mask |= 1 << count++;
            }
        }

        // Count all USB devices that match our drivers
        if (PreferenceConfiguration.readPreferences(context).usbDriver) {
            UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usbManager != null) {
                for (UsbDevice dev : usbManager.getDeviceList().values()) {
                    // We explicitly check not to claim devices that appear as InputDevices
                    // otherwise we will double count them.
                    if (UsbDriverService.shouldClaimDevice(dev, false) &&
                            !UsbDriverService.isRecognizedInputDevice(dev)) {
                        LimeLog.info("Counting UsbDevice: "+dev.getDeviceName());
                        mask |= 1 << count++;
                    }
                }
            }
        }

        LimeLog.info("Enumerated "+count+" gamepads");
        return mask;
    }

    /** Frees a controller's number and tells the host that player has left. */
    private void releaseControllerNumber(GenericControllerContext context) {
        synchronized (numberingLock) {
            // A report that is still under way on the device's own thread must not number it again
            context.numberingDone = true;

            // If we reserved a controller number, remove that reservation
            if (context.reservedControllerNumber) {
                LimeLog.info("Controller number "+context.controllerNumber+" is now available");
                playerSlots.release(context.controllerNumber);

                // Only a reserved number is a pad's own. With multi-controller off every pad shares
                // number 0, the last reporter's battery is the one shown, and nothing clears it until
                // the stream ends - accepted, since that mode merges the pads for the host too.
                batteries.clear(context.controllerNumber);
            }

            if (context instanceof UsbDeviceContext usbContext) {
                usbContext.device.setPlayerNumber(AbstractController.NO_PLAYER_NUMBER);
            }

            if (!context.assignedControllerNumber) {
                return;
            }
            context.assignedControllerNumber = false;

            // A device without a number of its own shares one with a pad that is still there: the
            // touchpad half of a pad, a TV remote, or any pad with multi-controller off. Zeroes would
            // release what that pad holds, so send its state without the device that is leaving.
            GenericControllerContext remaining = context.reservedControllerNumber ?
                    null : findContextWithNumber(context.controllerNumber, false);
            if (remaining != null) {
                sendControllerInputPacket(remaining);
            }
            else {
                // If this device sent data as a gamepad, zero the values before removing.
                // We must do this after releasing the number so this
                // causes the device to be removed on the server PC.
                conn.sendControllerInput(context.controllerNumber, getActiveControllerMask(),
                        (short) 0,
                        (byte) 0, (byte) 0,
                        (short) 0, (short) 0,
                        (short) 0, (short) 0);
            }
        }
    }

    /**
     * @param pad true to look for a pad only, and not for something that shares its number
     * @return a device that sends as this controller number, or null if there is none
     */
    private GenericControllerContext findContextWithNumber(short controllerNumber, boolean pad) {
        var inputDevices = inputDeviceContexts.snapshot();
        for (int i = 0; i < inputDevices.size(); i++) {
            if (inputDevices.valueAt(i).isController(controllerNumber) &&
                    (!pad || inputDevices.valueAt(i).hasSticks())) {
                return inputDevices.valueAt(i);
            }
        }
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            if (usbDevices.valueAt(i).isController(controllerNumber)) {
                return usbDevices.valueAt(i);
            }
        }
        return null;
    }

    /**
     * @return true if the two devices are two halves of one physical controller. Some pads expose
     *         their buttons and their sticks as separate InputDevices; without pairing them up
     *         they would consume two player slots and neither half would work properly.
     */
    private boolean isAssociatedJoystick(InputDevice originalDevice, InputDevice possibleAssociatedJoystick) {
        if (possibleAssociatedJoystick == null) {
            return false;
        }

        // This can't be an associated joystick if it's not a joystick
        if ((possibleAssociatedJoystick.getSources() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return false;
        }

        // Make sure the device names *don't* match in order to prevent us from accidentally matching
        // on another of the exact same device.
        if (possibleAssociatedJoystick.getName().equals(originalDevice.getName())) {
            return false;
        }

        // Make sure the descriptor matches. This can match in cases where two of the exact same
        // input device are connected, so we perform the name check to exclude that case.
        if (!possibleAssociatedJoystick.getDescriptor().equals(originalDevice.getDescriptor())) {
            return false;
        }

        return true;
    }

    // Called before sending input but after we've determined that this
    // is definitely a controller (not a keyboard, mouse, or something else)
    /**
     * Assigns the host-visible player number for a controller.
     *
     * <p>Built-in buttons are always player 0 — they belong to the device the user is holding.
     * External pads take the lowest free number when multi-controller mode is on, and otherwise
     * all share player 0 so that any pad drives the same host controller.
     *
     * <p>Once assigned, this is also where an arrival the host could not take yet is retried.
     *
     * <p>May run on any thread. No packet for a pad may overtake its arrival, or the host makes it a
     * default one, so a thread that finds the numbering under way on another waits for it.
     */
    private void assignControllerNumberIfNeeded(GenericControllerContext context) {
        // Every packet after the first few comes through here
        if (context.numberingDone) {
            return;
        }

        synchronized (numberingLock) {
            if (context.numberingDone) {
                return;
            }

            if (!context.assignedControllerNumber) {
                assignControllerNumber(context);
            }
            else if (context.arrivalPending) {
                reportControllerArrival(context);
            }
            else if (context == defaultContext) {
                // It has had player 1's number from the start, and on the Shield a remote connected
                // over HDMI can come through it
                numberAttachedPads();
            }
            context.numberingDone = !context.arrivalPending;
        }
    }

    /** Takes the lowest free number for this controller, or shares player 0's if there is none. */
    private void reserveControllerNumber(GenericControllerContext context) {
        LimeLog.info("Reserving the next available controller number");
        int number = playerSlots.take();
        context.reservedControllerNumber = number != PlayerSlots.NONE;
        context.controllerNumber = (short) Math.max(number, 0);
    }

    /** The part of {@link #assignControllerNumberIfNeeded} that runs once per controller. */
    private void assignControllerNumber(GenericControllerContext context) {
        if (context instanceof InputDeviceContext devContext) {
            LimeLog.info(devContext.name+" ("+context.id+") needs a controller number assigned");
            if (!devContext.external) {
                LimeLog.info("Built-in buttons hardcoded as controller 0");
                numberAttachedPads();
                context.controllerNumber = 0;
            }
            else if (prefConfig.multiController && devContext.hasJoystickAxes) {
                reserveControllerNumber(context);
            }
            else if (!devContext.hasJoystickAxes) {
                // If this device doesn't have joystick axes, it may be an input device associated
                // with another joystick (like a PS4 touchpad). We'll propagate that joystick's
                // controller number to this associated device.

                context.controllerNumber = 0;

                // For the DS4 case, the associated joystick is the next device after the touchpad.
                // We'll try the opposite case too, just to be a little future-proof.
                InputDevice associatedDevice = InputDevice.getDevice(devContext.id + 1);
                if (!isAssociatedJoystick(devContext.inputDevice, associatedDevice)) {
                    associatedDevice = InputDevice.getDevice(devContext.id - 1);
                    if (!isAssociatedJoystick(devContext.inputDevice, associatedDevice)) {
                        LimeLog.info("No associated joystick device found");
                        associatedDevice = null;
                        numberAttachedPads();
                    }
                }

                if (associatedDevice != null) {
                    InputDeviceContext associatedDeviceContext = getOrCreateContext(associatedDevice);

                    // Assign a controller number for the associated device if one isn't assigned
                    assignControllerNumberIfNeeded(associatedDeviceContext);

                    // Propagate the associated controller number
                    context.controllerNumber = associatedDeviceContext.controllerNumber;

                    LimeLog.info("Propagated controller number from "+associatedDeviceContext.name);
                }
            }
            else {
                LimeLog.info("Not reserving a controller number");
                context.controllerNumber = 0;
            }
        }
        else {
            if (prefConfig.multiController) {
                reserveControllerNumber(context);
            }
            else {
                LimeLog.info("Not reserving a controller number");
                context.controllerNumber = 0;
            }
        }

        LimeLog.info("Assigned as controller "+context.controllerNumber);
        context.assignedControllerNumber = true;

        if (context instanceof UsbDeviceContext usbContext) {
            // The game menu names a pad by this number, and holds only the controller
            usbContext.device.setPlayerNumber(context.controllerNumber);
        }

        // Report attributes of this new controller to the host
        reportControllerArrival(context);
    }

    /**
     * Sends the arrival, and leaves it pending to be retried with the controller's next input if
     * the host could not be told yet.
     *
     * <p>A controller is assigned on its first input, which can come before the stream is up: the
     * USB driver service starts from {@code Game.onCreate()}, long before the connection, and a Pro
     * Controller reports ~120 times a second from the moment it is claimed. The arrival then fails
     * with -2 (input stream not initialised), and with nothing to retry it the host saw a plain
     * default pad for the whole session — no gyro, touchpad, LED or real type. It is retried in
     * {@link #onConnectionStarted}, and with every packet until it has gone out. Both go through
     * {@link #assignControllerNumberIfNeeded}, whose lock keeps the order the host depends on: no
     * packet of the pad can reach Sunshine before the arrival and lock in the default type.
     */
    private void reportControllerArrival(GenericControllerContext context) {
        if (!ArrivalRetry.isNeeded(context.hasSticks(),
                (getActiveControllerMask() & (1 << context.controllerNumber)) != 0,
                findContextWithNumber(context.controllerNumber, true) != null)) {
            context.arrivalPending = false;
            return;
        }

        ArrivalRetry.Outcome outcome =
                ArrivalRetry.outcome(context.arrivalPending, context.sendControllerArrival());
        context.arrivalPending = outcome.pending;

        // ArrivalRetry only asks for a line on the two transitions: a pending arrival is retried
        // on every report, ~120 Hz for a Pro Controller, so a line per attempt would flood logcat
        // until the stream is up.
        if (outcome.shouldLog) {
            LimeLog.info("Controller "+context.controllerNumber+(outcome.pending
                    ? " arrival deferred until the host can take it"
                    : " arrival sent after retry"));
        }
    }

    /**
     * Reports a controller's battery to the host and to the in-game menu's label together, so the
     * two never disagree about a pad. Only for a controller the host knows, so only once its
     * arrival has gone out - see {@link ArrivalRetry#hostKnows}.
     *
     * <p>A device without sticks never reaches the label, because its number is not its own. A TV
     * remote's battery would replace player 1's. The host gets such a reading only if there is no pad
     * with that number: otherwise the device has no arrival, and nothing polls its battery.
     */
    private void publishBattery(GenericControllerContext context, byte state, byte percentage) {
        conn.sendControllerBatteryEvent((byte) context.controllerNumber, state, percentage);

        if (context.hasSticks()) {
            batteries.update(context.controllerNumber, state, percentage);
        }
    }

    /**
     * @return every controller with a battery reading worth showing, in player order. For the
     *         in-game menu's label; safe to call from the UI thread.
     */
    public List<ControllerBatteries.Reading> batterySnapshot() {
        return batteries.snapshot();
    }

    /**
     * Builds the context for a controller this app drives over USB. Simpler than the Android path:
     * our own drivers report calibrated, correctly mapped state, so there are no quirks to apply.
     */
    private UsbDeviceContext createUsbDeviceContextForDevice(AbstractController device) {
        UsbDeviceContext context = new UsbDeviceContext();

        context.id = device.getControllerId();
        context.device = device;
        context.external = true;

        context.vendorId = device.getVendorId();
        context.productId = device.getProductId();

        context.leftStickDeadzoneRadius = (float) stickDeadzone;
        context.rightStickDeadzoneRadius = (float) stickDeadzone;
        context.triggerDeadzone = 0.13f;

        return context;
    }

    /** @return true if the pad's touchpad is also a physical button, as on DualShock and DualSense */
    private static boolean hasButtonUnderTouchpad(InputDevice dev, byte type) {
        // It has to have a touchpad to have a button under it
        if ((dev.getSources() & InputDevice.SOURCE_TOUCHPAD) != InputDevice.SOURCE_TOUCHPAD) {
            return false;
        }

        // We can't use the platform API, so we'll have to just guess based on the gamepad type.
        // If this is a PlayStation controller with a touchpad, we know it has a clickpad.
        return type == MoonBridge.LI_CTYPE_PS;
    }

    /**
     * @return true if the device is external rather than part of the handheld itself
     *
     * <p>Upstream overrides the platform's answer for a list of devices whose built-in controls
     * report themselves as external, or the reverse: ASUS Tinker Board, Shield <em>Portable</em>,
     * Archos Gamepad 2, XPERIA Play and the Logitech G Cloud. All are handhelds or SBCs, and none
     * is a supported target, so this now trusts the platform. Both supported devices are set-top
     * boxes with no built-in controls at all, which is the case {@code isExternal()} gets right.
     */
    private static boolean isExternal(InputDevice dev) {
        return dev.isExternal();
    }

    /**
     * Decides whether Back from this device should navigate the app or be sent to the host as the
     * Select button.
     *
     * <p>There is no reliable flag for this, so it is inferred: a device with no gamepad buttons
     * is a remote and keeps navigation, while a gamepad's Back is only kept for navigation if
     * some other internal device provides a real Select button. Otherwise a handheld with no
     * Select button (the SHIELD Portable) would have no way to send one.
     */
    private boolean shouldIgnoreBack(InputDevice dev) {
        String devName = dev.getName();

        // The Serval has a Select button but the framework doesn't
        // know about that because it uses a non-standard scancode.
        if (devName.contains("Razer Serval")) {
            return true;
        }

        // Classify this device as a remote by name if it has no joystick axes
        if (!hasJoystickAxes(dev) && devName.toLowerCase(Locale.ROOT).contains("remote")) {
            return true;
        }

        // Otherwise, dynamically try to determine whether we should allow this
        // back button to function for navigation.
        //
        // First, check if this is an internal device we're being called on.
        if (!isExternal(dev)) {
            InputManager im = (InputManager) activityContext.getSystemService(Context.INPUT_SERVICE);

            boolean foundInternalGamepad = false;
            boolean foundInternalSelect = false;
            for (int id : im.getInputDeviceIds()) {
                InputDevice currentDev = im.getInputDevice(id);

                // Ignore external devices
                if (currentDev == null || isExternal(currentDev)) {
                    continue;
                }

                // Note that we are explicitly NOT excluding the current device we're examining here,
                // since the other gamepad buttons may be on our current device and that's fine.
                if (currentDev.hasKeys(KeyEvent.KEYCODE_BUTTON_SELECT)[0]) {
                    foundInternalSelect = true;
                }

                // We don't check KEYCODE_BUTTON_A here, since the Shield Android TV has a
                // virtual mouse device that claims to have KEYCODE_BUTTON_A. Instead, we rely
                // on the SOURCE_GAMEPAD flag to be set on gamepad devices.
                if (hasGamepadButtons(currentDev)) {
                    foundInternalGamepad = true;
                }
            }

            // Allow the back button to function for navigation if we either:
            // a) have no internal gamepad (most phones)
            // b) have an internal gamepad but also have an internal select button (GPD XD)
            // but not:
            // c) have an internal gamepad but no internal select button (NVIDIA SHIELD Portable)
            return !foundInternalGamepad || foundInternalSelect;
        }
        else {
            // For external devices, we want to pass through the back button if the device
            // has no gamepad axes or gamepad buttons.
            return !hasJoystickAxes(dev) && !hasGamepadButtons(dev);
        }
    }

    /**
     * Probes an Android input device and builds its context: axis ranges, deadzones, button
     * availability, and the per-vendor corrections for everything the device misreports.
     *
     * <p>The bulk of this method is those corrections. They are keyed on vendor and product ID
     * and each one exists because a specific controller behaves incorrectly without it.
     */
    private InputDeviceContext createInputDeviceContextForDevice(InputDevice dev) {
        InputDeviceContext context = new InputDeviceContext();
        String devName = dev.getName();

        LimeLog.info("Creating controller context for device: "+devName);
        LimeLog.info("Vendor ID: " + dev.getVendorId());
        LimeLog.info("Product ID: "+dev.getProductId());
        LimeLog.info(dev.toString());

        context.inputDevice = dev;
        context.name = devName;
        context.id = dev.getId();
        context.external = isExternal(dev);

        context.vendorId = dev.getVendorId();
        context.productId = dev.getProductId();

        // These aren't always present in the Android key layout files, so they won't show up
        // in our normal InputDevice.hasKeys() probing.
        context.hasPaddles = MoonBridge.guessControllerHasPaddles(context.vendorId, context.productId);
        context.hasShare = MoonBridge.guessControllerHasShareButton(context.vendorId, context.productId);

        // Try to use the InputDevice's associated vibrators first
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasQuadAmplitudeControlledRumbleVibrators(dev.getVibratorManager())) {
            context.vibratorManager = dev.getVibratorManager();
            context.quadVibrators = true;
        }
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasDualAmplitudeControlledRumbleVibrators(dev.getVibratorManager())) {
            context.vibratorManager = dev.getVibratorManager();
            context.quadVibrators = false;
        }
        else {
            Vibrator vibrator = inputDeviceVibrator(dev);
            if (vibrator.hasVibrator()) {
                context.vibrator = vibrator;
            }
        }

        // On Android 12, we can try to use the InputDevice's sensors. This may not work if the
        // Linux kernel version doesn't have motion sensor support, which is common for third-party
        // gamepads.
        //
        // InputDevice.getSensorManager() is the API 31 entry point for pad motion sensors, so the
        // Shield never reaches it. Upstream additionally narrowed this to Sony and Nintendo pads on
        // Android 12, where touching InputDeviceSensorManager could NPE on a background thread;
        // neither supported device is API 31 or 32, so that narrowing is gone.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && prefConfig.gamepadMotionSensors) {
            if (dev.getSensorManager().getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null || dev.getSensorManager().getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                context.sensorManager = dev.getSensorManager();
            }
        }

        // Check if this device has a usable RGB LED and cache that result
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (Light light : dev.getLightsManager().getLights()) {
                if (light.hasRgbControl()) {
                    context.hasRgbLed = true;
                    break;
                }
            }
        }

        // Detect if the gamepad has Mode and Select buttons according to the Android key layouts.
        // We do this first because other codepaths below may override these defaults.
        boolean[] buttons = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK, 0);
        context.hasMode = buttons[0];
        context.hasSelect = buttons[1] || buttons[2];

        context.touchpadXRange = dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD);
        context.touchpadYRange = dev.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD);
        context.touchpadPressureRange = dev.getMotionRange(MotionEvent.AXIS_PRESSURE, InputDevice.SOURCE_TOUCHPAD);

        context.leftStickXAxis = MotionEvent.AXIS_X;
        context.leftStickYAxis = MotionEvent.AXIS_Y;
        context.hasJoystickAxes = hasJoystickAxes(dev);
        context.isKeyboard = !isGameControllerDevice(dev);

        // This is hack to deal with the Nvidia Shield's modifications that causes the DS4 clickpad
        // to work as a duplicate Select button instead of a unique button we can handle separately.
        context.isDualShockStandaloneTouchpad =
                context.vendorId == 0x054c && // Sony
                devName.endsWith(" Touchpad") &&
                dev.getSources() == (InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_MOUSE);

        InputDevice.MotionRange leftTriggerRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_LTRIGGER);
        InputDevice.MotionRange rightTriggerRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RTRIGGER);
        InputDevice.MotionRange brakeRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_BRAKE);
        InputDevice.MotionRange gasRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_GAS);
        InputDevice.MotionRange throttleRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_THROTTLE);
        if (leftTriggerRange != null && rightTriggerRange != null)
        {
            // Some controllers use LTRIGGER and RTRIGGER (like Ouya)
            context.leftTriggerAxis = MotionEvent.AXIS_LTRIGGER;
            context.rightTriggerAxis = MotionEvent.AXIS_RTRIGGER;
        }
        else if (brakeRange != null && gasRange != null)
        {
            // Others use GAS and BRAKE (like Moga)
            context.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
            context.rightTriggerAxis = MotionEvent.AXIS_GAS;
        }
        else if (brakeRange != null && throttleRange != null)
        {
            // Others use THROTTLE and BRAKE (like Xiaomi)
            context.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
            context.rightTriggerAxis = MotionEvent.AXIS_THROTTLE;
        }
        else
        {
            InputDevice.MotionRange rxRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RX);
            InputDevice.MotionRange ryRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RY);
            if (rxRange != null && ryRange != null && devName != null) {
                if (dev.getVendorId() == 0x054c) { // Sony
                    if (dev.hasKeys(KeyEvent.KEYCODE_BUTTON_C)[0]) {
                        LimeLog.info("Detected non-standard DualShock 4 mapping");
                        context.isNonStandardDualShock4 = true;
                    } else {
                        LimeLog.info("Detected DualShock 4 (Linux standard mapping)");
                        context.usesLinuxGamepadStandardFaceButtons = true;
                    }
                }

                if (context.isNonStandardDualShock4) {
                    // The old DS4 driver uses RX and RY for triggers
                    context.leftTriggerAxis = MotionEvent.AXIS_RX;
                    context.rightTriggerAxis = MotionEvent.AXIS_RY;

                    // DS4 has Select and Mode buttons (possibly mapped non-standard)
                    context.hasSelect = true;
                    context.hasMode = true;
                }
                else {
                    // If it's not a non-standard DS4 controller, it's probably an Xbox controller or
                    // other sane controller that uses RX and RY for right stick and Z and RZ for triggers.
                    context.rightStickXAxis = MotionEvent.AXIS_RX;
                    context.rightStickYAxis = MotionEvent.AXIS_RY;

                    // While it's likely that Z and RZ are triggers, we may have digital trigger buttons
                    // instead. We must check that we actually have Z and RZ axes before assigning them.
                    if (getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_Z) != null &&
                            getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RZ) != null) {
                        context.leftTriggerAxis = MotionEvent.AXIS_Z;
                        context.rightTriggerAxis = MotionEvent.AXIS_RZ;
                    }
                }

                // Triggers always idle negative on axes that are centered at zero
                context.triggersIdleNegative = true;
            }
        }

        if (context.rightStickXAxis == -1 && context.rightStickYAxis == -1) {
            InputDevice.MotionRange zRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_Z);
            InputDevice.MotionRange rzRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RZ);

            // Most other controllers use Z and RZ for the right stick
            if (zRange != null && rzRange != null) {
                context.rightStickXAxis = MotionEvent.AXIS_Z;
                context.rightStickYAxis = MotionEvent.AXIS_RZ;
            }
            else {
                InputDevice.MotionRange rxRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RX);
                InputDevice.MotionRange ryRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RY);

                // Try RX and RY now
                if (rxRange != null && ryRange != null) {
                    context.rightStickXAxis = MotionEvent.AXIS_RX;
                    context.rightStickYAxis = MotionEvent.AXIS_RY;
                }
            }
        }

        // Some devices have "hats" for d-pads
        InputDevice.MotionRange hatXRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_HAT_X);
        InputDevice.MotionRange hatYRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_HAT_Y);
        if (hatXRange != null && hatYRange != null) {
            context.hatXAxis = MotionEvent.AXIS_HAT_X;
            context.hatYAxis = MotionEvent.AXIS_HAT_Y;
        }

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            context.leftStickDeadzoneRadius = (float) stickDeadzone;
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            context.rightStickDeadzoneRadius = (float) stickDeadzone;
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            InputDevice.MotionRange ltRange = getMotionRangeForJoystickAxis(dev, context.leftTriggerAxis);
            InputDevice.MotionRange rtRange = getMotionRangeForJoystickAxis(dev, context.rightTriggerAxis);

            // It's important to have a valid deadzone so controller packet batching works properly
            context.triggerDeadzone = Math.max(Math.abs(ltRange.getFlat()), Math.abs(rtRange.getFlat()));

            // For triggers without (valid) deadzones, we'll use 13% (around XInput's default)
            if (context.triggerDeadzone < 0.13f ||
                context.triggerDeadzone > 0.30f)
            {
                context.triggerDeadzone = 0.13f;
            }
        }

        // The ADT-1 controller needs a similar fixup to the ASUS Gamepad
        if (dev.getVendorId() == 0x18d1 && dev.getProductId() == 0x2c40) {
            context.backIsStart = true;
            context.modeIsSelect = true;
            context.triggerDeadzone = 0.30f;
            context.hasSelect = true;
            context.hasMode = false;
        }

        context.ignoreBack = shouldIgnoreBack(dev);

        if (devName != null) {
            // For the Nexus Player (and probably other ATV devices), we should
            // use the back button as start since it doesn't have a start/menu button
            // on the controller
            if (devName.contains("ASUS Gamepad")) {
                boolean[] hasStartKey = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU, 0);
                if (!hasStartKey[0] && !hasStartKey[1]) {
                    context.backIsStart = true;
                    context.modeIsSelect = true;
                    context.hasSelect = true;
                    context.hasMode = false;
                }

                // The ASUS Gamepad has triggers that sit far forward and are prone to false presses
                // so we increase the deadzone on them to minimize this
                context.triggerDeadzone = 0.30f;
            }
            // SHIELD controllers will use small stick deadzones
            else if (devName.contains("SHIELD") || devName.contains("NVIDIA Controller")) {
                // The big Nvidia button on the Shield controllers acts like a Search button. It
                // summons the Google Assistant on the Shield TV. On my Pixel 4, it seems to do
                // nothing, so we can hijack it to act like a mode button.
                if (devName.contains("NVIDIA Controller v01.03") || devName.contains("NVIDIA Controller v01.04")) {
                    context.searchIsMode = true;
                    context.hasMode = true;
                }
            }
            // The Serval has a couple of unknown buttons that are start and select. It also has
            // a back button which we want to ignore since there's already a select button.
            else if (devName.contains("Razer Serval")) {
                context.isServal = true;

                // Serval has Select and Mode buttons (possibly mapped non-standard)
                context.hasMode = true;
                context.hasSelect = true;
            }
            // The Xbox One S Bluetooth controller has some mappings that need fixing up.
            // However, Microsoft released a firmware update with no change to VID/PID
            // or device name that fixed the mappings for Android. Since there's
            // no good way to detect this, we'll use the presence of GAS/BRAKE axes
            // that were added in the latest firmware. If those are present, the only
            // required fixup is ignoring the select button.
            else if (devName.equals("Xbox Wireless Controller")) {
                if (gasRange == null) {
                    context.isNonStandardXboxBtController = true;

                    // Xbox One S has Select and Mode buttons (possibly mapped non-standard)
                    context.hasMode = true;
                    context.hasSelect = true;
                }
            }
        }

        // Thrustmaster Score A gamepad home button reports directly to android as
        // KEY_HOMEPAGE event on another event channel
        if (dev.getVendorId() == 0x044f && dev.getProductId() == 0xb328) {
            context.hasMode = false;
        }

        LimeLog.info("Analog stick deadzone: "+context.leftStickDeadzoneRadius+" "+context.rightStickDeadzoneRadius);
        LimeLog.info("Trigger deadzone: "+context.triggerDeadzone);

        return context;
    }

    /** @return the context for the event's device, or the default context if it has none */
    private InputDeviceContext getContextForEvent(InputEvent event) {
        // Don't return a context if we're stopped
        if (stopped) {
            return null;
        }
        else if (event.getDeviceId() == 0) {
            // Unknown devices use the default context
            return defaultContext;
        }

        // Return the existing context if it exists. This is the fast path for every motion and
        // key event after the first from a device, and it deliberately runs before the
        // getDevice() probe below: getDevice() is InputManager's cache lookup under a lock,
        // which Game.handleMotionEvent() was already reworked to avoid on the per-event path.
        // An event that arrives after its device is removed can still find the context here;
        // that is harmless, since the packet it produces is absolute and onInputDeviceRemoved()
        // drops the context.
        InputDeviceContext context = inputDeviceContexts.get(event.getDeviceId());
        if (context != null) {
            return context;
        }

        // HACK for https://issuetracker.google.com/issues/163120692
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
            if (event.getDeviceId() == -1) {
                return defaultContext;
            }
        }

        if (event.getDevice() == null) {
            // During device removal, sometimes we can get events after the
            // input device has been destroyed. In this case we'll see a
            // != 0 device ID but no device attached.
            return null;
        }

        // Otherwise create a new context
        return getOrCreateContext(event.getDevice());
    }

    /** @return whichever value is further from zero, preserving sign */
    private short maxByMagnitude(short a, short b) {
        int absA = Math.abs(a);
        int absB = Math.abs(b);
        if (absA > absB) {
            return a;
        }
        else {
            return b;
        }
    }

    /** @return bitmask of the player numbers currently in use, as the host expects to see them */
    private short getActiveControllerMask() {
        if (prefConfig.multiController) {
            return playerSlots.mask();
        }
        else {
            // Only Player 1 is active with multi-controller disabled
            return 1;
        }
    }

    /** @return true if the two capacities are close enough not to be worth another packet */
    private static boolean areBatteryCapacitiesEqual(float first, float second) {
        // With no NaNs involved, it is a simple equality comparison.
        if (!Float.isNaN(first) && !Float.isNaN(second)) {
            return first == second;
        }
        else {
            // If we have a NaN in one or both positions, compare NaN-ness instead.
            // Equality comparisons will always return false for NaN.
            return Float.isNaN(first) == Float.isNaN(second);
        }
    }

    // This must not be called on the main thread due to risk of ANRs!
    /** Reports the controller's charge state to the host, so it can display the battery level. */
    private void sendControllerBatteryPacket(InputDeviceContext context) {
        int currentBatteryStatus;
        float currentBatteryCapacity;

        // Use the BatteryState object introduced in Android S, if it's available and present.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.inputDevice.getBatteryState().isPresent()) {
            currentBatteryStatus = context.inputDevice.getBatteryState().getStatus();
            currentBatteryCapacity = context.inputDevice.getBatteryState().getCapacity();
        }
        else if (sceManager.isRecognizedDevice(context.inputDevice)) {
            // On the SHIELD Android TV, we can use a proprietary API to access battery/charge state.
            // We will convert it to the same form used by BatteryState to share code.
            int batteryPercentage = sceManager.getBatteryPercentage(context.inputDevice);
            if (batteryPercentage < 0) {
                currentBatteryCapacity = Float.NaN;
            }
            else {
                currentBatteryCapacity = batteryPercentage / 100.f;
            }

            SceConnectionType connectionType = sceManager.getConnectionType(context.inputDevice);
            SceChargingState chargingState = sceManager.getChargingState(context.inputDevice);

            // We can make some assumptions about charge state based on the connection type
            if (connectionType == SceConnectionType.WIRED || connectionType == SceConnectionType.BOTH) {
                if (batteryPercentage == 100) {
                    currentBatteryStatus = BatteryState.STATUS_FULL;
                }
                else if (chargingState == SceChargingState.NOT_CHARGING) {
                    currentBatteryStatus = BatteryState.STATUS_NOT_CHARGING;
                }
                else {
                    currentBatteryStatus = BatteryState.STATUS_CHARGING;
                }
            }
            else if (connectionType == SceConnectionType.WIRELESS) {
                if (chargingState == SceChargingState.CHARGING) {
                    currentBatteryStatus = BatteryState.STATUS_CHARGING;
                }
                else {
                    currentBatteryStatus = BatteryState.STATUS_DISCHARGING;
                }
            }
            else {
                // If connection type is unknown, just use the charge state
                if (batteryPercentage == 100) {
                    currentBatteryStatus = BatteryState.STATUS_FULL;
                }
                else if (chargingState == SceChargingState.NOT_CHARGING) {
                    currentBatteryStatus = BatteryState.STATUS_DISCHARGING;
                }
                else if (chargingState == SceChargingState.CHARGING) {
                    currentBatteryStatus = BatteryState.STATUS_CHARGING;
                }
                else {
                    currentBatteryStatus = BatteryState.STATUS_UNKNOWN;
                }
            }
        }
        else {
            return;
        }

        if (currentBatteryStatus != context.lastReportedBatteryStatus ||
                !areBatteryCapacitiesEqual(currentBatteryCapacity, context.lastReportedBatteryCapacity)) {
            byte state = switch (currentBatteryStatus) {
                case BatteryState.STATUS_UNKNOWN -> MoonBridge.LI_BATTERY_STATE_UNKNOWN;
                case BatteryState.STATUS_CHARGING -> MoonBridge.LI_BATTERY_STATE_CHARGING;
                case BatteryState.STATUS_DISCHARGING -> MoonBridge.LI_BATTERY_STATE_DISCHARGING;
                case BatteryState.STATUS_NOT_CHARGING -> MoonBridge.LI_BATTERY_STATE_NOT_CHARGING;
                case BatteryState.STATUS_FULL -> MoonBridge.LI_BATTERY_STATE_FULL;
                // Not a status Moonlight has a word for; leave the last report standing. A
                // switch expression cannot return from the method, hence the sentinel.
                default -> (byte) -1;
            };
            if (state < 0) {
                return;
            }

            byte percentage = Float.isNaN(currentBatteryCapacity)
                    ? MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN
                    : (byte)(currentBatteryCapacity * 100);

            publishBattery(context, state, percentage);

            context.lastReportedBatteryStatus = currentBatteryStatus;
            context.lastReportedBatteryCapacity = currentBatteryCapacity;
        }
    }

    /**
     * Sends the controller's current state to the host.
     *
     * <p>When multi-controller mode is off, every context is merged into one packet — the strongest
     * deflection of each axis and the union of all buttons — so several physical pads act as one.
     */
    private void sendControllerInputPacket(GenericControllerContext originalContext) {
        assignControllerNumberIfNeeded(originalContext);

        // Take the context's controller number and fuse all inputs with the same number
        short controllerNumber = originalContext.controllerNumber;
        int inputMap = 0;
        byte leftTrigger = 0;
        byte rightTrigger = 0;
        short leftStickX = 0;
        short leftStickY = 0;
        short rightStickX = 0;
        short rightStickY = 0;

        // In order to properly handle controllers that are split into multiple devices,
        // we must aggregate all controllers with the same controller number into a single
        // device before we send it.
        var inputDevices = inputDeviceContexts.snapshot();
        for (int i = 0; i < inputDevices.size(); i++) {
            GenericControllerContext context = inputDevices.valueAt(i);
            if (context.assignedControllerNumber &&
                    context.controllerNumber == controllerNumber &&
                    context.mouseEmulationActive == originalContext.mouseEmulationActive) {
                inputMap |= context.inputMap;
                leftTrigger = AxisState.maxTrigger(leftTrigger, context.leftTrigger);
                rightTrigger = AxisState.maxTrigger(rightTrigger, context.rightTrigger);
                leftStickX = maxByMagnitude(leftStickX, context.leftStickX);
                leftStickY = maxByMagnitude(leftStickY, context.leftStickY);
                rightStickX = maxByMagnitude(rightStickX, context.rightStickX);
                rightStickY = maxByMagnitude(rightStickY, context.rightStickY);
            }
        }
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            GenericControllerContext context = usbDevices.valueAt(i);
            if (context.assignedControllerNumber &&
                    context.controllerNumber == controllerNumber &&
                    context.mouseEmulationActive == originalContext.mouseEmulationActive) {
                inputMap |= context.inputMap;
                leftTrigger = AxisState.maxTrigger(leftTrigger, context.leftTrigger);
                rightTrigger = AxisState.maxTrigger(rightTrigger, context.rightTrigger);
                leftStickX = maxByMagnitude(leftStickX, context.leftStickX);
                leftStickY = maxByMagnitude(leftStickY, context.leftStickY);
                rightStickX = maxByMagnitude(rightStickX, context.rightStickX);
                rightStickY = maxByMagnitude(rightStickY, context.rightStickY);
            }
        }
        if (defaultContext.controllerNumber == controllerNumber) {
            inputMap |= defaultContext.inputMap;
            leftTrigger = AxisState.maxTrigger(leftTrigger, defaultContext.leftTrigger);
            rightTrigger = AxisState.maxTrigger(rightTrigger, defaultContext.rightTrigger);
            leftStickX = maxByMagnitude(leftStickX, defaultContext.leftStickX);
            leftStickY = maxByMagnitude(leftStickY, defaultContext.leftStickY);
            rightStickX = maxByMagnitude(rightStickX, defaultContext.rightStickX);
            rightStickY = maxByMagnitude(rightStickY, defaultContext.rightStickY);
        }

        if (originalContext.mouseEmulationActive) {
            int changedMask = inputMap ^  originalContext.mouseEmulationLastInputMap;

            boolean aDown = (inputMap & ControllerPacket.A_FLAG) != 0;
            boolean bDown = (inputMap & ControllerPacket.B_FLAG) != 0;

            originalContext.mouseEmulationLastInputMap = inputMap;

            if ((changedMask & ControllerPacket.A_FLAG) != 0) {
                if (aDown) {
                    conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                }
                else {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                }
            }
            if ((changedMask & ControllerPacket.B_FLAG) != 0) {
                if (bDown) {
                    conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                }
                else {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                }
            }
            if ((changedMask & ControllerPacket.UP_FLAG) != 0) {
                if ((inputMap & ControllerPacket.UP_FLAG) != 0) {
                    conn.sendMouseScroll((byte) 1);
                }
            }
            if ((changedMask & ControllerPacket.DOWN_FLAG) != 0) {
                if ((inputMap & ControllerPacket.DOWN_FLAG) != 0) {
                    conn.sendMouseScroll((byte) -1);
                }
            }
            if ((changedMask & ControllerPacket.RIGHT_FLAG) != 0) {
                if ((inputMap & ControllerPacket.RIGHT_FLAG) != 0) {
                    conn.sendMouseHScroll((byte) 1);
                }
            }
            if ((changedMask & ControllerPacket.LEFT_FLAG) != 0) {
                if ((inputMap & ControllerPacket.LEFT_FLAG) != 0) {
                    conn.sendMouseHScroll((byte) -1);
                }
            }

            conn.sendControllerInput(controllerNumber, getActiveControllerMask(),
                    (short)0, (byte)0, (byte)0, (short)0, (short)0, (short)0, (short)0);
        }
        else {
            conn.sendControllerInput(controllerNumber, getActiveControllerMask(),
                    inputMap,
                    leftTrigger, rightTrigger,
                    leftStickX, leftStickY,
                    rightStickX, rightStickY);
        }
    }

    private final int REMAP_IGNORE = -1;
    private final int REMAP_CONSUME = -2;

    // Return a valid keycode, -2 to consume, or -1 to not consume the event
    // Device MAY BE NULL
    /**
     * Applies this device's button remapping to a key event.
     *
     * @return the host button flag to report, or 0 if the key isn't a controller button
     */
    private int handleRemapping(InputDeviceContext context, KeyEvent event) {
        // Don't capture the back button if configured
        if (context.ignoreBack) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                return REMAP_IGNORE;
            }
        }

        // If we know this gamepad has a share button and receive an unmapped
        // KEY_RECORD event, report that as a share button press.
        if (context.hasShare) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN &&
                    event.getScanCode() == 167) {
                return KeyEvent.KEYCODE_MEDIA_RECORD;
            }
        }

        // The Shield's key layout files map the DualShock 4 clickpad button to
        // BUTTON_SELECT instead of something sane like BUTTON_1 as the standard AOSP
        // mapping does. If we get a button from a Sony device reported as BUTTON_SELECT
        // that matches the keycode used by hid-sony for the clickpad or it's from the
        // separate touchpad input device, remap it to BUTTON_1 to match the current AOSP
        // layout and trigger our touchpad button logic.
        if (context.vendorId == 0x054c &&
                event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_SELECT &&
                (event.getScanCode() == 317 || context.isDualShockStandaloneTouchpad)) {
            return KeyEvent.KEYCODE_BUTTON_1;
        }

        // Override mode button for 8BitDo controllers
        if (context.vendorId == 0x2dc8 && event.getScanCode() == 306) {
            return KeyEvent.KEYCODE_BUTTON_MODE;
        }

        // The Switch Pro controller uses the built-in mapping on Android 11 and later.
        if ((context.vendorId == 0x0f0d && context.productId == 0x00c1) || // HORIPAD for Switch
                // The PowerA Pro reports no VID/PID at all, so match on its device name
                (context.vendorId == 0 && context.productId == 0 && "Lic Pro Controller".equals(context.name))) {
            switch (event.getScanCode()) {
                case 0x130:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 0x131:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 0x132:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 0x133:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 0x134:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 0x135:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                case 0x136:
                    return KeyEvent.KEYCODE_BUTTON_L2;
                case 0x137:
                    return KeyEvent.KEYCODE_BUTTON_R2;
                case 0x138:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 0x139:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 0x13A:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 0x13B:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 0x13D:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
            }
        }

        if (context.usesLinuxGamepadStandardFaceButtons) {
            // Android's Generic.kl swaps BTN_NORTH and BTN_WEST
            switch (event.getScanCode()) {
                case 304:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 305:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_X;
            }
        }

        if (context.isNonStandardDualShock4) {
            switch (event.getScanCode()) {
                case 304:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 305:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 306:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 309:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                /*
                **** Using analog triggers instead ****
                case 310:
                    return KeyEvent.KEYCODE_BUTTON_L2;
                case 311:
                    return KeyEvent.KEYCODE_BUTTON_R2;
                */
                case 312:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 313:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 314:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 315:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 316:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                default:
                    return REMAP_CONSUME;
            }
        }
        // If this is a Serval controller sending an unknown key code, it's probably
        // the start and select buttons
        else if (context.isServal && event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN) {
            switch (event.getScanCode())  {
                case 314:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 315:
                    return KeyEvent.KEYCODE_BUTTON_START;
            }
        }
        else if (context.isNonStandardXboxBtController) {
            switch (event.getScanCode()) {
                case 306:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 309:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                case 310:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 311:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 312:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 313:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 139:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                default:
                    // Other buttons are mapped correctly
            }

            // The Xbox button is sent as MENU
            if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                return KeyEvent.KEYCODE_BUTTON_MODE;
            }
        }
        else if (context.vendorId == 0x0b05 && // ASUS
                     (context.productId == 0x7900 || // Kunai - USB
                      context.productId == 0x7902)) // Kunai - Bluetooth
        {
            // ROG Kunai has special M1-M4 buttons that are accessible via the
            // joycon-style detachable controllers that we should map to Start
            // and Select.
            switch (event.getScanCode()) {
                case 264:
                case 266:
                    return KeyEvent.KEYCODE_BUTTON_START;

                case 265:
                case 267:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
            }
        }

        if (context.hatXAxis == -1 &&
                 context.hatYAxis == -1 &&
                 /* FIXME: There's no good way to know for sure if xpad is bound
                    to this device, so we won't use the name to validate if these
                    scancodes should be mapped to DPAD

                    context.isXboxController &&
                  */
                 event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN) {
            // If there's not a proper Xbox controller mapping, we'll translate the raw d-pad
            // scan codes into proper key codes
            switch (event.getScanCode())
            {
            case 704:
                return KeyEvent.KEYCODE_DPAD_LEFT;
            case 705:
                return KeyEvent.KEYCODE_DPAD_RIGHT;
            case 706:
                return KeyEvent.KEYCODE_DPAD_UP;
            case 707:
                return KeyEvent.KEYCODE_DPAD_DOWN;
            }
        }

        // Past here we can fixup the keycode and potentially trigger
        // another special case so we need to remember what keycode we're using
        int keyCode = event.getKeyCode();

        // This is a hack for (at least) the "Tablet Remote" app
        // which sends BACK with META_ALT_ON instead of KEYCODE_BUTTON_B
        if (keyCode == KeyEvent.KEYCODE_BACK &&
                !event.hasNoModifiers() &&
                (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0)
        {
            keyCode = KeyEvent.KEYCODE_BUTTON_B;
        }

        if (keyCode == KeyEvent.KEYCODE_BUTTON_START ||
                keyCode == KeyEvent.KEYCODE_MENU) {
            // Ensure that we never use back as start if we have a real start
            context.backIsStart = false;
        }
        else if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) {
            // Don't use mode as select if we have a select
            context.modeIsSelect = false;
        }
        else if (context.backIsStart && keyCode == KeyEvent.KEYCODE_BACK) {
            // Emulate the start button with back
            return KeyEvent.KEYCODE_BUTTON_START;
        }
        else if (context.modeIsSelect && keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            // Emulate the select button with mode
            return KeyEvent.KEYCODE_BUTTON_SELECT;
        }
        else if (context.searchIsMode && keyCode == KeyEvent.KEYCODE_SEARCH) {
            // Emulate the mode button with search
            return KeyEvent.KEYCODE_BUTTON_MODE;
        }

        return keyCode;
    }

    /** Swaps A/B and X/Y for users who prefer the Nintendo face button layout. */
    private int handleFlipFaceButtons(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A:
                return KeyEvent.KEYCODE_BUTTON_B;
            case KeyEvent.KEYCODE_BUTTON_B:
                return KeyEvent.KEYCODE_BUTTON_A;
            case KeyEvent.KEYCODE_BUTTON_X:
                return KeyEvent.KEYCODE_BUTTON_Y;
            case KeyEvent.KEYCODE_BUTTON_Y:
                return KeyEvent.KEYCODE_BUTTON_X;
            default:
                return keyCode;
        }
    }

    /**
     * @return the context's own scratch vector, loaded with the given values. Reused rather than
     *         allocated because this runs for every axis event.
     */
    private static Vector2d populateCachedVector(GenericControllerContext context, float x, float y) {
        // Reinitialize the context's cached Vector2d object
        context.stickVector.initialize(x, y);
        return context.stickVector;
    }

    /**
     * Applies a radial deadzone, or deadzone compensation for a negative radius.
     *
     * <p>Radial rather than per-axis, so that diagonal movement isn't clipped into a square.
     * Compensation is the inverse case, for worn sticks that no longer reach full deflection: the
     * magnitude is scaled up so reduced travel still covers the whole range, clamped to the unit
     * circle, with a small fixed deadzone left in to reject drift.
     *
     * @param deadzoneRadius positive for a deadzone, negative for compensation
     */
    private void handleDeadZone(Vector2d stickVector, float deadzoneRadius) {
        double magnitude = stickVector.getMagnitude();

        if (deadzoneRadius < 0) {
            // Negative values mean deadzone compensation: the stick is worn and no longer
            // reaches full deflection, so scale the magnitude up such that the reduced
            // travel covers the full range. A small fixed deadzone still guards drift.
            if (magnitude <= COMPENSATED_CENTER_DEADZONE) {
                stickVector.initialize(0, 0);
            }
            else {
                double scale = 1.0 / (1.0 + deadzoneRadius);
                if (magnitude * scale > 1.0) {
                    // Clamp to the unit circle so we never exceed full deflection
                    scale = 1.0 / magnitude;
                }
                stickVector.scalarMultiply(scale);
            }
            return;
        }

        if (magnitude <= deadzoneRadius) {
            // Deadzone
            stickVector.initialize(0, 0);
        }

        // We're not normalizing here because we let the computer handle the deadzones.
        // Normalizing can make the deadzones larger than they should be after the computer also
        // evaluates the deadzone.
    }

    /**
     * Normalises, deadzones and stores one complete set of axis values, then sends the resulting
     * controller state to the host.
     */
    private void handleAxisSet(InputDeviceContext context, float lsX, float lsY, float rsX,
                               float rsY, float lt, float rt, float hatX, float hatY) {

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            Vector2d leftStickVector = populateCachedVector(context, lsX, lsY);

            handleDeadZone(leftStickVector, context.leftStickDeadzoneRadius);

            context.leftStickX = (short) (leftStickVector.getX() * 0x7FFE);
            context.leftStickY = (short) (-leftStickVector.getY() * 0x7FFE);
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            Vector2d rightStickVector = populateCachedVector(context, rsX, rsY);

            handleDeadZone(rightStickVector, context.rightStickDeadzoneRadius);

            context.rightStickX = (short) (rightStickVector.getX() * 0x7FFE);
            context.rightStickY = (short) (-rightStickVector.getY() * 0x7FFE);
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            context.leftTriggerAxisUsed |= lt != 0;
            context.rightTriggerAxisUsed |= rt != 0;
            context.leftTrigger = AxisState.applyTrigger(context.leftTrigger, lt,
                    context.leftTriggerAxisUsed, context.triggersIdleNegative, context.triggerDeadzone);
            context.rightTrigger = AxisState.applyTrigger(context.rightTrigger, rt,
                    context.rightTriggerAxisUsed, context.triggersIdleNegative, context.triggerDeadzone);
        }

        if (context.hatXAxis != -1 && context.hatYAxis != -1) {
            context.hatXAxisUsed |= AxisState.isHatPressed(hatX);
            context.hatYAxisUsed |= AxisState.isHatPressed(hatY);
            context.inputMap = AxisState.applyHat(context.inputMap, hatX, context.hatXAxisUsed,
                    ControllerPacket.LEFT_FLAG, ControllerPacket.RIGHT_FLAG);
            context.inputMap = AxisState.applyHat(context.inputMap, hatY, context.hatYAxisUsed,
                    ControllerPacket.UP_FLAG, ControllerPacket.DOWN_FLAG);
        }

        sendControllerInputPacket(context);
    }

    // Normalize the given raw float value into a 0.0-1.0f range
    /** @return the raw axis value rescaled into -1.0 to 1.0 using the axis's reported range */
    private float normalizeRawValueWithRange(float value, InputDevice.MotionRange range) {
        value = Math.max(value, range.getMin());
        value = Math.min(value, range.getMax());

        value -= range.getMin();

        return value / range.getRange();
    }

    /**
     * Forwards one touchpad contact to the host as a normalised touch event.
     *
     * @return true if the host accepted it; false means the host doesn't support touch events and
     *         the caller should fall back to emulating a mouse
     */
    private boolean sendTouchpadEventForPointer(InputDeviceContext context, MotionEvent event, byte touchType, int pointerIndex) {
        float normalizedX = normalizeRawValueWithRange(event.getX(pointerIndex), context.touchpadXRange);
        float normalizedY = normalizeRawValueWithRange(event.getY(pointerIndex), context.touchpadYRange);
        float normalizedPressure = context.touchpadPressureRange != null ?
                normalizeRawValueWithRange(event.getPressure(pointerIndex), context.touchpadPressureRange)
                : 0;

        return conn.sendControllerTouchEvent((byte)context.controllerNumber, touchType,
                event.getPointerId(pointerIndex),
                normalizedX, normalizedY, normalizedPressure) != MoonBridge.LI_ERR_UNSUPPORTED;
    }

    /**
     * Handles events from a controller's touchpad (DualShock, DualSense).
     *
     * @return true if the event was consumed as touchpad input
     */
    public boolean tryHandleTouchpadEvent(MotionEvent event) {
        // Bail if this is not a touchpad or mouse event
        if (event.getSource() != InputDevice.SOURCE_TOUCHPAD &&
                event.getSource() != InputDevice.SOURCE_MOUSE) {
            return false;
        }

        // Only get a context if one already exists. We want to ensure we don't report non-gamepads.
        InputDeviceContext context = inputDeviceContexts.get(event.getDeviceId());
        if (context == null) {
            return false;
        }

        // When we're working with a mouse source instead of a touchpad, we're quite limited in
        // what useful input we can provide via the controller API. The ABS_X/ABS_Y values are
        // screen coordinates rather than touchpad coordinates. For now, we will just support
        // the clickpad button and nothing else.
        if (event.getSource() == InputDevice.SOURCE_MOUSE) {
            // Unlike the touchpad where down and up refer to individual touches on the touchpad,
            // down and up on a mouse indicates the state of the left mouse button.
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    break;
                default:
                    break;
            }

            return !prefConfig.gamepadTouchpadAsMouse;
        }

        byte touchType;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                touchType = MoonBridge.LI_TOUCH_EVENT_DOWN;
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if ((event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                    touchType = MoonBridge.LI_TOUCH_EVENT_CANCEL;
                }
                else {
                    touchType = MoonBridge.LI_TOUCH_EVENT_UP;
                }
                break;

            case MotionEvent.ACTION_MOVE:
                touchType = MoonBridge.LI_TOUCH_EVENT_MOVE;
                break;

            case MotionEvent.ACTION_CANCEL:
                // ACTION_CANCEL applies to *all* pointers in the gesture, so it maps to CANCEL_ALL
                // rather than CANCEL. For a single pointer cancellation, that's indicated via
                // FLAG_CANCELED on a ACTION_POINTER_UP.
                // https://developer.android.com/develop/ui/views/touch-and-input/gestures/multi
                touchType = MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL;
                break;

            case MotionEvent.ACTION_BUTTON_PRESS:
                if (event.getActionButton() == MotionEvent.BUTTON_PRIMARY) {
                    context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    return !prefConfig.gamepadTouchpadAsMouse; // Report as unhandled event to trigger mouse handling
                }
                return false;

            case MotionEvent.ACTION_BUTTON_RELEASE:
                if (event.getActionButton() == MotionEvent.BUTTON_PRIMARY) {
                    context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    return !prefConfig.gamepadTouchpadAsMouse; // Report as unhandled event to trigger mouse handling
                }
                return false;

            default:
                return false;
        }

        // Bail if the user wants gamepad touchpads to control the mouse
        //
        // NB: We do this after processing ACTION_BUTTON_PRESS and ACTION_BUTTON_RELEASE
        // because we want to still send the touchpad button via the gamepad even when
        // configured to use the touchpad for mouse control.
        if (prefConfig.gamepadTouchpadAsMouse) {
            return false;
        }

        // If we don't have X and Y ranges, we can't process this event
        if (context.touchpadXRange == null || context.touchpadYRange == null) {
            return false;
        }

        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            // Move events may impact all active pointers
            for (int i = 0; i < event.getPointerCount(); i++) {
                if (!sendTouchpadEventForPointer(context, event, touchType, i)) {
                    // Controller touch events are not supported by the host
                    return false;
                }
            }
            return true;
        }
        else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            // Cancel impacts all active pointers
            return conn.sendControllerTouchEvent((byte)context.controllerNumber, MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL,
                    0, 0, 0, 0) != MoonBridge.LI_ERR_UNSUPPORTED;
        }
        else {
            // Down and Up events impact the action index pointer
            return sendTouchpadEventForPointer(context, event, touchType, event.getActionIndex());
        }
    }

    /**
     * Handles a joystick motion event: sticks, triggers and hat axes, after deadzone and
     * calibration correction.
     *
     * @return true if the event came from a controller and was consumed
     */
    public boolean handleMotionEvent(MotionEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        float lsX = 0, lsY = 0, rsX = 0, rsY = 0, rt = 0, lt = 0, hatX = 0, hatY = 0;

        if (context.isKeyboard) {
            return true;
        }

        // Android sends this when another window takes the input, the stream menu for one. It holds
        // the last position, not the rest position, so read as an ordinary event it kept the game
        // running with the stick that was held when the menu opened.
        if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            context.releaseAxes();
            sendControllerInputPacket(context);
            return true;
        }

        // We purposefully ignore the historical values in the motion event as it makes
        // the controller feel sluggish for some users.

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            lsX = event.getAxisValue(context.leftStickXAxis);
            lsY = event.getAxisValue(context.leftStickYAxis);
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            rsX = event.getAxisValue(context.rightStickXAxis);
            rsY = event.getAxisValue(context.rightStickYAxis);
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            lt = event.getAxisValue(context.leftTriggerAxis);
            rt = event.getAxisValue(context.rightTriggerAxis);
        }

        if (context.hatXAxis != -1 && context.hatYAxis != -1) {
            hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        }

        handleAxisSet(context, lsX, lsY, rsX, rsY, lt, rt, hatX, hatY);

        return true;
    }

    /** @return true if the device exposes two independently amplitude-controlled motors */
    @TargetApi(31)
    private boolean hasDualAmplitudeControlledRumbleVibrators(VibratorManager vm) {
        int[] vibratorIds = vm.getVibratorIds();

        // There must be exactly 2 vibrators on this device
        if (vibratorIds.length != 2) {
            return false;
        }

        // Both vibrators must have amplitude control
        for (int vid : vibratorIds) {
            if (!vm.getVibrator(vid).hasAmplitudeControl()) {
                return false;
            }
        }

        return true;
    }

    // This must only be called if hasDualAmplitudeControlledRumbleVibrators() is true!
    /** Drives the two motors separately, which reproduces the host's rumble most faithfully. */
    @TargetApi(31)
    private void rumbleDualVibrators(VibratorManager vm, short lowFreqMotor, short highFreqMotor) {
        // Normalize motor values to 0-255 amplitudes for VibrationManager
        highFreqMotor = (short)((highFreqMotor >> 8) & 0xFF);
        lowFreqMotor = (short)((lowFreqMotor >> 8) & 0xFF);

        // If they're both zero, we can just call cancel().
        if (lowFreqMotor == 0 && highFreqMotor == 0) {
            vm.cancel();
            return;
        }

        // There's no documentation that states that vibrators for FF_RUMBLE input devices will
        // always be enumerated in this order, but it seems consistent between Xbox Series X (USB),
        // PS3 (USB), and PS4 (USB+BT) controllers on Android 12 Beta 3.
        int[] vibratorIds = vm.getVibratorIds();
        int[] vibratorAmplitudes = new int[] { highFreqMotor, lowFreqMotor };

        CombinedVibration.ParallelCombination combo = CombinedVibration.startParallel();

        for (int i = 0; i < vibratorIds.length; i++) {
            // It's illegal to create a VibrationEffect with an amplitude of 0.
            // Simply excluding that vibrator from our ParallelCombination will turn it off.
            if (vibratorAmplitudes[i] != 0) {
                combo.addVibrator(vibratorIds[i], VibrationEffect.createOneShot(60000, vibratorAmplitudes[i]));
            }
        }

        VibrationAttributes.Builder vibrationAttributes = new VibrationAttributes.Builder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrationAttributes.setUsage(VibrationAttributes.USAGE_MEDIA);
        }

        vm.vibrate(combo.combine(), vibrationAttributes.build());
    }

    /** @return true if the device also exposes the two trigger motors */
    @TargetApi(31)
    private boolean hasQuadAmplitudeControlledRumbleVibrators(VibratorManager vm) {
        int[] vibratorIds = vm.getVibratorIds();

        // There must be exactly 4 vibrators on this device
        if (vibratorIds.length != 4) {
            return false;
        }

        // All vibrators must have amplitude control
        for (int vid : vibratorIds) {
            if (!vm.getVibrator(vid).hasAmplitudeControl()) {
                return false;
            }
        }

        return true;
    }

    // This must only be called if hasQuadAmplitudeControlledRumbleVibrators() is true!
    /** Drives all four motors, including the trigger motors on controllers that have them. */
    @TargetApi(31)
    private void rumbleQuadVibrators(VibratorManager vm, short lowFreqMotor, short highFreqMotor, short leftTrigger, short rightTrigger) {
        // Normalize motor values to 0-255 amplitudes for VibrationManager
        highFreqMotor = (short)((highFreqMotor >> 8) & 0xFF);
        lowFreqMotor = (short)((lowFreqMotor >> 8) & 0xFF);
        leftTrigger = (short)((leftTrigger >> 8) & 0xFF);
        rightTrigger = (short)((rightTrigger >> 8) & 0xFF);

        // If they're all zero, we can just call cancel().
        if (lowFreqMotor == 0 && highFreqMotor == 0 && leftTrigger == 0 && rightTrigger == 0) {
            vm.cancel();
            return;
        }

        // This is a guess based upon the behavior of FF_RUMBLE, but untested due to lack of Linux
        // support for trigger rumble!
        int[] vibratorIds = vm.getVibratorIds();
        int[] vibratorAmplitudes = new int[] { highFreqMotor, lowFreqMotor, leftTrigger, rightTrigger };

        CombinedVibration.ParallelCombination combo = CombinedVibration.startParallel();

        for (int i = 0; i < vibratorIds.length; i++) {
            // It's illegal to create a VibrationEffect with an amplitude of 0.
            // Simply excluding that vibrator from our ParallelCombination will turn it off.
            if (vibratorAmplitudes[i] != 0) {
                combo.addVibrator(vibratorIds[i], VibrationEffect.createOneShot(60000, vibratorAmplitudes[i]));
            }
        }

        VibrationAttributes.Builder vibrationAttributes = new VibrationAttributes.Builder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrationAttributes.setUsage(VibrationAttributes.USAGE_MEDIA);
        }

        vm.vibrate(combo.combine(), vibrationAttributes.build());
    }

    /**
     * Fallback for devices with one motor: the two amplitudes are combined into a single
     * intensity, weighted so the heavy motor dominates the way it would on real hardware.
     */
    private void rumbleSingleVibrator(Vibrator vibrator, short lowFreqMotor, short highFreqMotor) {
        // Since we can only use a single amplitude value, compute the desired amplitude
        // by taking 80% of the big motor and 33% of the small motor, then capping to 255.
        // NB: This value is now 0-255 as required by VibrationEffect.
        short lowFreqMotorMSB = (short)((lowFreqMotor >> 8) & 0xFF);
        short highFreqMotorMSB = (short)((highFreqMotor >> 8) & 0xFF);
        int simulatedAmplitude = Math.min(255, (int)((lowFreqMotorMSB * 0.80) + (highFreqMotorMSB * 0.33)));

        if (simulatedAmplitude == 0) {
            // This case is easy - just cancel the current effect and get out.
            // NB: We cannot simply check lowFreqMotor == highFreqMotor == 0
            // because our simulatedAmplitude could be 0 even though our inputs
            // are not (ex: lowFreqMotor == 0 && highFreqMotor == 1).
            vibrator.cancel();
            return;
        }

        // Attempt to use amplitude-based control if we're on Oreo and the device
        // supports amplitude-based vibration control.
        if (vibrator.hasAmplitudeControl()) {
            VibrationEffect effect = VibrationEffect.createOneShot(60000, simulatedAmplitude);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                VibrationAttributes vibrationAttributes = new VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_MEDIA)
                        .build();
                vibrator.vibrate(effect, vibrationAttributes);
            }
            else {
                AudioAttributes audioAttributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .build();
                vibrateBelowApi33(vibrator, effect, audioAttributes);
            }
            return;
        }

        // If we reach this point, we don't have amplitude controls available, so
        // we must emulate it by PWMing the vibration. Ick.
        long pwmPeriod = 20;
        long onTime = (long)((simulatedAmplitude / 255.0) * pwmPeriod);
        long offTime = pwmPeriod - onTime;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            VibrationAttributes vibrationAttributes = new VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_MEDIA)
                    .build();
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, onTime, offTime}, 0), vibrationAttributes);
        }
        else {
            AudioAttributes audioAttributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .build();
            vibrateBelowApi33(vibrator, new long[]{0, onTime, offTime}, 0, audioAttributes);
        }
    }

    /**
     * {@code InputDevice.getVibrator()}: every motor of the device as one {@code Vibrator}.
     *
     * <p>Deprecated in API 31 for {@code getVibratorManager()}, which the Shield (API 30) does not
     * have. The Homatics reaches this too, for a pad whose motors are not amplitude-controlled;
     * whether {@code getVibratorManager().getDefaultVibrator()} drives the same motors the same way
     * has not been checked on the box, and rumble feel is not something to change blind.
     */
    @SuppressWarnings("deprecation")
    private static Vibrator inputDeviceVibrator(InputDevice dev) {
        return dev.getVibrator();
    }

    /**
     * The one-shot rumble path below API 33, which is the Shield. The {@code VibrationAttributes}
     * overload that replaces it is API 33, so this {@code AudioAttributes} one, deprecated in 33,
     * is the only way to tag the vibration as game audio on API 30.
     */
    @SuppressWarnings("deprecation")
    private static void vibrateBelowApi33(Vibrator vibrator, VibrationEffect effect,
                                          AudioAttributes attributes) {
        vibrator.vibrate(effect, attributes);
    }

    /**
     * The repeating PWM pattern below API 33. This overload has been deprecated since API 26, and
     * the framework turns it into a waveform effect itself, with its own error handling around the
     * conversion. It is kept rather than rewritten so the Shield's rumble path stays exactly what
     * it was.
     */
    @SuppressWarnings("deprecation")
    private static void vibrateBelowApi33(Vibrator vibrator, long[] pattern, int repeat,
                                          AudioAttributes attributes) {
        vibrator.vibrate(pattern, repeat, attributes);
    }

    /**
     * Host rumble callback. Routed to the controller's own motors where possible, and to the
     * device's vibrator only if the user opted into that fallback.
     */
    public void handleRumble(short controllerNumber, short lowFreqMotor, short highFreqMotor) {
        boolean foundMatchingDevice = false;
        boolean vibrated = false;

        if (stopped) {
            return;
        }

        var inputDevices = inputDeviceContexts.snapshot();
        for (int i = 0; i < inputDevices.size(); i++) {
            InputDeviceContext deviceContext = inputDevices.valueAt(i);

            if (deviceContext.isController(controllerNumber)) {
                foundMatchingDevice = true;

                deviceContext.lowFreqMotor = lowFreqMotor;
                deviceContext.highFreqMotor = highFreqMotor;

                // Prefer the documented Android 12 rumble API which can handle dual vibrators on PS/Xbox controllers
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && deviceContext.vibratorManager != null) {
                    vibrated = true;
                    if (deviceContext.quadVibrators) {
                        rumbleQuadVibrators(deviceContext.vibratorManager,
                                deviceContext.lowFreqMotor, deviceContext.highFreqMotor,
                                deviceContext.leftTriggerMotor, deviceContext.rightTriggerMotor);
                    }
                    else {
                        rumbleDualVibrators(deviceContext.vibratorManager,
                                deviceContext.lowFreqMotor, deviceContext.highFreqMotor);
                    }
                }
                // On Shield devices, we can use their special API to rumble Shield controllers
                else if (sceManager.rumble(deviceContext.inputDevice, deviceContext.lowFreqMotor, deviceContext.highFreqMotor)) {
                    vibrated = true;
                }
                // If all else fails, we have to try the old Vibrator API
                else if (deviceContext.vibrator != null) {
                    vibrated = true;
                    rumbleSingleVibrator(deviceContext.vibrator, deviceContext.lowFreqMotor, deviceContext.highFreqMotor);
                }
            }
        }

        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            UsbDeviceContext deviceContext = usbDevices.valueAt(i);

            if (deviceContext.isController(controllerNumber)) {
                foundMatchingDevice = vibrated = true;
                deviceContext.device.rumble(lowFreqMotor, highFreqMotor);
            }
        }
    }

    /** Host trigger rumble callback, ignored by controllers without trigger motors. */
    public void handleRumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger) {
        if (stopped) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            var inputDevices = inputDeviceContexts.snapshot();
            for (int i = 0; i < inputDevices.size(); i++) {
                InputDeviceContext deviceContext = inputDevices.valueAt(i);

                if (deviceContext.isController(controllerNumber)) {
                    deviceContext.leftTriggerMotor = leftTrigger;
                    deviceContext.rightTriggerMotor = rightTrigger;

                    if (deviceContext.quadVibrators) {
                        rumbleQuadVibrators(deviceContext.vibratorManager,
                                deviceContext.lowFreqMotor, deviceContext.highFreqMotor,
                                deviceContext.leftTriggerMotor, deviceContext.rightTriggerMotor);
                    }
                }
            }
        }

        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            UsbDeviceContext deviceContext = usbDevices.valueAt(i);

            if (deviceContext.isController(controllerNumber)) {
                deviceContext.device.rumbleTriggers(leftTrigger, rightTrigger);
            }
        }
    }

    /** Builds the listener that forwards one gamepad sensor's samples to the host. */
    private SensorEventListener createSensorListener(final short controllerNumber, final byte motionType) {
        return new SensorEventListener() {
            private float[] lastValues = new float[3];

            @Override
            public void onSensorChanged(SensorEvent sensorEvent) {
                // Android will invoke our callback any time we get a new reading,
                // even if the values are the same as last time. Don't report a
                // duplicate set of values to save bandwidth.
                if (sensorEvent.values[0] == lastValues[0] &&
                        sensorEvent.values[1] == lastValues[1] &&
                        sensorEvent.values[2] == lastValues[2]) {
                    return;
                }
                else {
                    lastValues[0] = sensorEvent.values[0];
                    lastValues[1] = sensorEvent.values[1];
                    lastValues[2] = sensorEvent.values[2];
                }

                // Axes come straight from the gamepad, in the gamepad's own frame. The
                // swizzle that used to live here corrected for display rotation, and only
                // applied to the device's own IMU standing in for a pad without one.
                final int x = 0;
                final int y = 1;
                final int z = 2;
                final int xFactor = 1;
                final int yFactor = 1;
                final int zFactor = 1;

                if (motionType == MoonBridge.LI_MOTION_TYPE_GYRO) {
                    // Convert from rad/s to deg/s
                    conn.sendControllerMotionEvent((byte) controllerNumber,
                            motionType,
                            sensorEvent.values[x] * xFactor * 57.2957795f,
                            sensorEvent.values[y] * yFactor * 57.2957795f,
                            sensorEvent.values[z] * zFactor * 57.2957795f);
                }
                else {
                    // Pass m/s^2 directly without conversion
                    conn.sendControllerMotionEvent((byte) controllerNumber,
                            motionType,
                            sensorEvent.values[x] * xFactor,
                            sensorEvent.values[y] * yFactor,
                            sensorEvent.values[z] * zFactor);
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
    }

    /**
     * Host callback enabling or disabling a motion sensor.
     *
     * @param reportRateHz requested rate, or 0 to stop reporting
     */
    public void handleSetMotionEventState(final short controllerNumber, final byte motionType, short reportRateHz) {
        if (stopped) {
            return;
        }

        // Report rate is restricted to <= 200 Hz without the HIGH_SAMPLING_RATE_SENSORS permission
        reportRateHz = (short) Math.min(200, reportRateHz);

        var inputDevices = inputDeviceContexts.snapshot();
        for (int i = 0; i < inputDevices.size(); i++) {
            InputDeviceContext deviceContext = inputDevices.valueAt(i);

            if (deviceContext.isController(controllerNumber)) {
                // Store the desired report rate even if we don't have sensors. In some cases,
                // input devices can be reconfigured at runtime which results in a change where
                // sensors disappear and reappear. By storing the desired report rate, we can
                // reapply the desired motion sensor configuration after they reappear.
                switch (motionType) {
                    case MoonBridge.LI_MOTION_TYPE_ACCEL:
                        deviceContext.accelReportRateHz = reportRateHz;
                        break;
                    case MoonBridge.LI_MOTION_TYPE_GYRO:
                        deviceContext.gyroReportRateHz = reportRateHz;
                        break;
                }

                backgroundThreadHandler.removeCallbacks(deviceContext.enableSensorRunnable);

                SensorManager sm = deviceContext.sensorManager;
                if (sm == null) {
                    continue;
                }

                switch (motionType) {
                    case MoonBridge.LI_MOTION_TYPE_ACCEL:
                        if (deviceContext.accelListener != null) {
                            sm.unregisterListener(deviceContext.accelListener);
                            deviceContext.accelListener = null;
                        }

                        // Enable the accelerometer if requested
                        Sensor accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                        if (reportRateHz != 0 && accelSensor != null) {
                            deviceContext.accelListener = createSensorListener(controllerNumber, motionType);
                            // Delivered on the background thread, not the main looper: at the
                            // 200 Hz cap, gyro plus accelerometer is up to 400 callbacks a second,
                            // each a JNI send, and they were queued behind every controller, key
                            // and touch event on the UI thread. The listener's state is its own,
                            // and the native send takes its own lock.
                            sm.registerListener(deviceContext.accelListener, accelSensor, 1000000 / reportRateHz,
                                    backgroundThreadHandler);
                        }
                        break;
                    case MoonBridge.LI_MOTION_TYPE_GYRO:
                        if (deviceContext.gyroListener != null) {
                            sm.unregisterListener(deviceContext.gyroListener);
                            deviceContext.gyroListener = null;
                        }

                        // Enable the gyroscope if requested
                        Sensor gyroSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
                        if (reportRateHz != 0 && gyroSensor != null) {
                            deviceContext.gyroListener = createSensorListener(controllerNumber, motionType);
                            // Background thread for the same reason as the accelerometer above
                            sm.registerListener(deviceContext.gyroListener, gyroSensor, 1000000 / reportRateHz,
                                    backgroundThreadHandler);
                        }
                        break;
                }
                break;
            }
        }

        // USB-driven pads have no SensorManager to register with - their driver parses motion out
        // of every input report it reads and pushes it unconditionally - so recording what the
        // host asked for is the only gate available. reportControllerMotion() applies it.
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            UsbDeviceContext deviceContext = usbDevices.valueAt(i);

            if (deviceContext.isController(controllerNumber)) {
                switch (motionType) {
                    case MoonBridge.LI_MOTION_TYPE_ACCEL -> deviceContext.accelReportRateHz = reportRateHz;
                    case MoonBridge.LI_MOTION_TYPE_GYRO -> deviceContext.gyroReportRateHz = reportRateHz;
                }
            }
        }
    }

    /**
     * Host callback setting the controller's light bar colour, where the controller has one.
     *
     * <p>This arrives on moonlight-common-c's control thread, with no Handler hop in front of it.
     * Every call the platform lights API needs — {@code getLightsManager()}, {@code openSession()}
     * and {@code requestLights()} — is a binder transaction into system_server, and running three
     * of them inline here blocked the control thread for as long as system_server cared to take.
     * The work is posted to the background thread instead.
     *
     * <p>A pending update is dropped rather than queued behind the new one. A game fading the light
     * bar sends these faster than the transactions complete, and only the newest colour is worth
     * applying — queueing them would build an unbounded backlog of stale colours.
     */
    public void handleSetControllerLED(short controllerNumber, byte r, byte g, byte b) {
        if (stopped) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            var inputDevices = inputDeviceContexts.snapshot();
            for (int i = 0; i < inputDevices.size(); i++) {
                InputDeviceContext deviceContext = inputDevices.valueAt(i);

                // Ignore input devices without an RGB LED
                if (deviceContext.isController(controllerNumber) && deviceContext.hasRgbLed) {
                    deviceContext.ledArgbValue = ControllerLedColor.toArgb(r, g, b);

                    backgroundThreadHandler.removeCallbacks(deviceContext.setLedStateRunnable);
                    backgroundThreadHandler.post(deviceContext.setLedStateRunnable);
                }
            }
        }
    }

    /**
     * Handles a controller button release, including resolving the button combinations that
     * emulate Select, the special button and the touchpad click.
     *
     * @return true if the event was consumed
     */
    public boolean handleButtonUp(KeyEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        int keyCode = resolveKeyCode(context, event);
        if (keyCode < 0) {
            return (keyCode == REMAP_CONSUME);
        }

        // Only a key that the switch below maps may wait. The others go on to the keyboard path, and
        // isGameControllerDevice() is true for every TV remote.
        if (ControllerButtonKeys.isMapped(keyCode, event.getScanCode(), context.hasPaddles)) {
            long now = SystemClock.uptimeMillis();
            makeRoom(context);
            if (context.taps.offerRelease(event, event.getDownTime(), event.getEventTime(), now)) {
                scheduleWaitingButtons(context);
                return true;
            }
        }

        return releaseButton(context, keyCode, event);
    }

    /** @return the key after this device's remapping, or one of the {@code REMAP_} constants */
    private int resolveKeyCode(InputDeviceContext context, KeyEvent event) {
        int keyCode = handleRemapping(context, event);
        return keyCode >= 0 && prefConfig.flipFaceButtons ? handleFlipFaceButtons(keyCode) : keyCode;
    }

    /** Has {@link #sendWaitingButtons} run when the first waiting event is due. */
    private void scheduleWaitingButtons(InputDeviceContext context) {
        mainThreadHandler.removeCallbacks(context.sendWaitingButtonsRunnable);
        mainThreadHandler.postAtTime(context.sendWaitingButtonsRunnable, context.taps.nextTime());
    }

    /** Sends the buttons whose time has come. See {@link TapQueue}. */
    private void sendWaitingButtons(InputDeviceContext context) {
        KeyEvent event;
        while (!stopped && (event = context.taps.poll(SystemClock.uptimeMillis())) != null) {
            sendWaitingButton(context, event);
        }
        if (!stopped && !context.taps.isEmpty()) {
            scheduleWaitingButtons(context);
        }
    }

    /** Sends everything that waits, whether or not it is time. */
    private void flushWaitingButtons(InputDeviceContext context) {
        KeyEvent event;
        while ((event = context.taps.pollEarly(SystemClock.uptimeMillis())) != null) {
            sendWaitingButton(context, event);
        }
    }

    private void makeRoom(InputDeviceContext context) {
        if (context.taps.isFull()) {
            flushWaitingButtons(context);
        }
    }

    private void sendWaitingButton(InputDeviceContext context, KeyEvent event) {
        int keyCode = resolveKeyCode(context, event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            pressButton(context, keyCode, event);
        }
        else {
            releaseButton(context, keyCode, event);
        }
    }

    /** @return true if the event was consumed */
    private boolean releaseButton(InputDeviceContext context, int keyCode, KeyEvent event) {
        switch (keyCode) {
        case KeyEvent.KEYCODE_BUTTON_MODE:
            context.inputMap &= ~ControllerPacket.SPECIAL_BUTTON_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_START:
        case KeyEvent.KEYCODE_MENU:
            // Sometimes we'll get a spurious key up event on controller disconnect.
            // Make sure it's real by checking that the key is actually down before taking
            // any action.
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) != 0 &&
                    event.getEventTime() - context.startDownTime > ControllerHandler.START_DOWN_TIME_MOUSE_MODE_MS &&
                    // The quit combo includes Start, and is not a request for the menu
                    !context.pendingExit && prefConfig.mouseEmulation) {
                gestures.showGameMenu(context);
            }
            context.inputMap &= ~ControllerPacket.PLAY_FLAG;
            break;
        case KeyEvent.KEYCODE_BACK:
        case KeyEvent.KEYCODE_BUTTON_SELECT:
            context.inputMap &= ~ControllerPacket.BACK_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_LEFT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_RIGHT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.UP_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.DOWN_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_UP_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG);
            break;
        case KeyEvent.KEYCODE_BUTTON_B:
            context.inputMap &= ~ControllerPacket.B_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_CENTER:
        case KeyEvent.KEYCODE_BUTTON_A:
            context.inputMap &= ~ControllerPacket.A_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_X:
            context.inputMap &= ~ControllerPacket.X_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_Y:
            context.inputMap &= ~ControllerPacket.Y_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L1:
            context.inputMap &= ~ControllerPacket.LB_FLAG;
            context.lastLbUpTime = event.getEventTime();
            break;
        case KeyEvent.KEYCODE_BUTTON_R1:
            context.inputMap &= ~ControllerPacket.RB_FLAG;
            context.lastRbUpTime = event.getEventTime();
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBL:
            context.inputMap &= ~ControllerPacket.LS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBR:
            context.inputMap &= ~ControllerPacket.RS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_MEDIA_RECORD: // Xbox Series X Share button
            context.inputMap &= ~ControllerPacket.MISC_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_1: // PS4/PS5 touchpad button (prior to 4.10)
            context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L2:
            if (context.leftTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.leftTrigger = 0;
            break;
        case KeyEvent.KEYCODE_BUTTON_R2:
            if (context.rightTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.rightTrigger = 0;
            break;
        case KeyEvent.KEYCODE_UNKNOWN:
            // Paddles aren't mapped in any of the Android key layout files,
            // so we need to handle the evdev key codes directly.
            if (context.hasPaddles) {
                switch (event.getScanCode()) {
                    case 0x2c4: // BTN_TRIGGER_HAPPY5
                        context.inputMap &= ~ControllerPacket.PADDLE1_FLAG;
                        break;
                    case 0x2c5: // BTN_TRIGGER_HAPPY6
                        context.inputMap &= ~ControllerPacket.PADDLE2_FLAG;
                        break;
                    case 0x2c6: // BTN_TRIGGER_HAPPY7
                        context.inputMap &= ~ControllerPacket.PADDLE3_FLAG;
                        break;
                    case 0x2c7: // BTN_TRIGGER_HAPPY8
                        context.inputMap &= ~ControllerPacket.PADDLE4_FLAG;
                        break;
                    default:
                        return false;
                }
            }
            else {
                return false;
            }
            break;
        default:
            return false;
        }

        // Check if we're emulating the select button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_SELECT) != 0)
        {
            // If either start or LB is up, select comes up too
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) == 0 ||
                (context.inputMap & ControllerPacket.LB_FLAG) == 0)
            {
                context.inputMap &= ~ControllerPacket.BACK_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_SELECT;
            }
        }

        // Check if we're emulating the special button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_SPECIAL) != 0)
        {
            // If either start or select and RB is up, the special button comes up too
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) == 0 ||
                ((context.inputMap & ControllerPacket.BACK_FLAG) == 0 &&
                 (context.inputMap & ControllerPacket.RB_FLAG) == 0))
            {
                context.inputMap &= ~ControllerPacket.SPECIAL_BUTTON_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_SPECIAL;
            }
        }

        // Check if we're emulating the touchpad button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_TOUCHPAD) != 0)
        {
            // If either select or LB is up, touchpad comes up too
            if ((context.inputMap & ControllerPacket.BACK_FLAG) == 0 ||
                    (context.inputMap & ControllerPacket.LB_FLAG) == 0)
            {
                context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_TOUCHPAD;
            }
        }

        sendControllerInputPacket(context);

        if (context.pendingExit && context.inputMap == 0) {
            // All buttons from the quit combo are lifted. Finish the activity now.
            activityContext.finish();
        }

        return true;
    }

    /**
     * Handles a controller button press, starting the timers for the combinations that open the
     * game menu or toggle mouse emulation mode.
     *
     * @return true if the event was consumed
     */
    public boolean handleButtonDown(KeyEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        int keyCode = resolveKeyCode(context, event);
        if (keyCode < 0) {
            return (keyCode == REMAP_CONSUME);
        }

        // Behind the release of a short tap, or the two would trade places
        if (ControllerButtonKeys.isMapped(keyCode, event.getScanCode(), context.hasPaddles)) {
            long now = SystemClock.uptimeMillis();
            makeRoom(context);
            if (context.taps.offerPress(event, now)) {
                return true;
            }
        }

        return pressButton(context, keyCode, event);
    }

    /** @return true if the event was consumed */
    private boolean pressButton(InputDeviceContext context, int keyCode, KeyEvent event) {
        switch (keyCode) {
        case KeyEvent.KEYCODE_BUTTON_MODE:
            context.hasMode = true;
            context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_START:
        case KeyEvent.KEYCODE_MENU:
            if (event.getRepeatCount() == 0) {
                context.startDownTime = event.getEventTime();
            }
            context.inputMap |= ControllerPacket.PLAY_FLAG;
            break;
        case KeyEvent.KEYCODE_BACK:
        case KeyEvent.KEYCODE_BUTTON_SELECT:
            context.hasSelect = true;
            context.inputMap |= ControllerPacket.BACK_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_LEFT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_RIGHT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_B:
            context.inputMap |= ControllerPacket.B_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_CENTER:
        case KeyEvent.KEYCODE_BUTTON_A:
            context.inputMap |= ControllerPacket.A_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_X:
            context.inputMap |= ControllerPacket.X_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_Y:
            context.inputMap |= ControllerPacket.Y_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L1:
            context.inputMap |= ControllerPacket.LB_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_R1:
            context.inputMap |= ControllerPacket.RB_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBL:
            context.inputMap |= ControllerPacket.LS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBR:
            context.inputMap |= ControllerPacket.RS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_MEDIA_RECORD: // Xbox Series X Share button
            context.inputMap |= ControllerPacket.MISC_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_1: // PS4/PS5 touchpad button (prior to 4.10)
            context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L2:
            if (context.leftTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.leftTrigger = (byte)0xFF;
            break;
        case KeyEvent.KEYCODE_BUTTON_R2:
            if (context.rightTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.rightTrigger = (byte)0xFF;
            break;
        case KeyEvent.KEYCODE_UNKNOWN:
            // Paddles aren't mapped in any of the Android key layout files,
            // so we need to handle the evdev key codes directly.
            if (context.hasPaddles) {
                switch (event.getScanCode()) {
                    case 0x2c4: // BTN_TRIGGER_HAPPY5
                        context.inputMap |= ControllerPacket.PADDLE1_FLAG;
                        break;
                    case 0x2c5: // BTN_TRIGGER_HAPPY6
                        context.inputMap |= ControllerPacket.PADDLE2_FLAG;
                        break;
                    case 0x2c6: // BTN_TRIGGER_HAPPY7
                        context.inputMap |= ControllerPacket.PADDLE3_FLAG;
                        break;
                    case 0x2c7: // BTN_TRIGGER_HAPPY8
                        context.inputMap |= ControllerPacket.PADDLE4_FLAG;
                        break;
                    default:
                        return false;
                }
            }
            else {
                return false;
            }
            break;
        default:
            return false;
        }

        // Start+Back+LB+RB is the quit combo
        if (context.inputMap == (ControllerPacket.BACK_FLAG | ControllerPacket.PLAY_FLAG |
                                 ControllerPacket.LB_FLAG | ControllerPacket.RB_FLAG)) {
            // Wait for the combo to lift and then finish the activity
            context.pendingExit = true;
        }

        // Start+LB acts like select for controllers with one button
        if (!context.hasSelect) {
            if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.LB_FLAG) ||
                    (context.inputMap == ControllerPacket.PLAY_FLAG &&
                            event.getEventTime() - context.lastLbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
            {
                context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.LB_FLAG);
                context.inputMap |= ControllerPacket.BACK_FLAG;

                context.emulatingButtonFlags |= ControllerHandler.EMULATING_SELECT;
            }
        }
        else if (context.needsClickpadEmulation) {
            // Select+LB acts like the clickpad when we're faking a PS4 controller for motion support
            if (context.inputMap == (ControllerPacket.BACK_FLAG | ControllerPacket.LB_FLAG) ||
                    (context.inputMap == ControllerPacket.BACK_FLAG &&
                            event.getEventTime() - context.lastLbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
            {
                context.inputMap &= ~(ControllerPacket.BACK_FLAG | ControllerPacket.LB_FLAG);
                context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;

                context.emulatingButtonFlags |= ControllerHandler.EMULATING_TOUCHPAD;
            }
        }

        // If there is a physical select button, we'll use Start+Select as the special button combo
        // otherwise we'll use Start+RB.
        if (!context.hasMode) {
            if (context.hasSelect) {
                if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.BACK_FLAG)) {
                    context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.BACK_FLAG);
                    context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;

                    context.emulatingButtonFlags |= ControllerHandler.EMULATING_SPECIAL;
                }
            }
            else {
                if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.RB_FLAG) ||
                        (context.inputMap == ControllerPacket.PLAY_FLAG &&
                                event.getEventTime() - context.lastRbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
                {
                    context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.RB_FLAG);
                    context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;

                    context.emulatingButtonFlags |= ControllerHandler.EMULATING_SPECIAL;
                }
            }
        }

        // We don't need to send repeat key down events, but the platform
        // sends us events that claim to be repeats but they're from different
        // devices, so we just send them all and deal with some duplicates.
        sendControllerInputPacket(context);
        return true;
    }

    /** {@inheritDoc} Input from a controller driven by our own USB drivers rather than by Android. */
    @Override
    public void reportControllerState(int controllerId, int buttonFlags,
                                      float leftStickX, float leftStickY,
                                      float rightStickX, float rightStickY,
                                      float leftTrigger, float rightTrigger) {
        UsbDeviceContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }

        // The lock keeps a report that is under way from reaching the host after the pad at rest that
        // the main thread sends as the menu opens. Nothing else waits for it.
        synchronized (context.menu) {
            // The drivers' Y axes point down, like Android's
            PadMenu.Step step = context.menu.onReport(buttonFlags, -leftStickY,
                    SystemClock.uptimeMillis(), prefConfig.mouseEmulation);
            if (step == PadMenu.Step.PLAY) {
                playUsbReport(context, buttonFlags, leftStickX, leftStickY,
                        rightStickX, rightStickY, leftTrigger, rightTrigger);
            }
            else if (step == PadMenu.Step.PLAY_AND_OPEN) {
                playUsbReport(context, buttonFlags, leftStickX, leftStickY,
                        rightStickX, rightStickY, leftTrigger, rightTrigger);
                mainThreadHandler.post(() -> {
                    if (!stopped) {
                        gestures.showGameMenu(context);
                    }
                });
            }
            else if (step != PadMenu.Step.IGNORE) {
                sendMenuKey(step);
            }
        }
    }

    private void sendMenuKey(PadMenu.Step step) {
        int keyCode = switch (step) {
            case UP -> KeyEvent.KEYCODE_DPAD_UP;
            case DOWN -> KeyEvent.KEYCODE_DPAD_DOWN;
            case SELECT -> KeyEvent.KEYCODE_BUTTON_A;
            default -> KeyEvent.KEYCODE_BUTTON_B;
        };
        mainThreadHandler.post(() -> gestures.pressGameMenuKey(keyCode));
    }

    /**
     * Call on the main thread when the stream menu opens. Pads that Android drives are let go by the
     * loss of the window's focus; see {@link #handleMotionEvent}. This does it for the others.
     */
    public void onGameMenuOpened() {
        gameMenuOpen = true;
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            UsbDeviceContext context = usbDevices.valueAt(i);
            synchronized (context.menu) {
                context.menu.onMenuOpened();
                if (context.assignedControllerNumber) {
                    playUsbReport(context, 0, 0, 0, 0, 0, 0, 0);
                }
            }
        }
    }

    /** Call on the main thread when the stream menu has closed. */
    public void onGameMenuClosed() {
        gameMenuOpen = false;
        var usbDevices = usbDeviceContexts.snapshot();
        for (int i = 0; i < usbDevices.size(); i++) {
            synchronized (usbDevices.valueAt(i).menu) {
                usbDevices.valueAt(i).menu.onMenuClosed();
            }
        }
    }

    /** Sends one report of a USB-driven pad to the host. */
    private void playUsbReport(UsbDeviceContext context, int buttonFlags,
                               float leftStickX, float leftStickY,
                               float rightStickX, float rightStickY,
                               float leftTrigger, float rightTrigger) {
        Vector2d leftStickVector = populateCachedVector(context, leftStickX, leftStickY);

        handleDeadZone(leftStickVector, context.leftStickDeadzoneRadius);

        context.leftStickX = (short) (leftStickVector.getX() * 0x7FFE);
        context.leftStickY = (short) (-leftStickVector.getY() * 0x7FFE);

        Vector2d rightStickVector = populateCachedVector(context, rightStickX, rightStickY);

        handleDeadZone(rightStickVector, context.rightStickDeadzoneRadius);

        context.rightStickX = (short) (rightStickVector.getX() * 0x7FFE);
        context.rightStickY = (short) (-rightStickVector.getY() * 0x7FFE);

        if (leftTrigger <= context.triggerDeadzone) {
            leftTrigger = 0;
        }
        if (rightTrigger <= context.triggerDeadzone) {
            rightTrigger = 0;
        }

        context.leftTrigger = (byte)(leftTrigger * 0xFF);
        context.rightTrigger = (byte)(rightTrigger * 0xFF);

        context.inputMap = buttonFlags;

        // Only this pad's own values are compared. sendControllerInputPacket() merges every device that
        // shares the controller number, but a change on another one is sent by that one's own event.
        // While the host does not know the pad yet, every report is another try at its arrival.
        if (context.reports.isRepeat(buttonFlags, context.leftStickX, context.leftStickY,
                context.rightStickX, context.rightStickY, context.leftTrigger, context.rightTrigger) &&
                context.numberingDone) {
            return;
        }

        sendControllerInputPacket(context);
    }

    /** {@inheritDoc} Motion samples from a controller driven by our own USB drivers. */
    @Override
    public void reportControllerMotion(int controllerId, byte motionType, float motionX, float motionY, float motionZ) {
        if (stopped) {
            return;
        }

        GenericControllerContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }

        // Drop samples for a sensor the host has not enabled. The Android sensor path gets this
        // for free - it never registers a SensorEventListener until the host asks - but a USB
        // driver parses motion out of every input report and calls this regardless. Without the
        // gate a Switch Pro Controller reading at ~120 Hz sends 240 motion events a second for
        // the whole session whether or not anything on the host wants them, and each one is a
        // JNI call that moonlight-common-c then discards.
        short requestedRateHz = motionType == MoonBridge.LI_MOTION_TYPE_GYRO
                ? context.gyroReportRateHz : context.accelReportRateHz;
        if (requestedRateHz == 0) {
            return;
        }

        conn.sendControllerMotionEvent((byte) context.controllerNumber, motionType, motionX, motionY, motionZ);
    }

    /**
     * {@inheritDoc} Battery state from a controller driven by our own USB drivers.
     *
     * <p>Held back until the host knows the pad. A USB pad is numbered on its first input report,
     * and a GIP pad's first status packet usually arrives before that, so this used to reach the
     * host as player 0 whatever slot the pad went on to take. And a pad numbered before the stream
     * is up has its arrival retried until the host can take it, during which a battery event fails
     * just as the arrival does, and since the driver reports only changes, the host then heard
     * nothing until the level next moved. The reading is cached on the context instead, and
     * {@link UsbDeviceContext#sendControllerArrival} sends it once the arrival has gone out, as
     * {@code InputDeviceContext} starts its battery monitor there. Anything after that goes
     * straight through to the host and the menu's label.
     */
    @Override
    public void reportControllerBattery(int controllerId, byte batteryState, byte batteryPercentage) {
        if (stopped) {
            return;
        }

        UsbDeviceContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }

        // The lock, so that an arrival on another thread either sends this reading or is over by now
        synchronized (numberingLock) {
            context.batteryState = batteryState;
            context.batteryPercentage = batteryPercentage;
            context.hasBatteryReading = true;

            if (ArrivalRetry.hostKnows(context.assignedControllerNumber, context.arrivalPending)) {
                publishBattery(context, batteryState, batteryPercentage);
            }
        }
    }

    /** {@inheritDoc} Releases the context and player number for a USB controller that went away. */
    @Override
    public void deviceRemoved(AbstractController controller) {
        UsbDeviceContext context = usbDeviceContexts.get(controller.getControllerId());
        if (context != null) {
            LimeLog.info("Removed controller: "+controller.getControllerId());
            releaseControllerNumber(context);
            context.destroy();
            usbDeviceContexts.remove(controller.getControllerId());
        }
    }

    /** {@inheritDoc} Builds a context for a newly claimed USB controller. */
    @Override
    public void deviceAdded(AbstractController controller) {
        // The service reports every pad it has to a new listener, and each pad reports itself once it
        // is ready. A second context would take a second player number.
        if (stopped || usbDeviceContexts.get(controller.getControllerId()) != null) {
            return;
        }

        UsbDeviceContext context = createUsbDeviceContextForDevice(controller);
        usbDeviceContexts.put(controller.getControllerId(), context);
        // Only now that onGameMenuClosed() can find it. If the menu closed in between, nothing would
        // tell this pad.
        synchronized (context.menu) {
            if (gameMenuOpen) {
                context.menu.onMenuOpened();
            }
        }
        scheduleAnnouncement();
    }

    /**
     * State shared by both kinds of controller: identity, calibration, the current input state,
     * and the mouse emulation loop.
     *
     * <p>One instance lives per physical controller for as long as it is attached. State persists
     * between events because host packets carry the complete controller state, not deltas.
     */
    abstract class GenericControllerContext implements GameInputDevice {
        public int id;
        public boolean external;

        // Scratch vector for this controller's stick processing, reused rather than allocated
        // because it is touched on every axis event. One per context rather than one per
        // ControllerHandler because the two callers of populateCachedVector() run on different
        // threads: handleAxisSet() on the main thread for Android-enumerated pads, and
        // reportControllerState() on the reader thread of whichever USB driver owns the device -
        // UsbDriverService forwards straight through with no Handler hop. A single shared vector
        // let two pads interleave writes to the same x/y/magnitude fields, so one pad's deadzone
        // maths could be applied to the other's stick values. A context belongs to exactly one
        // device, and therefore to one thread, but for the stream menu: it plays reports of USB
        // pads on the main thread, under the lock that their own thread takes for each report.
        public final Vector2d stickVector = new Vector2d();

        public int vendorId;
        public int productId;

        public float leftStickDeadzoneRadius;
        public float rightStickDeadzoneRadius;
        public float triggerDeadzone;

        // Written under numberingLock. Volatile because the host's callbacks and the packets of
        // other pads read them without it.
        public volatile boolean assignedControllerNumber;
        public boolean reservedControllerNumber;
        /** Assigned, but the host has not been sent the arrival yet; see reportControllerArrival() */
        public boolean arrivalPending;
        /** Numbered and known to the host, or gone. Nothing is left to do before a packet. */
        public volatile boolean numberingDone;
        public short controllerNumber;

        // Used for USB-driven pads only; see playUsbReport()
        final RepeatedReports reports = new RepeatedReports();

        public int inputMap = 0;
        public byte leftTrigger = 0x00;
        public byte rightTrigger = 0x00;
        public short rightStickX = 0x0000;
        public short rightStickY = 0x0000;
        public short leftStickX = 0x0000;
        public short leftStickY = 0x0000;

        // What the host has asked this controller to report, or 0 for "not wanted". Kept here
        // rather than on InputDeviceContext because both controller kinds need it: the Android
        // sensor path uses it to reapply a configuration after sensors disappear and reappear,
        // and the USB path uses it as the only gate it has - see reportControllerMotion().
        //
        // Volatile because all three participants are different threads. The host callback
        // arrives on moonlight-common-c's control thread (MoonBridge -> Game ->
        // handleSetMotionEventState, no Handler hop), enableSensorRunnable reads it on the
        // background thread, and the USB drivers read it on their own reader threads.
        public volatile short gyroReportRateHz;
        public volatile short accelReportRateHz;

        // Switched on the main thread, read on the pad's
        public volatile boolean mouseEmulationActive;
        public int mouseEmulationLastInputMap;
        private final StickMouse leftStickMouse = new StickMouse();
        private final StickMouse rightStickMouse = new StickMouse();
        private long mouseEmulationStepTime;

        public final Runnable mouseEmulationRunnable = new Runnable() {
            @Override
            public void run() {
                if (!mouseEmulationActive || stopped) {
                    return;
                }

                long now = SystemClock.uptimeMillis();
                long elapsedMs = now - mouseEmulationStepTime;
                mouseEmulationStepTime = now;

                // Send mouse events from analog sticks
                if (leftStickMouse.step(leftStickX, leftStickY, elapsedMs)) {
                    sendEmulatedMouse(leftStickMouse, prefConfig.analogStickForScrolling ==
                            PreferenceConfiguration.AnalogStickForScrolling.LEFT);
                }
                if (rightStickMouse.step(rightStickX, rightStickY, elapsedMs)) {
                    sendEmulatedMouse(rightStickMouse, prefConfig.analogStickForScrolling ==
                            PreferenceConfiguration.AnalogStickForScrolling.RIGHT);
                }

                // Requeue the callback
                mainThreadHandler.postDelayed(this, MOUSE_EMULATION_PERIOD_MS);
            }
        };

        private void sendEmulatedMouse(StickMouse mouse, boolean scroll) {
            if (scroll) {
                conn.sendMouseHighResScroll(mouse.getY());
                conn.sendMouseHighResHScroll(mouse.getX());
            }
            else {
                conn.sendMouseMove(mouse.getX(), (short) -mouse.getY());
            }
        }

        @Override
        public List<GameMenu.MenuOption> getGameMenuOptions() {
            List<GameMenu.MenuOption> options = new ArrayList<>();
            options.add(new GameMenu.MenuOption(activityContext.getString(mouseEmulationActive ?
                    R.string.game_menu_toggle_mouse_off : R.string.game_menu_toggle_mouse_on),
                    true, () -> {
                // The menu can be open while Android replaces the device, or while it is unplugged
                GenericControllerContext current = getCurrentContext();
                if (current != null) {
                    current.toggleMouseEmulation();
                }
            }));

            return options;
        }

        /** @return the context that stands for this device now, or null if the device is gone */
        abstract GenericControllerContext getCurrentContext();

        public void toggleMouseEmulation() {
            setMouseEmulation(!mouseEmulationActive);
            Toast.makeText(activityContext, "Mouse emulation is: " + (mouseEmulationActive ? "ON" : "OFF"), Toast.LENGTH_SHORT).show();
        }

        private void setMouseEmulation(boolean active) {
            mainThreadHandler.removeCallbacks(mouseEmulationRunnable);
            mouseEmulationActive = active;
            // What the host has for this pad is now wrong: a held stick has to be let go, or is the
            // pad's again. After the switch, so that the report this asks for already sees it.
            reports.sendNext();

            if (active) {
                mouseEmulationStepTime = SystemClock.uptimeMillis();
                mainThreadHandler.postDelayed(mouseEmulationRunnable, MOUSE_EMULATION_PERIOD_MS);
            }
            else {
                // The buttons go back to being the pad's, so nothing would release these any more
                if ((mouseEmulationLastInputMap & ControllerPacket.A_FLAG) != 0) {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                }
                if ((mouseEmulationLastInputMap & ControllerPacket.B_FLAG) != 0) {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                }
                mouseEmulationLastInputMap = 0;
            }
        }

        /** Carries on where the context this one replaces was. That one is no longer a mouse. */
        protected void takeOverMouseEmulation(GenericControllerContext oldContext) {
            boolean active = oldContext.mouseEmulationActive;
            mouseEmulationLastInputMap = oldContext.mouseEmulationLastInputMap;
            oldContext.mouseEmulationLastInputMap = 0;
            oldContext.setMouseEmulation(false);
            if (active) {
                setMouseEmulation(true);
            }
        }

        /**
         * @return true if the host's messages for this controller number are for this device. One that
         *         has sent nothing yet has no number, and the 0 in the field is not player 1's.
         */
        public boolean isController(short number) {
            return assignedControllerNumber && controllerNumber == number;
        }

        public void destroy() {
            setMouseEmulation(false);
        }

        /** @return true for a pad, false for a device that can only share a pad's number */
        public boolean hasSticks() {
            return true;
        }

        /** @return false if the host could not be told, so the arrival should be retried */
        public boolean sendControllerArrival() {
            return true;
        }
    }

    /**
     * Context for a controller Android reports as an {@link InputDevice}.
     *
     * <p>Carries everything the Android path needs and the USB path doesn't: axis ranges to
     * normalise against, the per-device quirk flags, button emulation state, and the platform
     * handles for that device's vibrator, sensors and lights.
     */
    class InputDeviceContext extends GenericControllerContext {
        public String name;
        public VibratorManager vibratorManager;
        public Vibrator vibrator;
        public boolean quadVibrators;
        public short lowFreqMotor, highFreqMotor;
        public short leftTriggerMotor, rightTriggerMotor;

        public SensorManager sensorManager;
        public SensorEventListener gyroListener;
        public SensorEventListener accelListener;

        public InputDevice inputDevice;

        public boolean hasRgbLed;

        // The colour the host last asked for. Written on moonlight-common-c's control thread by
        // handleSetControllerLED and read on the background thread by setLedStateRunnable, so it
        // needs the same volatile treatment as the motion report rates above.
        public volatile int ledArgbValue;

        // Opened and used only on the background thread, but destroy() and migrateContext() run on
        // the main thread and both touch it, so the background thread's write has to be visible
        // there - otherwise a session opened moments earlier reads back as null and is leaked
        // instead of closed.
        public volatile LightsManager.LightsSession lightsSession;

        // These are BatteryState values, not Moonlight values
        public int lastReportedBatteryStatus;
        public float lastReportedBatteryCapacity;

        public int leftStickXAxis = -1;
        public int leftStickYAxis = -1;

        public int rightStickXAxis = -1;
        public int rightStickYAxis = -1;

        public int leftTriggerAxis = -1;
        public int rightTriggerAxis = -1;
        public boolean triggersIdleNegative;
        public boolean leftTriggerAxisUsed, rightTriggerAxisUsed;

        public int hatXAxis = -1;
        public int hatYAxis = -1;
        public boolean hatXAxisUsed, hatYAxisUsed;

        InputDevice.MotionRange touchpadXRange;
        InputDevice.MotionRange touchpadYRange;
        InputDevice.MotionRange touchpadPressureRange;

        public boolean isNonStandardDualShock4;
        public boolean usesLinuxGamepadStandardFaceButtons;
        public boolean isNonStandardXboxBtController;
        public boolean isServal;
        public boolean backIsStart;
        public boolean modeIsSelect;
        public boolean searchIsMode;
        public boolean ignoreBack;
        public boolean hasJoystickAxes;
        /** Not a controller, but sends joystick events. Its keys go elsewhere; its axes are ignored. */
        public boolean isKeyboard;
        public boolean pendingExit;
        public boolean isDualShockStandaloneTouchpad;

        public int emulatingButtonFlags = 0;
        public boolean hasSelect;
        public boolean hasMode;
        public boolean hasPaddles;
        public boolean hasShare;
        public boolean needsClickpadEmulation;

        // Used for OUYA bumper state tracking since they force all buttons
        // up when the OUYA button goes down. We watch the last time we get
        // a bumper up and compare that to our maximum delay when we receive
        // a Start button press to see if we should activate one of our
        // emulated button combos.
        public long lastLbUpTime = 0;
        public long lastRbUpTime = 0;

        public long startDownTime = 0;

        // Whether batteryStateUpdateRunnable has been started
        public boolean batteryMonitored;

        // Button events that must not go out yet
        public final TapQueue<KeyEvent> taps = new TapQueue<>();
        public final Runnable sendWaitingButtonsRunnable = () -> sendWaitingButtons(this);

        public final Runnable batteryStateUpdateRunnable = new Runnable() {
            @Override
            public void run() {
                sendControllerBatteryPacket(InputDeviceContext.this);

                // Requeue the callback
                backgroundThreadHandler.postDelayed(this, BATTERY_RECHECK_INTERVAL_MS);
            }
        };

        public final Runnable enableSensorRunnable = new Runnable() {
            @Override
            public void run() {
                // Turn back on any sensors that should be reporting but are currently unregistered
                if (accelReportRateHz != 0 && accelListener == null) {
                    handleSetMotionEventState(controllerNumber, MoonBridge.LI_MOTION_TYPE_ACCEL, accelReportRateHz);
                }
                if (gyroReportRateHz != 0 && gyroListener == null) {
                    handleSetMotionEventState(controllerNumber, MoonBridge.LI_MOTION_TYPE_GYRO, gyroReportRateHz);
                }
            }
        };

        /**
         * Applies {@link #ledArgbValue} to the device's RGB lights, on the background thread.
         *
         * <p>The lights are re-enumerated on every run rather than trusted from the {@code
         * hasRgbLed} check done at enumeration. A device can be replaced underneath us with a
         * different set of lights, and opening a session for one that no longer has an
         * RGB-controllable light is what took the app down. Building the request first means the
         * session is only opened once there is something to put in it.
         *
         * <p>Re-enumerating narrows that race; it does not close it. The device can still go away
         * between the enumeration and the request, and every call here is a binder transaction that
         * system_server answers with a RuntimeException when it does. This runs on a Looper thread
         * of our own, where an uncaught exception kills the process, so a light bar - which is
         * cosmetic - could end the stream. Failures are therefore swallowed (upstream 51fc9c2b).
         * Only the first one per device is logged: a game fading the light bar sends updates
         * faster than a person can read, and a dead session fails every one of them.
         */
        public final Runnable setLedStateRunnable = new Runnable() {
            @TargetApi(31)
            @Override
            public void run() {
                try {
                    LightState lightState = new LightState.Builder().setColor(ledArgbValue).build();

                    // Set the RGB value for each RGB-controllable LED on the device
                    boolean hasRgbLight = false;
                    LightsRequest.Builder lightsRequestBuilder = new LightsRequest.Builder();
                    for (Light light : inputDevice.getLightsManager().getLights()) {
                        if (light.hasRgbControl()) {
                            lightsRequestBuilder.addLight(light, lightState);
                            hasRgbLight = true;
                        }
                    }

                    if (!hasRgbLight) {
                        return;
                    }

                    // Create a new light session if one doesn't already exist
                    if (lightsSession == null) {
                        // Logged once per device rather than per colour change, so the log says whether
                        // the path is live on a box without spamming it while a game fades the light bar.
                        LimeLog.info("Opening LightsSession for controller: " + name);
                        lightsSession = inputDevice.getLightsManager().openSession();
                    }

                    lightsSession.requestLights(lightsRequestBuilder.build());
                } catch (RuntimeException e) {
                    if (!ledFailureLogged) {
                        ledFailureLogged = true;
                        LimeLog.warning("Failed to update LED for controller " + name + ": " + e);
                    }
                }
            }
        };

        // Whether setLedStateRunnable has already logged a failure for this device. Only touched
        // from the background thread that runs it, so it needs no synchronisation.
        private boolean ledFailureLogged;

        @Override
        public void destroy() {
            super.destroy();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && vibratorManager != null) {
                vibratorManager.cancel();
            }
            else if (vibrator != null) {
                vibrator.cancel();
            }

            mainThreadHandler.removeCallbacks(sendWaitingButtonsRunnable);
            backgroundThreadHandler.removeCallbacks(enableSensorRunnable);
            backgroundThreadHandler.removeCallbacks(setLedStateRunnable);

            if (gyroListener != null) {
                sensorManager.unregisterListener(gyroListener);
            }
            if (accelListener != null) {
                sensorManager.unregisterListener(accelListener);
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (lightsSession != null) {
                    // The session belongs to an input device that is usually already gone by the
                    // time we get here, in which case system_server has torn its end down and
                    // close() throws rather than no-opping. Nothing here can act on that, and
                    // letting it escape kills a teardown path that still has work left to do.
                    try {
                        lightsSession.close();
                    } catch (RuntimeException e) {
                        LimeLog.warning("Error closing LightsSession: " + e.getMessage());
                    }
                }
            }

            backgroundThreadHandler.removeCallbacks(batteryStateUpdateRunnable);
        }

        @Override
        public boolean sendControllerArrival() {
            byte type;
            switch (inputDevice.getVendorId()) {
                case 0x045e: // Microsoft
                    type = MoonBridge.LI_CTYPE_XBOX;
                    break;
                case 0x054c: // Sony
                    type = MoonBridge.LI_CTYPE_PS;
                    break;
                case 0x057e: // Nintendo
                    type = MoonBridge.LI_CTYPE_NINTENDO;
                    break;
                default:
                    // Consult SDL's controller type list to see if it knows
                    type = MoonBridge.guessControllerType(inputDevice.getVendorId(), inputDevice.getProductId());
                    break;
            }

            int supportedButtonFlags = 0;
            for (Map.Entry<Integer, Integer> entry : ANDROID_TO_LI_BUTTON_MAP.entrySet()) {
                if (inputDevice.hasKeys(entry.getKey())[0]) {
                    supportedButtonFlags |= entry.getValue();
                }
            }

            // Add non-standard button flags that may not be mapped in the Android kl file
            if (hasPaddles) {
                supportedButtonFlags |=
                        ControllerPacket.PADDLE1_FLAG |
                        ControllerPacket.PADDLE2_FLAG |
                        ControllerPacket.PADDLE3_FLAG |
                        ControllerPacket.PADDLE4_FLAG;
            }
            if (hasShare) {
                supportedButtonFlags |= ControllerPacket.MISC_FLAG;
            }

            if (getMotionRangeForJoystickAxis(inputDevice, MotionEvent.AXIS_HAT_X) != null) {
                supportedButtonFlags |= ControllerPacket.LEFT_FLAG | ControllerPacket.RIGHT_FLAG;
            }
            if (getMotionRangeForJoystickAxis(inputDevice, MotionEvent.AXIS_HAT_Y) != null) {
                supportedButtonFlags |= ControllerPacket.UP_FLAG | ControllerPacket.DOWN_FLAG;
            }

            short capabilities = 0;

            // Most of the advanced InputDevice capabilities came in Android S
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (quadVibrators) {
                    capabilities |= MoonBridge.LI_CCAP_RUMBLE | MoonBridge.LI_CCAP_TRIGGER_RUMBLE;
                }
                else if (vibratorManager != null || vibrator != null) {
                    capabilities |= MoonBridge.LI_CCAP_RUMBLE;
                }

                // Calling InputDevice.getBatteryState() to see if a battery is present
                // performs a Binder transaction that can cause ANRs on some devices.
                // To avoid this, we will just claim we can report battery state for all
                // external gamepad devices on Android S. If it turns out that no battery
                // is actually present, we'll just report unknown battery state to the host.
                if (external) {
                    capabilities |= MoonBridge.LI_CCAP_BATTERY_STATE;
                }

                // hasRgbLed is only ever set behind an API 31 gate, so it stays false on the
                // Shield. On the Homatics, API 34 is where Light.hasRgbControl() first answers
                // honestly — before that it returned true unconditionally, because
                // LIGHT_CAPABILITY_RGB was defined as 0. Both target devices therefore sit on one
                // side or the other of that fix, and the PlayStation-pad guess it used to need is
                // no longer reachable.
                if (hasRgbLed) {
                    capabilities |= MoonBridge.LI_CCAP_RGB_LED;
                }
            }

            // Report analog triggers if we have at least one trigger axis
            if (leftTriggerAxis != -1 || rightTriggerAxis != -1) {
                capabilities |= MoonBridge.LI_CCAP_ANALOG_TRIGGERS;
            }

            // Report sensors if the input device has them or we're using built-in sensors for a built-in controller
            if (sensorManager != null && sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) {
                capabilities |= MoonBridge.LI_CCAP_ACCEL;
            }
            if (sensorManager != null && sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                capabilities |= MoonBridge.LI_CCAP_GYRO;
            }

            byte reportedType;
            if (type != MoonBridge.LI_CTYPE_PS && sensorManager != null) {
                // Override the detected controller type if we're emulating motion sensors on an Xbox controller
                Toast.makeText(activityContext, activityContext.getResources().getText(R.string.toast_controller_type_changed), Toast.LENGTH_LONG).show();
                reportedType = MoonBridge.LI_CTYPE_UNKNOWN;

                // Remember that we should enable the clickpad emulation combo (Select+LB) for this device
                needsClickpadEmulation = true;
            }
            else {
                // Report the true type to the host PC if we're not emulating motion sensors
                reportedType = type;
            }

            // We can perform basic rumble with any vibrator
            if (vibrator != null) {
                capabilities |= MoonBridge.LI_CCAP_RUMBLE;
            }

            // Shield controllers use special APIs for rumble and battery state
            if (sceManager.isRecognizedDevice(inputDevice)) {
                capabilities |= MoonBridge.LI_CCAP_RUMBLE | MoonBridge.LI_CCAP_BATTERY_STATE;
            }

            if ((inputDevice.getSources() & InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) {
                capabilities |= MoonBridge.LI_CCAP_TOUCHPAD;

                // Use the platform API or internal heuristics to determine if this has a clickpad
                if (hasButtonUnderTouchpad(inputDevice, type)) {
                    supportedButtonFlags |= ControllerPacket.TOUCHPAD_FLAG;
                }
            }

            if (conn.sendControllerArrivalEvent((byte)controllerNumber, getActiveControllerMask(),
                    reportedType, supportedButtonFlags, capabilities) != 0) {
                return false;
            }

            // After reporting arrival to the host, send initial battery state and begin monitoring.
            // Not before: a battery event the host cannot take yet would be recorded as reported.
            batteryMonitored = true;
            backgroundThreadHandler.post(batteryStateUpdateRunnable);
            return true;
        }

        @Override
        public boolean hasSticks() {
            return hasJoystickAxes;
        }

        @Override
        GenericControllerContext getCurrentContext() {
            return this == defaultContext ? this : inputDeviceContexts.get(id);
        }

        /** Puts everything the axes control in its rest position. Keys release themselves. */
        public void releaseAxes() {
            leftStickX = leftStickY = rightStickX = rightStickY = 0;
            if (leftTriggerAxisUsed) {
                leftTrigger = 0;
            }
            if (rightTriggerAxisUsed) {
                rightTrigger = 0;
            }
            inputMap = AxisState.applyHat(inputMap, 0, hatXAxisUsed,
                    ControllerPacket.LEFT_FLAG, ControllerPacket.RIGHT_FLAG);
            inputMap = AxisState.applyHat(inputMap, 0, hatYAxisUsed,
                    ControllerPacket.UP_FLAG, ControllerPacket.DOWN_FLAG);
        }

        public void migrateContext(InputDeviceContext oldContext) {
            flushWaitingButtons(oldContext);

            // What is held and which combination is in progress. Without this, a change while a
            // button was down released it on the host, and its key up was then taken for a second one.
            this.inputMap = oldContext.inputMap;
            this.leftTrigger = oldContext.leftTrigger;
            this.rightTrigger = oldContext.rightTrigger;
            this.leftStickX = oldContext.leftStickX;
            this.leftStickY = oldContext.leftStickY;
            this.rightStickX = oldContext.rightStickX;
            this.rightStickY = oldContext.rightStickY;
            this.leftTriggerAxisUsed = oldContext.leftTriggerAxisUsed;
            this.rightTriggerAxisUsed = oldContext.rightTriggerAxisUsed;
            this.hatXAxisUsed = oldContext.hatXAxisUsed;
            this.hatYAxisUsed = oldContext.hatYAxisUsed;
            this.emulatingButtonFlags = oldContext.emulatingButtonFlags;
            this.pendingExit = oldContext.pendingExit;
            this.startDownTime = oldContext.startDownTime;
            this.lastLbUpTime = oldContext.lastLbUpTime;
            this.lastRbUpTime = oldContext.lastRbUpTime;
            // A press shows a button that hasKeys() did not report
            this.hasSelect |= oldContext.hasSelect;
            this.hasMode |= oldContext.hasMode;

            takeOverMouseEmulation(oldContext);

            // Take ownership of the sensor and light sessions
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                this.lightsSession = oldContext.lightsSession;
                oldContext.lightsSession = null;
            }
            this.ledArgbValue = oldContext.ledArgbValue;
            this.gyroReportRateHz = oldContext.gyroReportRateHz;
            this.accelReportRateHz = oldContext.accelReportRateHz;

            // Don't release the controller number, because we will carry it over if it is present.
            // We also want to make sure the change is invisible to the host PC to avoid an add/remove
            // cycle for the gamepad which may break some games.
            oldContext.destroy();

            // Copy over existing controller number state
            this.assignedControllerNumber = oldContext.assignedControllerNumber;
            this.reservedControllerNumber = oldContext.reservedControllerNumber;
            this.arrivalPending = oldContext.arrivalPending;
            this.numberingDone = oldContext.numberingDone;
            this.controllerNumber = oldContext.controllerNumber;

            // Copy state initialized in sendControllerArrival()
            this.needsClickpadEmulation = oldContext.needsClickpadEmulation;

            // Re-enable sensors on the new context
            enableSensors();

            // Reapply the last colour the host asked for. The device was replaced underneath the
            // host, which does not know to send it again, and any update still pending on the old
            // context was dropped by its destroy() - so without this the light bar keeps whatever
            // the firmware defaults to for the rest of the session. A non-null session is the
            // record that a colour was applied at all; ledArgbValue alone cannot say, since the
            // host is free to ask for black.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lightsSession != null) {
                backgroundThreadHandler.post(setLedStateRunnable);
            }

            // Refresh battery state and start the battery state polling again. Only if it was polled:
            // a device the host has no arrival for, such as a TV remote, would report as player 1.
            this.batteryMonitored = oldContext.batteryMonitored;
            if (batteryMonitored) {
                backgroundThreadHandler.post(batteryStateUpdateRunnable);
            }
        }

        public void disableSensors() {
            // Stop any pending enablement
            backgroundThreadHandler.removeCallbacks(enableSensorRunnable);

            // Unregister all sensor listeners
            if (gyroListener != null) {
                sensorManager.unregisterListener(gyroListener);
                gyroListener = null;

                // Send a gyro event to ensure the virtual controller is stationary
                conn.sendControllerMotionEvent((byte) controllerNumber, MoonBridge.LI_MOTION_TYPE_GYRO, 0.f, 0.f, 0.f);
            }
            if (accelListener != null) {
                sensorManager.unregisterListener(accelListener);
                accelListener = null;

                // We leave the acceleration as-is to preserve the attitude of the controller
            }
        }

        public void enableSensors() {
            // We allow 1 second for the input device to settle before re-enabling sensors.
            // Pointer capture can cause the input device to change, which can cause
            // InputDeviceSensorManager to crash due to missing null checks on the InputDevice.
            backgroundThreadHandler.postDelayed(enableSensorRunnable, 1000);
        }
    }

    /**
     * Context for a controller driven by this app's own USB drivers.
     *
     * <p>Much thinner than {@link InputDeviceContext}: the driver already reports calibrated,
     * correctly mapped state, so there is nothing to normalise or correct here.
     */
    class UsbDeviceContext extends GenericControllerContext {
        public AbstractController device;

        /** Also the lock for this pad's reports; see reportControllerState() */
        public final PadMenu menu = new PadMenu();

        // The last battery the driver reported, in Moonlight's units, kept until the host knows the
        // pad. Written by reportControllerBattery and read by sendControllerArrival, both under
        // numberingLock.
        public byte batteryState;
        public byte batteryPercentage;
        public boolean hasBatteryReading;

        @Override
        GenericControllerContext getCurrentContext() {
            return usbDeviceContexts.get(id);
        }

        @Override
        public boolean sendControllerArrival() {
            if (conn.sendControllerArrivalEvent((byte)controllerNumber, getActiveControllerMask(),
                    device.getType(), device.getSupportedButtonFlags(), device.getCapabilities()) != 0) {
                return false;
            }

            // The battery the driver reported while the host could not take it yet. Sent after
            // the arrival rather than with the first report, so the host has the pad before its
            // battery; see reportControllerBattery.
            if (hasBatteryReading) {
                publishBattery(this, batteryState, batteryPercentage);
            }
            return true;
        }
    }
}
