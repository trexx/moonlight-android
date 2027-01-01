package com.limelight.binding.input.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.limelight.binding.input.driver.PadInfo.Profile;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

/** Tests for reading what a GIP pad says about itself. */
class PadInfoTest {

    private static final int[] SILENT = {-1, -1, -1, -1, -1};
    private static final int[] FULL = {0, 100, 100, 100, 100};

    private static int[] raw(int[] profile1, int[] profile2, int[] profile3) {
        int[] raw = Arrays.copyOf(new int[]{5, 23, 6, 0, 5, 6, 0x045e, 0x0b00}, PadInfo.RAW_LENGTH);
        System.arraycopy(profile1, 0, raw, 8, 5);
        System.arraycopy(profile2, 0, raw, 13, 5);
        System.arraycopy(profile3, 0, raw, 18, 5);
        return raw;
    }

    @Test
    @DisplayName("the versions and the ID are written the usual way")
    void versions() {
        PadInfo info = PadInfo.parse(raw(FULL, FULL, FULL));
        assertEquals("5.23.6.0", info.firmware());
        assertEquals("5.6", info.hardware());
        assertEquals("045e:0b00", info.id());
    }

    /** What an Elite Series 2 really answered. Its profile 1 was why it did not rumble. */
    @Test
    @DisplayName("the selected profile is marked, and only that one")
    void selectedProfile() {
        assertEquals(List.of(
                new Profile(1, true, 0, 0, 0, 0),
                new Profile(2, false, 100, 100, 100, 100),
                new Profile(3, false, 100, 100, 100, 100)),
                PadInfo.parse(raw(new int[]{0x80, 0, 0, 0, 0}, FULL, FULL)).profiles());
        assertTrue(PadInfo.parse(raw(FULL, FULL, FULL)).profiles().stream().noneMatch(Profile::selected));
    }

    @Test
    @DisplayName("each strength belongs to the right motor")
    void motors() {
        // Right grip, left grip, right trigger, left trigger
        assertEquals(new Profile(1, false, 20, 10, 40, 30),
                PadInfo.parse(raw(new int[]{0, 10, 20, 30, 40}, FULL, FULL)).profiles().get(0));
    }

    @Test
    @DisplayName("a profile without an answer is left out, and the others keep their number")
    void missingAnswer() {
        assertEquals(List.of(1, 3), PadInfo.parse(raw(FULL, SILENT, FULL)).profiles().stream()
                .map(Profile::number).toList());
        assertTrue(PadInfo.parse(raw(SILENT, SILENT, SILENT)).profiles().isEmpty());
    }

    @Test
    @DisplayName("a pad that has said nothing, or a wrong length, gives no details")
    void nothing() {
        int[] silent = new int[PadInfo.RAW_LENGTH];
        Arrays.fill(silent, -1);
        for (int[] raw : new int[][]{silent, null, new int[3]}) {
            assertNull(PadInfo.parse(raw).firmware());
            assertTrue(PadInfo.parse(raw).profiles().isEmpty());
        }
    }
}
