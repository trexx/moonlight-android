package com.limelight.binding.input.driver;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.IBinder;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.widget.Toast;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.preferences.PreferenceConfiguration;

import com.limelight.binding.audio.PadAudioSink;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bound service that owns every USB controller this app drives itself.
 *
 * <p>It watches for USB attachments, decides which devices are worth claiming from Android's
 * input stack ({@link #shouldClaimDevice}), requests permission, constructs the matching
 * {@link AbstractController} and forwards its events to the bound client — normally {@code Game},
 * which passes them to {@code ControllerHandler}.
 *
 * <p>It exists as a service rather than living in the activity because claiming a USB device is
 * process-wide state: the permission grant, the claimed interfaces and the reader threads all
 * have to survive configuration changes and outlive any single activity instance.
 *
 * <p>Note that claiming is deliberately conservative. Taking a device Android already supports
 * would replace a working driver with ours for no gain, so most claims are conditional on the
 * kernel not handling the device — or on the user forcing it with the "bind all USB" preference.
 */
public class UsbDriverService extends Service implements UsbDriverListener {

    // Private action for the USB permission dialog result, delivered to our own receiver
    private static final String ACTION_USB_PERMISSION =
            "com.limelight.USB_PERMISSION";

    // How long Android gets to bring up its own driver before we decide about a device
    private static final int ATTACH_SETTLE_MS = 1000;

    private UsbManager usbManager;
    private PreferenceConfiguration prefConfig;
    // Set on the main thread, read by the drivers' threads
    private volatile boolean started;

    private final Handler mainThreadHandler = new Handler(Looper.getMainLooper());
    private final RetakeLimit retakeLimit = new RetakeLimit();

    private final UsbEventReceiver receiver = new UsbEventReceiver();
    private final UsbDriverBinder binder = new UsbDriverBinder();

    // The lists below change when a pad fails or is unplugged, which its own thread or the detach
    // thread reports, while the main thread claims pads and lists them for the menu.
    private final List<AbstractController> controllers = new CopyOnWriteArrayList<>();

    /*
     * Which USB devices we have already taken, by device name.
     *
     * handleUsbDeviceState() is reached from both the attach broadcast and the startup
     * enumeration, and nothing stopped the same device being claimed twice. A second claim builds
     * a second controller for one pad: it appears twice in the game menu, and the loser of the
     * race for the audio interface refuses audio while the winner accepts it.
     */
    private final Map<String, AbstractController> claimedDevices = new ConcurrentHashMap<>();

    /**
     * The same, for dongles.
     *
     * They are claimed on a branch that returns before {@link #claimedDevices} is written, so
     * without this a detached dongle cannot be found by the name the broadcast carries. Kept as a
     * parallel map rather than a different scheme, so the detach handler looks both up the same way.
     */
    private final Map<String, XboxWirelessDongle> claimedDongles = new ConcurrentHashMap<>();

    // Client callback, null when nothing is bound. Reports arrive on the drivers' threads while the
    // main thread clears it, so each use reads it once.
    private volatile UsbDriverListener listener;
    // Monotonic ID handed to each new controller; never reused within a process
    private int nextDeviceId;

    // Dongles are tracked separately: one dongle produces several controllers of its own, so it
    // isn't an AbstractController itself but still needs stopping when the service shuts down
    private final List<XboxWirelessDongle> xboxWirelessDongles = new CopyOnWriteArrayList<>();

    @Override
    public void reportControllerState(int controllerId, int buttonFlags, float leftStickX, float leftStickY,
                                      float rightStickX, float rightStickY, float leftTrigger, float rightTrigger) {
        // Call through to the client's listener
        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.reportControllerState(controllerId, buttonFlags, leftStickX, leftStickY, rightStickX, rightStickY, leftTrigger, rightTrigger);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void reportControllerMotion(int controllerId, byte motionType, float motionX, float motionY, float motionZ) {
        // Call through to the client's listener
        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.reportControllerMotion(controllerId, motionType, motionX, motionY, motionZ);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void reportControllerBattery(int controllerId, byte batteryState, byte batteryPercentage) {
        // Call through to the client's listener
        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.reportControllerBattery(controllerId, batteryState, batteryPercentage);
        }
    }

    /**
     * {@inheritDoc} Also drops the controller from our own list before forwarding, and claims it again
     * if it is still plugged in.
     */
    @Override
    public void deviceRemoved(AbstractController controller) {
        // Remove the the controller from our list (if not removed already)
        controllers.remove(controller);

        String deviceName = null;
        for (Map.Entry<String, AbstractController> entry : claimedDevices.entrySet()) {
            if (entry.getValue() == controller) {
                deviceName = entry.getKey();
                claimedDevices.remove(deviceName);
            }
        }

        // A pad taking stream audio must leave the sink before its native driver instance is
        // destroyed, or the audio thread keeps queueing into a freed handle. This is the only
        // place a removal is known - the audio renderer is not on the listener chain - so the
        // coupling to the audio package is deliberate and lives here rather than being invented
        // somewhere with less claim to know.
        if (padAudioSink != null && controller instanceof GipController wireless) {
            padAudioSink.disable(wireless);
        }

        // Call through to the client's listener
        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.deviceRemoved(controller);
        }

        // One failed transfer makes a driver give up, and Android sends no attach broadcast for a
        // device that never left. After an unplug it is gone from the list by the time this runs. By
        // then Android may also have taken the pad back, and shouldClaimDevice() leaves it there.
        if (started && deviceName != null) {
            String name = deviceName;
            mainThreadHandler.postDelayed(() -> retake(name), ATTACH_SETTLE_MS);
        }
    }

    /** Claims a device again that failed while it was plugged in. Main thread. */
    private void retake(String deviceName) {
        UsbDevice device = usbManager.getDeviceList().get(deviceName);
        if (!started || device == null || claimedDevices.containsKey(deviceName)) {
            return;
        }

        if (!retakeLimit.tryRetake(SystemClock.uptimeMillis())) {
            LimeLog.warning("Leaving USB pad alone after repeated failures: "+deviceName);
            return;
        }

        LimeLog.info("Claiming USB pad again after a failure: "+deviceName);
        handleUsbDeviceState(device);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Ordering is the whole of this method. The pad must leave {@link PadAudioSink} first, so
     * the stream's audio goes back to the TV and nothing queues into a device that is gone; that
     * call also joins the pad's sender thread. Only then may the driver forget the sub-device,
     * because its id is what that thread addresses audio to.
     *
     * <p>Off the calling thread for the same reason {@code Game.togglePadAudio} is: this arrives
     * on the driver's read thread, which is still carrying this pad's input, and the join can sit
     * inside a USB write with a one-second timeout.
     */
    @Override
    public void audioDeviceRemoved(AbstractController controller) {
        if (!(controller instanceof GipController gip)) {
            return;
        }

        final PadAudioSink sink = padAudioSink;

        new Thread(() -> {
            if (sink != null) {
                sink.disable(gip);
            }

            gip.forgetAudioDevice();
        }, "pad-audio-teardown").start();

        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.audioDeviceRemoved(controller);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void deviceAdded(AbstractController controller) {
        // Call through to the client's listener
        UsbDriverListener listener = this.listener;
        if (listener != null) {
            listener.deviceAdded(controller);
        }
    }

    /**
     * @return the {@code UsbDevice} a USB broadcast carries
     *
     * <p>Through the untyped {@code getParcelableExtra(String)}, deprecated in API 33. The typed
     * overload exists only from API 33 and misbehaves there (AndroidX's {@code IntentCompat} uses
     * it only from 34), and the Shield is API 30, so the Shield would need this call regardless.
     * One path serves both boxes.
     */
    @SuppressWarnings("deprecation")
    private static UsbDevice usbDeviceExtra(Intent intent) {
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    /** Receives USB attach broadcasts and the result of our permission dialog. */
    public class UsbEventReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            switch (intent.getAction()) {
                // Initial attachment broadcast
                case UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    UsbDevice device = usbDeviceExtra(intent);

                    logUsbInterfaces(device);

                    // shouldClaimDevice() looks at the kernel's enumerated input
                    // devices to make its decision about whether to prompt to take
                    // control of the device. The kernel bringing up the input stack
                    // may race with this callback and cause us to prompt when the
                    // kernel is capable of running the device. Let's post a delayed
                    // message to process this state change to allow the kernel
                    // some time to bring up the stack.
                    mainThreadHandler.postDelayed(() -> handleUsbDeviceState(device), ATTACH_SETTLE_MS);
                }
                // The device going away, which until now nothing noticed at all
                case UsbManager.ACTION_USB_DEVICE_DETACHED -> handleUsbDeviceDetached(usbDeviceExtra(intent));
                // Subsequent permission dialog completion intent. If we got this far, we've
                // already found we're able to handle this device.
                case ACTION_USB_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        handleUsbDeviceState(usbDeviceExtra(intent));
                    }
                }
            }
        }
    }

    /** Control surface handed to bound clients. */
    public class UsbDriverBinder extends Binder {
        /**
         * Installs the input event sink. Controllers claimed before binding are replayed to the
         * new listener immediately, so a client that binds late still learns about them.
         */
        public void setListener(UsbDriverListener listener) {
            UsbDriverService.this.listener = listener;

            // Report all controllerMap that already exist
            if (listener != null) {
                for (AbstractController controller : controllers) {
                    listener.deviceAdded(controller);
                }
            }
        }

        /** Begins watching for devices and claims any that are already attached. */
        public void start() {
            UsbDriverService.this.start();
        }

        /** Stops watching and releases every claimed device. */
        public void stop() {
            UsbDriverService.this.stop();
        }

        /**
         * @return true if an Xbox wireless adapter is claimed and running. Stricter than "one is
         *         plugged in": a dongle only lands in the list once its driver has started, so
         *         this answers whether {@link #setDonglePairingMode} can do anything.
         */
        public boolean hasXboxWirelessDongle() {
            return !xboxWirelessDongles.isEmpty();
        }

        /** Turns pairing mode on or off for every claimed adapter; see the service method. */
        public void setDonglePairingMode(boolean enable) {
            UsbDriverService.this.setDonglePairingMode(enable);
        }

        /**
         * @return every GIP controller we are driving, whatever it is attached by: pads paired
         *         through an adapter in pairing order, then any on a cable. This is what the
         *         in-game menu lists so the user can pick which pads get audio.
         *
         * <p>Cabled pads belong here as much as wireless ones — a {@link XboxWiredGipController}
         * is a {@link GipController} with an isochronous transport under it, and its headphone
         * jack works the same way. Listing only the adapter's pads is what made the audio menu
         * entry invisible with a cable plugged in and no adapter pad paired.
         */
        public List<GipController> getGipControllers() {
            List<GipController> found = new ArrayList<>();

            for (XboxWirelessDongle dongle : xboxWirelessDongles) {
                found.addAll(dongle.getControllers());
            }

            for (AbstractController controller : controllers) {
                if (controller instanceof GipController gip) {
                    found.add(gip);
                }
            }

            return found;
        }

        /**
         * Hands the service the sink so a disconnecting pad can be taken out of it before its
         * native instance goes away. Without this the sink would keep a dangling handle.
         */
        public void setPadAudioSink(PadAudioSink sink) {
            padAudioSink = sink;
        }
    }

    // Set by the client once it binds; see UsbDriverBinder.setPadAudioSink()
    private PadAudioSink padAudioSink;

    /**
     * Puts every claimed Xbox wireless adapter into (or out of) pairing mode, reporting the
     * outcome to the user.
     *
     * <p>This exists because the adapter's physical pairing button is the only trigger the
     * bundled driver has, and that button is dead on some units — leaving no way to pair at all.
     * It sets the same state Windows does from "Add a device".
     *
     * <p>The work is a handful of USB transfers, so it runs off the main thread, on the adapters that
     * are there now.
     */
    private void setDonglePairingMode(boolean enable) {
        final ArrayList<XboxWirelessDongle> dongles = new ArrayList<>(xboxWirelessDongles);

        new Thread(() -> {
            boolean succeeded = !dongles.isEmpty();
            for (XboxWirelessDongle dongle : dongles) {
                if (!dongle.setPairingMode(enable)) {
                    succeeded = false;
                }
            }

            final int message = succeeded
                    ? R.string.toast_dongle_pairing_enabled
                    : R.string.toast_dongle_pairing_failed;
            new Handler(Looper.getMainLooper()).post(
                    () -> Toast.makeText(UsbDriverService.this, message, Toast.LENGTH_LONG).show());
        }).start();
    }

    /**
     * Advances a device through claim, permission and construction. Re-entered after the
     * permission dialog completes, hence the repeated eligibility check.
     */
    /**
     * Logs a device's interfaces and endpoints, in debug builds only.
     *
     * <p>Written to answer one question about controller audio: MS-GIPUSB 2.2.12 puts a cabled
     * pad's audio on interface #1 with isochronous endpoints — 228 bytes out, 64 in, at 1 ms — and
     * whether a given pad actually has them decides whether audio over a cable is worth pursuing.
     * Android cannot perform isochronous transfers, so this can only look; driving those endpoints
     * would mean libusb, the way the wireless adapter is already driven.
     */
    private static void logUsbInterfaces(UsbDevice device) {
        if (!BuildConfig.DEBUG) {
            return;
        }

        LimeLog.info("USB device " + String.format("%04x:%04x", device.getVendorId(), device.getProductId()) +
                " has " + device.getInterfaceCount() + " interface(s)");

        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            StringBuilder line = new StringBuilder();

            line.append("  interface ").append(iface.getId())
                    .append(" alt ").append(iface.getAlternateSetting())
                    .append(String.format(" class %02x sub %02x proto %02x",
                            iface.getInterfaceClass(), iface.getInterfaceSubclass(),
                            iface.getInterfaceProtocol()));

            for (int e = 0; e < iface.getEndpointCount(); e++) {
                UsbEndpoint endpt = iface.getEndpoint(e);

                line.append(String.format(" | ep %02x %s max %d interval %d",
                        endpt.getAddress(),
                        endpt.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC ? "ISOC"
                                : endpt.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK ? "bulk"
                                : String.valueOf(endpt.getType()),
                        endpt.getMaxPacketSize(), endpt.getInterval()));
            }

            LimeLog.info(line.toString());
        }
    }

    /**
     * Releases whatever we had claimed on a device that has just gone away.
     *
     * <p>Nothing did this before. A cabled pad's read thread exits on the first failed transfer and
     * tells no one, and {@code stop()} was reachable only from the service shutting down — so an
     * unplug left a stale entry in {@link #claimedDevices}, a controller still holding its number,
     * and a native driver alive on a dead file descriptor. With audio enabled that driver's libusb
     * thread went on resubmitting isochronous transfers to that descriptor, which is the "USB stack
     * cycling once a second" that made re-enumeration look unworkable.
     *
     * <p>Everything downstream already exists: {@code stop()} tears the driver down and calls
     * {@code notifyDeviceRemoved()}, and {@link #deviceRemoved} drops the controller from both
     * lists and takes it out of {@link PadAudioSink}.
     */
    private void handleUsbDeviceDetached(UsbDevice device) {
        if (device == null) {
            return;
        }

        String name = device.getDeviceName();
        final AbstractController controller = claimedDevices.get(name);
        final XboxWirelessDongle dongle = claimedDongles.remove(name);

        if (controller == null && dongle == null) {
            // Not one of ours; the broadcast fires for every device on the bus
            return;
        }

        LimeLog.info("USB device detached: " + name);

        /*
         * Off the main thread, for the same reason Game.togglePadAudio() is: stopping a cabled pad
         * joins its read thread, which can be sitting in a transfer with a 500 ms timeout, and the
         * audio event thread behind it. That is far too long to hold a broadcast receiver.
         */
        new Thread(() -> {
            if (controller != null) {
                controller.stop();
            }

            if (dongle != null) {
                dongle.stop();
                xboxWirelessDongles.remove(dongle);
            }
        }).start();
    }

    private void handleUsbDeviceState(UsbDevice device) {
        // Are we able to operate it?
        if (shouldClaimDevice(device, prefConfig.bindAllUsb)) {
            // Do we have permission yet?
            if (!usbManager.hasPermission(device)) {
                // Let's ask for permission
                try {
                    int intentFlags = 0;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        // This PendingIntent must be mutable to allow the framework to populate EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED.
                        intentFlags |= PendingIntent.FLAG_MUTABLE;
                    }

                    // This function is not documented as throwing any exceptions (denying access
                    // is indicated by calling the PendingIntent with a false result). However,
                    // Samsung Knox has some policies which block this request, but rather than
                    // just returning a false result or returning 0 enumerated devices,
                    // they throw an undocumented SecurityException from this call, crashing
                    // the whole app. :(

                    // Use an explicit intent to activate our unexported broadcast receiver, as required on Android 14+
                    Intent i = new Intent(ACTION_USB_PERMISSION);
                    i.setPackage(getPackageName());

                    usbManager.requestPermission(device, PendingIntent.getBroadcast(UsbDriverService.this, 0, i, intentFlags));
                } catch (SecurityException e) {
                    Toast.makeText(this, this.getText(R.string.error_usb_prohibited), Toast.LENGTH_LONG).show();
                }
                return;
            }

            // Already ours, so leave it alone rather than building a second controller for it
            if (claimedDevices.containsKey(device.getDeviceName())) {
                return;
            }

            // Open the device
            UsbDeviceConnection connection = usbManager.openDevice(device);
            if (connection == null) {
                LimeLog.warning("Unable to open USB device: "+device.getDeviceName());
                return;
            }

            if (XboxWirelessDongle.canClaimDevice(device)) {
                var dongle = new XboxWirelessDongle(device, connection, this,
                                                    prefConfig.guideButtonLed);
                if(!dongle.start()) {
                    connection.close();
                    return;
                }
                xboxWirelessDongles.add(dongle);
                claimedDongles.put(device.getDeviceName(), dongle);
                return;
            }

            AbstractController controller;

            /*
             * Which driver goes on a cabled Xbox pad, not whether to take it - that is already
             * settled above, by the same "override native Xbox gamepad support" preference that
             * has always decided it. Both drivers match the same hardware and both replace
             * Android's; they differ in what they implement.
             *
             * XboxOneController sends canned init packets and parses two message types, with no
             * metadata, no device-state machine and no security handshake. MS-GIPUSB 2.2.1.4 makes
             * that handshake the gate on the audio sub-device, so headphone audio is unreachable
             * from it however much isochronous plumbing were added beneath. The GIP driver is a
             * superset and should eventually replace it outright - but it is unproven, so it is
             * opt-in until it has been run against real pads.
             */
            /*
             * A pad left streaming by a killed process plays degraded until the cable is pulled,
             * and nothing here recovers it. Re-enumerating - what unplugging does, and what xone
             * does at every probe - was tried and withdrawn: it left the pad unclaimed and input
             * dead. Read HARDWARE_TESTING.md before reaching for it again.
             */

            if (prefConfig.wiredPadAudio && XboxWiredGipController.canClaimDevice(device)) {
                controller = XboxWiredGipController.create(device, connection,
                                                           nextDeviceId++, this,
                                                           prefConfig.guideButtonLed);

                // create() releases the interface but leaves the connection open on failure, which
                // is exactly what the fallback needs - so fall back rather than giving up, and the
                // user loses audio rather than their controller.
                if (controller != null) {
                    controllers.add(controller);
                    claimedDevices.put(device.getDeviceName(), controller);
                    controller.start();
                    return;
                }

                LimeLog.warning("Falling back to the standard driver for this cabled pad");
            }

            if (XboxOneController.canClaimDevice(device)) {
                controller = new XboxOneController(device, connection, nextDeviceId++, this);
            }
            else if (Xbox360Controller.canClaimDevice(device)) {
                controller = new Xbox360Controller(device, connection, nextDeviceId++, this);
            }
            else if (Xbox360WirelessDongle.canClaimDevice(device)) {
                controller = new Xbox360WirelessDongle(device, connection, nextDeviceId++, this);
            }
            else if (ProConController.canClaimDevice(device)) {
                controller = new ProConController(device, connection, nextDeviceId++, this);
            }
            else {
                // Unreachable
                return;
            }

            // Start the controller
            if (!controller.start()) {
                connection.close();
                return;
            }

            // Add this controller to the list
            controllers.add(controller);
            claimedDevices.put(device.getDeviceName(), controller);
        }
    }

    /**
     * @return true if Android has already enumerated a gamepad with this VID/PID, meaning a kernel
     *         driver is handling it and we should leave it alone. A keyboard or mouse with the same
     *         IDs says nothing about the pad; see {@link UsbInputRecognition}.
     */
    public static boolean isRecognizedInputDevice(UsbDevice device) {
        // Determine if this VID and PID combo matches an existing input device
        // and defer to the built-in controller support in that case.
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice inputDev = InputDevice.getDevice(id);
            if (inputDev == null) {
                // Device was removed while looping
                continue;
            }

            if (inputDev.getVendorId() == device.getVendorId() &&
                    inputDev.getProductId() == device.getProductId() &&
                    UsbInputRecognition.isGamepad(inputDev.getSources(),
                            inputDev.hasKeys(KeyEvent.KEYCODE_BUTTON_A)[0])) {
                return true;
            }
        }

        return false;
    }

    /**
     * @return true if this kernel's xpad driver is expected to handle Xbox One pads correctly.
     *         Inferred from the kernel version because there is no way to interrogate the driver
     *         directly from an app sandbox.
     */
    public static boolean kernelSupportsXboxOne() {
        String kernelVersion = System.getProperty("os.version");
        LimeLog.info("Kernel Version: "+kernelVersion);

        if (kernelVersion == null) {
            // We'll assume this is some newer version of Android
            // that doesn't let you read the kernel version this way.
            return true;
        }
        else if (kernelVersion.startsWith("2.") || kernelVersion.startsWith("3.")) {
            // These are old kernels that definitely don't support Xbox One controllers properly
            return false;
        }
        else if (kernelVersion.startsWith("4.4.") || kernelVersion.startsWith("4.9.")) {
            // These aren't guaranteed to have backported kernel patches for proper Xbox One
            // support (though some devices will).
            return false;
        }
        else {
            // The next AOSP common kernel is 4.14 which has working Xbox One controller support
            return true;
        }
    }

    /**
     * @return true if this kernel's xpad driver is expected to set the Xbox 360 wireless
     *         controller's player LEDs. Without that, the pad's ring keeps flashing and the
     *         player number is never assigned, so we claim the dongle ourselves instead.
     */
    public static boolean kernelSupportsXbox360W() {
        // Check if this kernel is 4.2+ to see if the xpad driver sets Xbox 360 wireless LEDs
        // https://github.com/torvalds/linux/commit/75b7f05d2798ee3a1cc5bbdd54acd0e318a80396
        String kernelVersion = System.getProperty("os.version");
        if (kernelVersion != null) {
            if (kernelVersion.startsWith("2.") || kernelVersion.startsWith("3.") ||
                    kernelVersion.startsWith("4.0.") || kernelVersion.startsWith("4.1.")) {
                // Even if LED devices are present, the driver won't set the initial LED state.
                return false;
            }
        }

        // We know we have a kernel that should set Xbox 360 wireless LEDs, but we still don't
        // know if CONFIG_JOYSTICK_XPAD_LEDS was enabled during the kernel build. Unfortunately
        // it's not possible to detect this reliably due to Android's app sandboxing. Reading
        // /proc/config.gz and enumerating /sys/class/leds are both blocked by SELinux on any
        // relatively modern device. We will assume that CONFIG_JOYSTICK_XPAD_LEDS=y on these
        // kernels and users can override by using the settings option to claim all devices.
        return true;
    }

    /**
     * Decides whether to take a device over from Android's input stack. Each supported family
     * has its own reason for being claimed, and every one of them can be forced by the user.
     *
     * @param claimAllAvailable the "bind all USB devices" preference, which overrides the
     *                          kernel-support heuristics for devices we can drive at all
     * @return true if this device should be claimed
     */
    public static boolean shouldClaimDevice(UsbDevice device, boolean claimAllAvailable) {
        return ((!kernelSupportsXboxOne() || !isRecognizedInputDevice(device) || claimAllAvailable) && XboxOneController.canClaimDevice(device)) ||
                ((!isRecognizedInputDevice(device) || claimAllAvailable) && Xbox360Controller.canClaimDevice(device)) ||
                // We must not call isRecognizedInputDevice() because wireless controllers don't share the same product ID as the dongle
                ((!kernelSupportsXbox360W() || claimAllAvailable) && Xbox360WirelessDongle.canClaimDevice(device) ||
                        XboxWirelessDongle.canClaimDevice(device)) ||
                // Android's hid-nintendo driver handles this controller's buttons and sticks, so
                // we only take it over when the user has asked us to. Doing so gains motion sensors.
                ((!isRecognizedInputDevice(device) || claimAllAvailable) && ProConController.canClaimDevice(device));
    }

    /** Registers for attach broadcasts, then sweeps the devices that are already plugged in. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void start() {
        if (started || usbManager == null) {
            return;
        }

        started = true;

        // Register for USB attach broadcasts and permission completions
        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED);
        }
        else {
            registerReceiver(receiver, filter);
        }

        // Enumerate existing devices
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            // Before the claim check, so a device we decline is still described
            logUsbInterfaces(dev);

            if (shouldClaimDevice(dev, prefConfig.bindAllUsb)) {
                // Start the process of claiming this device
                handleUsbDeviceState(dev);
            }
        }
    }

    /**
     * Releases everything claimed. Each {@code stop()} call removes the controller from
     * {@link #controllers} via {@link #deviceRemoved}; the loop goes over the list as it was.
     */
    private void stop() {
        if (!started) {
            return;
        }

        started = false;

        // Stop the attachment receiver, and forget a device that was attached a moment ago. Claiming
        // it after this would keep it from Android with nobody left to release it.
        unregisterReceiver(receiver);
        mainThreadHandler.removeCallbacksAndMessages(null);

        // Stop all dongles
        for (XboxWirelessDongle dongle : xboxWirelessDongles) {
            dongle.stop();
        }
        xboxWirelessDongles.clear();
        claimedDongles.clear();

        // Stop all controllers
        for (AbstractController controller : controllers) {
            controller.stop();
        }
    }

    /** {@inheritDoc} Resolves the USB manager and reads preferences; nothing is claimed until start(). */
    @Override
    public void onCreate() {
        this.usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        this.prefConfig = PreferenceConfiguration.readPreferences(this);
    }

    /** {@inheritDoc} Releases every claimed device and drops the listeners. */
    @Override
    public void onDestroy() {
        stop();

        // Remove the listener
        listener = null;
    }

    /** {@inheritDoc} @return the binder clients use to start, stop and listen */
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
