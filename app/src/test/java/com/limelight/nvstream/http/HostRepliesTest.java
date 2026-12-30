package com.limelight.nvstream.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Tests for the parts of a pairing reply that used to crash the app when they were malformed. */
class HostRepliesTest {

    @Test
    @DisplayName("hexadecimal text is read in either case")
    void hex() {
        assertArrayEquals(new byte[] {0, 0x7f, (byte) 0xff, (byte) 0xab}, HostReplies.parseHex("007fFFaB", 0));
        assertArrayEquals(new byte[0], HostReplies.parseHex("", 0));
    }

    @Test
    @DisplayName("text that is not whole hexadecimal bytes is refused")
    void badHex() {
        assertNull(HostReplies.parseHex(null, 0));
        assertNull(HostReplies.parseHex("123", 0));
        assertNull(HostReplies.parseHex("0g", 0));
        assertNull(HostReplies.parseHex("g0", 0));
        assertNull(HostReplies.parseHex(" 1", 0));
    }

    @Test
    @DisplayName("a value shorter than it has to be is refused")
    void shortHex() {
        assertArrayEquals(new byte[] {1, 2}, HostReplies.parseHex("0102", 2));
        assertNull(HostReplies.parseHex("0102", 3));
        assertNull(HostReplies.parseHex("", 1));
    }

    @Test
    @DisplayName("a version has four numbers, and Sunshine's last one is negative")
    void version() {
        assertArrayEquals(new int[] {7, 1, 431, -1}, HostReplies.parseVersion("7.1.431.-1"));
    }

    @Test
    @DisplayName("any other version is refused")
    void badVersion() {
        assertNull(HostReplies.parseVersion(null));
        assertNull(HostReplies.parseVersion(""));
        assertNull(HostReplies.parseVersion("7.1.431"));
        assertNull(HostReplies.parseVersion("7.1.431.0.0"));
        assertNull(HostReplies.parseVersion("7.1.x.0"));
        assertNull(HostReplies.parseVersion("7.1..0"));
    }
}
