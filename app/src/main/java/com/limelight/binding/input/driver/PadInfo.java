package com.limelight.binding.input.driver;

import java.util.Arrays;

/**
 * What a GIP pad has told us about itself, for the controller information menu.
 *
 * <p>Built from the numbers the native driver keeps; see {@code Controller::padInfo()}, whose layout
 * {@link #parse} reads. Kept apart from {@link GipController}, whose natives a JVM test cannot bind.
 *
 * <p>Only an Elite Series 2 has profiles we can read. Each stores a strength for each motor, and the
 * pad scales the host's rumble by it. A profile with its motors at zero therefore looks exactly like
 * broken rumble: the pad acknowledges every command and keeps still. That is what the menu is for.
 *
 * @param firmware  such as "5.23.6.0", or null if the pad has not announced itself
 * @param profile   1 to 3, {@link #PROFILE_NONE} or {@link #PROFILE_UNKNOWN}
 * @param vibration what the selected profile does to rumble
 */
public record PadInfo(String firmware, int profile, Vibration vibration) {

    /** No profile is selected: no profile light is on, and the pad does as it is told. */
    public static final int PROFILE_NONE = 0;
    /** The pad has no profiles we can read, or has not answered yet. */
    public static final int PROFILE_UNKNOWN = -1;

    public enum Vibration {
        /** Every motor runs, if perhaps weaker than the host asks. Also without a profile. */
        ON,
        /** At least one motor never runs. */
        PARTLY_OFF,
        /** No motor ever runs. */
        OFF
    }

    private static final int FIRMWARE_PARTS = 4;
    private static final int PROFILES = 3;
    /** The status byte, then the strength of each of the four motors. */
    private static final int PROFILE_PARTS = 5;
    static final int RAW_LENGTH = FIRMWARE_PARTS + PROFILES * PROFILE_PARTS;

    /** Set in the status byte of the page that belongs to the selected profile. */
    private static final int STATUS_SELECTED = 0x80;

    /**
     * @param raw four parts of the firmware version, then for each profile its status and four motor
     *            strengths. Negative where the pad has said nothing.
     */
    static PadInfo parse(int[] raw) {
        if (raw == null || raw.length != RAW_LENGTH) {
            return new PadInfo(null, PROFILE_UNKNOWN, Vibration.ON);
        }

        String firmware = raw[0] < 0 ? null
                : raw[0] + "." + raw[1] + "." + raw[2] + "." + raw[3];

        boolean allAnswered = true;
        for (int i = 0; i < PROFILES; i++) {
            int start = FIRMWARE_PARTS + i * PROFILE_PARTS;
            int status = raw[start];
            if (status < 0) {
                allAnswered = false;
            }
            else if ((status & STATUS_SELECTED) != 0) {
                return new PadInfo(firmware, i + 1, vibration(
                        Arrays.copyOfRange(raw, start + 1, start + PROFILE_PARTS)));
            }
        }

        // An answer that is missing may be the selected profile's
        return new PadInfo(firmware, allAnswered ? PROFILE_NONE : PROFILE_UNKNOWN, Vibration.ON);
    }

    private static Vibration vibration(int[] strengths) {
        long off = Arrays.stream(strengths).filter(strength -> strength == 0).count();
        if (off == 0) {
            return Vibration.ON;
        }
        return off == strengths.length ? Vibration.OFF : Vibration.PARTLY_OFF;
    }
}
