package com.limelight.binding.input.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.limelight.binding.input.driver.PadInfo.Vibration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

/** Tests for reading what a GIP pad says about itself. */
class PadInfoTest {

    private static final int[] SILENT = {-1, -1, -1, -1, -1};
    private static final int[] FULL = {0, 100, 100, 100, 100};

    private static int[] raw(int[] profile1, int[] profile2, int[] profile3) {
        int[] raw = {5, 23, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        System.arraycopy(profile1, 0, raw, 4, 5);
        System.arraycopy(profile2, 0, raw, 9, 5);
        System.arraycopy(profile3, 0, raw, 14, 5);
        return raw;
    }

    @Test
    @DisplayName("the selected profile and its vibration are found in every position")
    void selectedProfile() {
        int[] off = {0x80, 0, 0, 0, 0};
        assertEquals(new PadInfo("5.23.6.0", 1, Vibration.OFF), PadInfo.parse(raw(off, FULL, FULL)));
        assertEquals(new PadInfo("5.23.6.0", 2, Vibration.OFF), PadInfo.parse(raw(FULL, off, FULL)));
        assertEquals(new PadInfo("5.23.6.0", 3, Vibration.OFF), PadInfo.parse(raw(FULL, FULL, off)));
    }

    @Test
    @DisplayName("any motor at zero counts as partly off, a weak one does not")
    void vibration() {
        for (int motor = 1; motor <= 4; motor++) {
            int[] profile = {0x80, 100, 100, 100, 100};
            profile[motor] = 0;
            assertEquals(Vibration.PARTLY_OFF, PadInfo.parse(raw(profile, FULL, FULL)).vibration());
            profile[motor] = 1;
            assertEquals(Vibration.ON, PadInfo.parse(raw(profile, FULL, FULL)).vibration());
        }
    }

    @Test
    @DisplayName("a muted profile that is not selected does not matter")
    void otherProfileMuted() {
        assertEquals(new PadInfo("5.23.6.0", PadInfo.PROFILE_NONE, Vibration.ON),
                PadInfo.parse(raw(new int[]{0, 0, 0, 0, 0}, FULL, FULL)));
    }

    @Test
    @DisplayName("no profile is only claimed once all three have answered")
    void missingAnswer() {
        assertEquals(PadInfo.PROFILE_UNKNOWN, PadInfo.parse(raw(FULL, SILENT, FULL)).profile());
        assertEquals(PadInfo.PROFILE_UNKNOWN, PadInfo.parse(raw(SILENT, SILENT, SILENT)).profile());
        // The selected one is enough
        assertEquals(1, PadInfo.parse(raw(new int[]{0x80, 9, 9, 9, 9}, SILENT, SILENT)).profile());
    }

    @Test
    @DisplayName("a pad that has said nothing, or a wrong length, gives no details")
    void nothing() {
        int[] silent = new int[PadInfo.RAW_LENGTH];
        Arrays.fill(silent, -1);
        assertNull(PadInfo.parse(silent).firmware());
        assertEquals(PadInfo.PROFILE_UNKNOWN, PadInfo.parse(silent).profile());
        assertNull(PadInfo.parse(null).firmware());
        assertNull(PadInfo.parse(new int[3]).firmware());
    }
}
