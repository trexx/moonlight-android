package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for the size asked of the decoder after a frame did not fit. */
class InputBufferSizingTest {

    private static final int MIB = 1024 * 1024;

    @Test
    @DisplayName("asks for a quarter more than the frame needs")
    void asksForHeadroom() {
        assertEquals(1_250_000, InputBufferSizing.nextRequest(1_000_000, 0));
    }

    @Test
    @DisplayName("asks for more again if a later frame is larger still")
    void asksAgainForALargerFrame() {
        int first = InputBufferSizing.nextRequest(MIB, 0);
        int second = InputBufferSizing.nextRequest(first + 1, first);
        assertTrue(second > first);
    }

    @Test
    @DisplayName("gives up when the codec was asked for enough and still had too little")
    void givesUpWhenIgnored() {
        int request = InputBufferSizing.nextRequest(MIB, 0);
        assertEquals(InputBufferSizing.GIVE_UP, InputBufferSizing.nextRequest(MIB, request));
        assertEquals(InputBufferSizing.GIVE_UP, InputBufferSizing.nextRequest(request, request));
    }

    @Test
    @DisplayName("never asks for more than the limit, and gives up beyond it")
    void respectsTheLimit() {
        assertEquals(InputBufferSizing.MAX_REQUEST,
                InputBufferSizing.nextRequest(InputBufferSizing.MAX_REQUEST - 1, 0));
        assertEquals(InputBufferSizing.GIVE_UP,
                InputBufferSizing.nextRequest(InputBufferSizing.MAX_REQUEST + 1, 0));
        assertEquals(InputBufferSizing.GIVE_UP, InputBufferSizing.nextRequest(Integer.MAX_VALUE, 0));
    }

    @Test
    @DisplayName("restarts a codec that ignores the request only once")
    void terminates() {
        int needed = 3 * MIB;
        int requested = 0;
        int restarts = 0;
        while ((requested = InputBufferSizing.nextRequest(needed, requested)) != InputBufferSizing.GIVE_UP) {
            restarts++;
        }
        assertEquals(1, restarts);
    }
}
