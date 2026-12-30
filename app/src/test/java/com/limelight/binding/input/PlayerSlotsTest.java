package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for the player numbers given to pads and the mask the host gets. */
class PlayerSlotsTest {

    @Test
    @DisplayName("gives the lowest free number, and a released one again")
    void lowestFree() {
        PlayerSlots slots = new PlayerSlots((short) 0);
        assertEquals(0, slots.take());
        assertEquals(1, slots.take());
        assertEquals(2, slots.take());
        slots.release(1);
        assertEquals(1, slots.take());
        assertEquals(3, slots.take());
    }

    @Test
    @DisplayName("an expected pad is present until its number was taken and released")
    void expected() {
        PlayerSlots slots = new PlayerSlots((short) 0b11);
        assertEquals(0b11, slots.mask());
        slots.take();
        assertEquals(0b11, slots.mask());
        slots.release(0);
        assertEquals(0b10, slots.mask());
    }

    @Test
    @DisplayName("the sixteenth player is the last one")
    void full() {
        PlayerSlots slots = new PlayerSlots((short) 0);
        for (int i = 0; i < PlayerSlots.MAX_PLAYERS; i++) {
            assertEquals(i, slots.take());
        }
        assertEquals((short) 0xFFFF, slots.mask());
        assertEquals(PlayerSlots.NONE, slots.take());
    }
}
