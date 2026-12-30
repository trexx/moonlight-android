package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for what is remembered of a host's HDR metadata from one stream to the next. */
class HdrMetadataMemoryTest {

    /** As long as common-c's structure. */
    private static byte[] metadata(int seed) {
        byte[] bytes = new byte[26];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (seed + i * 37);
        }
        return bytes;
    }

    @Test
    @DisplayName("the second stream starts with what the first one was told")
    void remembersAcrossStreams() {
        HdrMetadataMemory first = new HdrMetadataMemory(null);
        assertNull(first.expected());
        assertTrue(first.onAnnouncement(true, metadata(1)));

        HdrMetadataMemory second = new HdrMetadataMemory(first.toStore());
        assertArrayEquals(metadata(1), second.expected());
        assertFalse(second.onAnnouncement(true, metadata(1)), "nothing new to store");
    }

    @Test
    @DisplayName("replaces what it had when the host's display changed")
    void replaces() {
        HdrMetadataMemory memory = new HdrMetadataMemory(HdrMetadataMemory.encode(metadata(1)));
        assertTrue(memory.onAnnouncement(true, metadata(2)));
        assertEquals(HdrMetadataMemory.encode(metadata(2)), memory.toStore());
    }

    @Test
    @DisplayName("forgets a host that starts with HDR off")
    void forgetsWhenOff() {
        HdrMetadataMemory memory = new HdrMetadataMemory(HdrMetadataMemory.encode(metadata(1)));
        assertTrue(memory.onAnnouncement(false, null));
        assertNull(memory.toStore());
    }

    @Test
    @DisplayName("does not remember a host that announces off and then on")
    void ignoresLaterAnnouncements() {
        HdrMetadataMemory memory = new HdrMetadataMemory(null);
        assertFalse(memory.onAnnouncement(false, null));
        assertFalse(memory.onAnnouncement(true, metadata(1)));
        assertNull(memory.toStore());
    }

    @Test
    @DisplayName("keeps the first announcement when HDR is switched off later in the stream")
    void keepsTheFirst() {
        HdrMetadataMemory memory = new HdrMetadataMemory(null);
        assertTrue(memory.onAnnouncement(true, metadata(1)));
        assertFalse(memory.onAnnouncement(false, null));
        assertFalse(memory.onAnnouncement(true, metadata(2)));
        assertEquals(HdrMetadataMemory.encode(metadata(1)), memory.toStore());
    }

    @Test
    @DisplayName("a host that enables HDR without metadata is not remembered")
    void noMetadata() {
        HdrMetadataMemory memory = new HdrMetadataMemory(null);
        assertFalse(memory.onAnnouncement(true, null));
        assertNull(memory.toStore());

        memory = new HdrMetadataMemory(null);
        assertFalse(memory.onAnnouncement(true, new byte[HdrMetadataMemory.MIN_LENGTH - 1]));
        assertNull(memory.toStore());
    }

    @Test
    @DisplayName("every byte value survives being stored")
    void everyByteValue() {
        for (int value = 0; value < 256; value++) {
            byte[] bytes = new byte[HdrMetadataMemory.MIN_LENGTH];
            Arrays.fill(bytes, (byte) value);
            assertArrayEquals(bytes, HdrMetadataMemory.decode(HdrMetadataMemory.encode(bytes)));
        }
    }

    @Test
    @DisplayName("damaged text is treated as nothing stored")
    void damagedText() {
        String good = HdrMetadataMemory.encode(metadata(1));
        assertNull(HdrMetadataMemory.decode(""));
        assertNull(HdrMetadataMemory.decode(good.substring(1)));
        assertNull(HdrMetadataMemory.decode(good.substring(0, 10)));
        assertNull(HdrMetadataMemory.decode("zz" + good.substring(2)));
        assertNull(HdrMetadataMemory.decode(good.repeat(10)));
    }
}
