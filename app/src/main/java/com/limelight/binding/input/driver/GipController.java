package com.limelight.binding.input.driver;

import com.limelight.nvstream.jni.MoonBridge;

/**
 * One GIP controller, whatever it is attached by.
 *
 * <p>Inverted from every other {@link AbstractController}: there is no reader thread and no USB
 * traffic here, because the native driver owns the link and pushes state in through
 * {@link #updateInput}. This class only translates that into the protocol's units and routes
 * rumble, audio and volume back down.
 *
 * <p>Named for the protocol rather than the transport because it is genuinely transport-neutral:
 * it holds a handle to a native {@code Controller}, and whether that sits on the wireless
 * adapter's radio link or on a cable's interrupt endpoints is settled below it. A cabled pad
 * produces one of these exactly as the adapter does.
 */
public class GipController extends AbstractController{
    static {
        System.loadLibrary("xow-driver");
    }

    // Native controller instance owned by the driver, valid until the driver removes it
    private final long handle;

    // The user's guide LED choice, and the last command sent for it. Seeded with what
    // startDevice() sends so a first battery report that maps to the same thing is not sent
    // twice. Touched only on the driver's read thread - updateBattery() is the sole writer - so
    // it needs no synchronisation.
    private final GuideButtonLed guideButtonLed;
    private GuideButtonLed.State ledSent;

    /**
     * @param handle         native controller instance supplied by the dongle's driver
     * @param guideButtonLed the guide LED choice; its starting intensity has already gone to the
     *                       native side with the transport, this is for what follows
     */
    public GipController(int deviceId, UsbDriverListener listener, int vendorId, int productId,
                         long handle, GuideButtonLed guideButtonLed) {
        super(deviceId, listener, vendorId, productId);
        this.handle = handle;
        this.guideButtonLed = guideButtonLed;
        this.ledSent = guideButtonLed.startState();

        // An Xbox pad however it is attached, so it declares what every other Xbox pad does. It
        // extends AbstractController rather than AbstractXboxController because the transport below
        // owns the endpoints, not this class - which is how it ended up announcing nothing at all: the
        // host was told LI_CTYPE_UNKNOWN with no capabilities and no buttons, so it had no reason to
        // send rumble of either kind.
        this.type = MoonBridge.LI_CTYPE_XBOX;
        this.capabilities = MoonBridge.LI_CCAP_ANALOG_TRIGGERS | MoonBridge.LI_CCAP_RUMBLE |
                MoonBridge.LI_CCAP_TRIGGER_RUMBLE | MoonBridge.LI_CCAP_BATTERY_STATE;
        this.supportedButtonFlags = AbstractXboxController.XBOX_BUTTON_FLAGS;

        registerNative(this.handle);
    }

    /** {@inheritDoc} Nothing to claim: the dongle's driver already owns the link. */
    @Override
    public boolean start() {
        // do nothing since mt driver will handle it.
        return true;
    }

    /** {@inheritDoc} Teardown belongs to the dongle, which removes this controller instead. */
    @Override
    public void stop() {
        // do nothing since mt driver will handle it.
    }

    /** {@inheritDoc} Routed through the native driver rather than over USB directly. */
    @Override
    public void rumble(short lowFreqMotor, short highFreqMotor) {
        sendRumble(handle, lowFreqMotor, highFreqMotor);
    }

    /** {@inheritDoc} Routed through the native driver. */
    @Override
    public void rumbleTriggers(short leftTrigger, short rightTrigger) {
        sendrumbleTriggers(handle, leftTrigger, rightTrigger);
    }

    /**
     * Called from the native driver with a complete controller state, which is normalised into
     * the protocol's ranges and reported onward.
     *
     * @param buttons      bitfield already in {@code ControllerPacket.*_FLAG} form
     * @param triggerLeft  10-bit trigger value
     * @param triggerRight 10-bit trigger value
     */
    public void updateInput(int buttons,short triggerLeft, short triggerRight,
                            short stickLeftX, short stickLeftY,
                            short stickRightX, short stickRightY) {
        buttonFlags = buttons;
        leftTrigger = triggerLeft / 1023.0f;
        rightTrigger = triggerRight / 1023.0f;
        leftStickX = stickLeftX / 32767.0f;
        leftStickY = stickLeftY / -32767.0f;
        rightStickX = stickRightX / 32767.0f;
        rightStickY = stickRightY / -32767.0f;

        reportInput();
    }

