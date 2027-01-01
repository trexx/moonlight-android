package com.limelight.binding.input.driver;

import java.util.ArrayList;
import java.util.List;

/**
 * What a GIP pad has told us about itself, for the controller information menu.
 *
 * <p>Built from the numbers the native driver keeps; see {@code Controller::padInfo()}, whose layout
 * {@link #parse} reads. Kept apart from {@link GipController}, whose natives a JVM test cannot bind.
 *
 * @param firmware such as "5.23.6.0", or null if the pad has not announced itself; then the next two
 *                 are null as well
 * @param hardware such as "5.6"
 * @param id       USB vendor and product, such as "045e:0b00"
 * @param profiles the profiles the pad has answered for. Empty for anything but an Elite Series 2,
 *                 the only pad whose profiles we can read.
 */
public record PadInfo(String firmware, String hardware, String id, List<Profile> profiles) {

    /**
     * One profile stored in the pad, with the strength of each motor, 0 to 100.
     *
     * <p>The pad scales the host's rumble by the strengths of the selected profile. With those at 0 it
     * looks exactly like broken rumble: the pad acknowledges every command and keeps still.
     *
     * @param number   1 to 3, as the lights on the pad count them
     * @param selected whether the pad uses it now. It can use none of them.
     */
    public record Profile(int number, boolean selected, int leftGrip, int rightGrip,
                          int leftTrigger, int rightTrigger) {
    }

    /** Firmware version in four parts, hardware version in two, vendor and product. */
    private static final int PAD_PARTS = 8;
    private static final int PROFILES = 3;
    /** The status byte, then the strength of each of the four motors. */
    private static final int PROFILE_PARTS = 5;
    static final int RAW_LENGTH = PAD_PARTS + PROFILES * PROFILE_PARTS;

    /** Set in the status byte of the page that belongs to the selected profile. */
    private static final int STATUS_SELECTED = 0x80;

    /** @param raw laid out as {@code Controller::padInfo()} says, negative where the pad was silent */
    static PadInfo parse(int[] raw) {
        if (raw == null || raw.length != RAW_LENGTH || raw[0] < 0) {
            return new PadInfo(null, null, null, List.of());
        }

        List<Profile> profiles = new ArrayList<>();
        for (int i = 0; i < PROFILES; i++) {
            int start = PAD_PARTS + i * PROFILE_PARTS;
            if (raw[start] >= 0) {
                // The pad has the right motor before the left one
                profiles.add(new Profile(i + 1, (raw[start] & STATUS_SELECTED) != 0,
                        raw[start + 2], raw[start + 1], raw[start + 4], raw[start + 3]));
            }
        }

        return new PadInfo(raw[0] + "." + raw[1] + "." + raw[2] + "." + raw[3],
                raw[4] + "." + raw[5], hex(raw[6]) + ":" + hex(raw[7]), profiles);
    }

    /** Four hex digits. Not String.format, which would use the digits of the box's language. */
    private static String hex(int value) {
        return Integer.toHexString(0x10000 | value).substring(1);
    }
}
