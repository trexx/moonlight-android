package com.limelight.binding.input;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class KeyLocationTableTest {

    // Real KeyEvent values; the platform's KEYCODE_UNKNOWN is 0.
    private static final int UNKNOWN = 0;
    private static final int KEYCODE_A = 29;
    private static final int KEYCODE_Q = 45;
    private static final int KEYCODE_W = 51;
    private static final int KEYCODE_Z = 54;
    private static final int MAX_KEY_CODE = 320;

    @Test
    void qwertyMapsEveryKeyToItself() {
        int[] table = KeyLocationTable.build(MAX_KEY_CODE, location -> location);

        assertEquals(KEYCODE_A, KeyLocationTable.lookup(table, KEYCODE_A));
        assertEquals(KEYCODE_Q, KeyLocationTable.lookup(table, KEYCODE_Q));
        assertEquals(MAX_KEY_CODE, KeyLocationTable.lookup(table, MAX_KEY_CODE));
    }

    @Test
    void azertyResolvesToTheQwertyKeyAtTheSameLocation() {
        // On AZERTY the key at QWERTY's Q location produces A, and at W produces Z. The host
        // assumes QWERTY, so the A the keyboard sends must go out as Q.
        int[] table = KeyLocationTable.build(MAX_KEY_CODE, location -> switch (location) {
            case KEYCODE_Q -> KEYCODE_A;
            case KEYCODE_A -> KEYCODE_Q;
            case KEYCODE_W -> KEYCODE_Z;
            case KEYCODE_Z -> KEYCODE_W;
            default -> location;
        });

        assertEquals(KEYCODE_Q, KeyLocationTable.lookup(table, KEYCODE_A));
        assertEquals(KEYCODE_A, KeyLocationTable.lookup(table, KEYCODE_Q));
        assertEquals(KEYCODE_W, KeyLocationTable.lookup(table, KEYCODE_Z));
    }

    @Test
    void aKeycodeAboveTheMaximumIsDroppedInsteadOfIndexingPastTheTable() {
        // A vendor layout answered with a keycode above getMaxKeyCode(), and the write indexed
        // past the end of the table: ArrayIndexOutOfBoundsException from Game.onCreate().
        int[] table = KeyLocationTable.build(MAX_KEY_CODE,
                location -> location == KEYCODE_A ? MAX_KEY_CODE + 1 : location);

        assertEquals(MAX_KEY_CODE + 1, table.length);
        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, MAX_KEY_CODE + 1));
        assertEquals(KEYCODE_Q, KeyLocationTable.lookup(table, KEYCODE_Q), "other keys still map");
    }

    @Test
    void aNegativeKeycodeIsDroppedToo() {
        int[] table = KeyLocationTable.build(MAX_KEY_CODE, location -> location == KEYCODE_A ? -5 : location);

        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, -5));
        assertEquals(KEYCODE_Q, KeyLocationTable.lookup(table, KEYCODE_Q));
    }

    @Test
    void aLocationWithNoKeycodeDoesNotClaimTheUnknownSlot() {
        // Locations the layout has no key for answer KEYCODE_UNKNOWN. If the last of them wrote
        // its location into slot 0, an unknown key would look up as a real QWERTY key.
        int[] table = KeyLocationTable.build(MAX_KEY_CODE, location -> location < 10 ? UNKNOWN : location);

        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, UNKNOWN));
        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, 5));
    }

    @Test
    void lookupsOutsideTheTableAreUnknown() {
        int[] table = KeyLocationTable.build(MAX_KEY_CODE, location -> location);

        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, MAX_KEY_CODE + 1));
        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, Integer.MAX_VALUE));
        assertEquals(UNKNOWN, KeyLocationTable.lookup(table, -1));
    }
}