    /**
     * Called from the native driver, on its read thread, when the controller's battery state
     * changes, with the raw GIP values. The mapping lives here rather than in the driver because
     * the constants it maps onto are Moonlight's.
     *
     * <p>The status byte packs four fields (MS-GIPUSB Table 30). Type says what kind of battery is
     * fitted, <em>not</em> whether it is charging — that is a separate field, which xow's struct
     * discards into {@code connectionInfo} and which the driver now decodes. Type 0 means no
     * battery at all: the pad is running off the cable. xow's enum calls that value
     * {@code BATT_TYPE_CHARGING}, which is a misnomer the spec settles.
     *
     * <p>Also where the guide LED follows the battery, when the setting says so — see
     * {@link #followBatteryLed}.
     *
     * @param type   GIP battery type: 0 absent or bus powered, 1 standard, 2 rechargeable
     * @param level  GIP battery level, 0 to 3, meaningless when {@code type} is 0
     * @param charge GIP charge state: 0 not charging, 1 charging, 2 charge error
     */
    public void updateBattery(byte type, byte level, byte charge) {
        followBatteryLed(type, level);

        // No battery fitted: the pad is running off the cable, and its level means nothing
        if (type == 0) {
            reportBattery(MoonBridge.LI_BATTERY_STATE_NOT_CHARGING,
                    MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN);
            return;
        }

        byte state;
        switch (charge) {
            case 1:  state = MoonBridge.LI_BATTERY_STATE_CHARGING; break;
            // Connected to power but not taking it, which is what NOT_CHARGING describes
            case 2:  state = MoonBridge.LI_BATTERY_STATE_NOT_CHARGING; break;
            default: state = MoonBridge.LI_BATTERY_STATE_DISCHARGING; break;
        }

        // The percentages are the spec's own, not invented midpoints: MS-GIPUSB Table 30 defines
        // level 01 as "approximately 25% charge remaining", 10 as halfway through a 50% depletion
        // estimate, and 11 as close to full. Level 00 is "less than 2 hours of charge remaining"
        // with no percentage attached, so it takes a low value that reads as a warning.
        byte percentage;
        switch (level) {
            case 0:  percentage = 10; break;   // critically low
            case 1:  percentage = 25; break;   // low
            case 2:  percentage = 50; break;   // medium
            case 3:  percentage = 100; break;  // full
            default: percentage = MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN; break;
        }

        reportBattery(state, percentage);
    }

    /**
     * Steps the guide LED with the battery, when the user's choice is to follow it.
     *
     * <p>Deduplicated against the last command sent because the driver reports on any change in
     * the status byte - charge state and power level included - and only the level and the
     * battery type move the LED. A send the pad refused is not recorded, so the next report
     * retries it.
     *
     * <p>Runs inside the battery callback, on the driver's read thread: the same thread
     * {@code startDevice()} sends the first LED command from, so this adds no new cross-thread
     * sender to the native side.
     */
    private void followBatteryLed(byte type, byte level) {
        if (!guideButtonLed.followsBattery()) {
            return;
        }

        var next = GuideButtonLed.forBattery(type, level);
        if (next.equals(ledSent)) {
            return;
        }

        if (setLedNative(handle, next.pattern(), next.intensity())) {
            ledSent = next;
        }
    }

    /**
     * @return true if this pad told us, in its metadata, that it can render 48 kHz stereo. A pad
     *         that did not has no audio endpoint reachable this way, and enabling would move the
     *         stream's audio off the TV and into silence.
     */
    public boolean hasAudioSupport() {
        return hasAudioSupportNative(handle);
    }

    /**
     * @return true if this pad's audio will stutter until its cable is pulled — it was left
     *         streaming by a killed process, and no software route clears that state. The menu
     *         shows it so the fix is an instruction rather than a discovery.
     */
    public boolean audioNeedsReplug() {
        return audioNeedsReplugNative(handle);
    }

