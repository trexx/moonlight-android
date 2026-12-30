package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the check that asks for an IDR frame when the decoder goes silent.
 *
 * <p>Missing a stall leaves the picture frozen. Seeing one that is not there costs a healthy stream
 * its picture until the IDR frame arrives, so most of these are streams that must be left alone.
 */
class DecoderStallDetectorTest {

    private static final long FRAME_US = 16_667;

    private final DecoderStallDetector detector = new DecoderStallDetector();
    private int framesOut;
    private long nowUs = 1_000_000;

    /** Submits P-frames at 60 fps until a stall is reported, and returns how long that took. */
    private long microsecondsUntilStall(long limitUs) {
        long start = nowUs;
        while (nowUs - start <= limitUs) {
            if (detector.isStalled(framesOut, false, nowUs)) {
                return nowUs - start;
            }
            nowUs += FRAME_US;
        }
        return -1;
    }

    private void submitIdrFrame() {
        assertFalse(detector.isStalled(framesOut, true, nowUs));
        nowUs += FRAME_US;
    }

    @Test
    @DisplayName("stays quiet while every frame comes back")
    void healthyStream() {
        for (int i = 0; i < 36_000; i++) {
            assertFalse(detector.isStalled(framesOut, i == 0, nowUs));
            framesOut++;
            nowUs += FRAME_US;
        }
    }

    @Test
    @DisplayName("stays quiet while a decoder holds several frames and returns them in order")
    void deepPipeline() {
        for (int i = 0; i < 1_000; i++) {
            framesOut = Math.max(0, i - 6);
            assertFalse(detector.isStalled(framesOut, i == 0, nowUs));
            nowUs += FRAME_US;
        }
    }

    @Test
    @DisplayName("reports a decoder that goes silent about half a second later")
    void reportsSilence() {
        submitIdrFrame();
        framesOut = 1;
        long waited = microsecondsUntilStall(2_000_000);
        assertTrue(waited >= DecoderStallDetector.FIRST_WAIT_US, "too early: " + waited);
        assertTrue(waited < DecoderStallDetector.FIRST_WAIT_US + 2 * FRAME_US, "too late: " + waited);
    }

    @Test
    @DisplayName("reports a decoder that never returns its first frame")
    void reportsSilenceFromTheStart() {
        submitIdrFrame();
        assertTrue(microsecondsUntilStall(2_000_000) > 0);
    }

    @Test
    @DisplayName("does not count a pause in the stream as silence")
    void pauseBetweenFrames() {
        // A static picture: the decoder still holds one frame, and the next is five seconds away
        submitIdrFrame();
        framesOut = 0;
        for (int i = 0; i < DecoderStallDetector.MIN_FRAMES - 1; i++) {
            nowUs += 5_000_000;
            assertFalse(detector.isStalled(framesOut, false, nowUs), "frame " + i);
        }
    }

    @Test
    @DisplayName("measures the silence from the last frame returned, not from the stream's start")
    void anyOutputStartsTheWaitAgain() {
        submitIdrFrame();
        for (int i = 0; i < 50; i++) {
            // One frame returned every 400 ms: a slow decoder, but not a silent one
            framesOut++;
            for (int f = 0; f < 24; f++) {
                assertFalse(detector.isStalled(framesOut, false, nowUs));
                nowUs += FRAME_US;
            }
        }
    }

    @Test
    @DisplayName("lets an IDR frame through and gives it a fresh wait")
    void idrFrameIsNeverHeldBack() {
        submitIdrFrame();
        nowUs += 10_000_000;
        for (int i = 0; i < DecoderStallDetector.MIN_FRAMES * 2; i++) {
            assertFalse(detector.isStalled(framesOut, true, nowUs));
            nowUs += 10_000_000;
        }
    }

    @Test
    @DisplayName("waits twice as long after each request that changes nothing, up to four seconds")
    void backsOff() {
        long[] expectedMs = {500, 1_000, 2_000, 4_000, 4_000, 4_000};
        for (long expected : expectedMs) {
            submitIdrFrame();
            long waitedUs = microsecondsUntilStall(10_000_000);
            assertEquals(expected / 100.0, waitedUs / 100_000.0, 0.5);
        }
    }

    @Test
    @DisplayName("goes back to half a second once the decoder has answered")
    void backOffEndsWithTheStall() {
        for (int i = 0; i < 4; i++) {
            submitIdrFrame();
            microsecondsUntilStall(10_000_000);
        }

        submitIdrFrame();
        framesOut++;
        assertEquals(5.0, microsecondsUntilStall(10_000_000) / 100_000.0, 0.5);
    }

    @Test
    @DisplayName("reports a stall once, not on every frame after it")
    void reportsOnce() {
        submitIdrFrame();
        assertTrue(microsecondsUntilStall(2_000_000) > 0);
        nowUs += FRAME_US;
        assertFalse(detector.isStalled(framesOut, false, nowUs));
    }
}