    /**
     * Starts or stops rendering stream audio to this pad's headphone jack.
     *
     * @return true if the pad accepted the change
     */
    public boolean setAudioEnabled(boolean enable) {
        return setAudioEnabledNative(handle, enable);
    }

    /**
     * Sets the headphone volume on this pad, 0 - 100.
     *
     * <p>Needed because pad audio bypasses AudioTrack and AAudio entirely, so Android's own volume
     * — and therefore the TV remote — never reaches it. The driver asks the device to do the
     * attenuation where the device allows it, and scales in software where it does not.
     *
     * @return whether the level was applied
     */
    public boolean setAudioVolume(int percent) {
        return setAudioVolumeNative(handle, percent);
    }

    /**
     * @return the headphone volume actually in force, 0 - 100 — the pad's own setting until a
     *         level is chosen, and the chosen level after that. Not an assumed default: a pad here
     *         comes up at 80, so assuming 100 misreports it.
     */
    public int getAudioVolume() {
        return audioVolumeNative(handle);
    }

    /**
     * @return audio session counters: packets sent, bytes dropped, packets late, send failures,
     *         the pad's last requested flow rate, and transport underruns. For the performance overlay; reads relaxed
     *         atomics, so it neither locks nor disturbs the sending path.
     */
    public int[] getAudioStats() {
        return audioStatsNative(handle);
    }

    /**
     * Queues interleaved 16-bit stereo PCM for this pad.
     *
     * <p>Called from Moonlight's audio decode thread. The native side copies into a bounded ring
     * and returns, so this does not block on the wireless link.
     *
     * @param audioData interleaved samples; the caller reuses the buffer, so it is not retained
     * @param count     number of samples to take from the front of {@code audioData}
     */
    public void queueAudio(short[] audioData, int count) {
        queueAudioNative(handle, audioData, count);
    }

    /**
     * Called from the native driver when the audio sub-device reports itself powering off, which
     * on a pad with a headphone jack means the headset was pulled.
     *
     * <p>Only reports it. The unwinding has to happen in a particular order and off this thread —
     * see {@link UsbDriverListener#audioDeviceRemoved} — because this arrives on the driver's read
     * thread, which is simultaneously carrying this pad's input.
     */
    public void audioDeviceRemoved() {
        reportAudioDeviceRemoved();
    }

    /**
     * Drops the native driver's record of the audio sub-device.
     *
     * <p>Must not be called until the pad has left {@code PadAudioSink} and its sender thread has
     * been joined: the sub-device's id is what that thread addresses audio to.
     */
    public void forgetAudioDevice() {
        forgetAudioDeviceNative(handle);
    }

    /**
     * Asks the pad for its profiles, if it has any we can read. The answers take a few tens of
     * milliseconds and end up in {@link #getInfo()}. Blocks on USB, so not for the UI thread.
     */
    public void readProfiles() {
        readProfilesNative(handle);
    }

    /** @return what the pad has said about itself so far. Cheap: sends nothing. */
    public PadInfo getInfo() {
        return PadInfo.parse(padInfoNative(handle));
    }

    native void readProfilesNative(long handle);
    native int[] padInfoNative(long handle);
    native void registerNative(long handle);
    native void forgetAudioDeviceNative(long handle);
    native boolean setAudioEnabledNative(long handle, boolean enable);
    native int[] audioStatsNative(long handle);
    native boolean setAudioVolumeNative(long handle, int percent);
    native int audioVolumeNative(long handle);
    native boolean hasAudioSupportNative(long handle);
    native boolean audioNeedsReplugNative(long handle);
    native void queueAudioNative(long handle, short[] samples, int count);
    native void sendRumble(long handle, short lowFreqMotor, short highFreqMotor);
    native void sendrumbleTriggers(long handle, short leftTrigger, short rightTrigger);
    /**
     * Sends a guide LED command, or stores it for {@code startDevice()} if the pad is not started
     * yet.
     *
     * @param pattern    one of {@code GuideButtonLed.PATTERN_*}; anything else is refused
     * @param brightness 0 to {@code GuideButtonLed.INTENSITY_MAX}; clamped natively
     * @return whether the pad took it, or it was stored to be sent at start
     */
    native boolean setLedNative(long handle, int pattern, int brightness);

}
