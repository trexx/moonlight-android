package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for how short button taps are kept long enough for a game to see. */
class TapQueueTest {

    private final TapQueue<String> queue = new TapQueue<>();

    @Test
    @DisplayName("a normal press goes straight through")
    void normalPress() {
        assertFalse(queue.offerPress("down", 0));
        assertFalse(queue.offerRelease("up", 0, 25, 25));
        assertTrue(queue.isEmpty());
    }

    @Test
    @DisplayName("the release of a short tap waits for the rest of the hold")
    void shortTap() {
        queue.offerPress("down", 100);
        assertTrue(queue.offerRelease("up", 100, 110, 110));
        assertEquals(125, queue.nextTime());
        assertNull(queue.poll(124));
        assertEquals("up", queue.poll(125));
        assertTrue(queue.isEmpty());
    }

    @Test
    @DisplayName("a late delivery does not shorten the hold")
    void lateDelivery() {
        // Both events took 40 ms to get here
        queue.offerPress("down", 140);
        assertTrue(queue.offerRelease("up", 100, 110, 150));
        assertEquals(165, queue.nextTime());
    }

    @Test
    @DisplayName("a fast double tap stays two taps, each held for the minimum")
    void doubleTap() {
        queue.offerPress("down1", 0);
        assertTrue(queue.offerRelease("up1", 0, 10, 10));
        assertTrue(queue.offerPress("down2", 15));
        assertTrue(queue.offerRelease("up2", 15, 22, 22));

        assertEquals("up1", queue.poll(25));
        assertEquals("down2", queue.poll(25));
        assertNull(queue.poll(25));
        // Pressed at 25 on the host, 10 ms later than it was
        assertEquals(50, queue.nextTime());
        assertEquals("up2", queue.poll(50));
        assertNull(queue.poll(50));
    }

    @Test
    @DisplayName("a press that waited is held for the minimum even if its release comes later")
    void delayedPressLongHold() {
        queue.offerPress("down1", 0);
        queue.offerRelease("up1", 0, 1, 1);
        queue.offerPress("down2", 2);
        queue.poll(25);
        queue.poll(25);
        // 28 ms by the events, but only 5 since the host saw it
        assertTrue(queue.offerRelease("up2", 2, 30, 30));
        assertEquals(50, queue.nextTime());
    }

    @Test
    @DisplayName("the next press that does not wait forgets the delay")
    void delayIsForgotten() {
        queue.offerPress("down1", 0);
        queue.offerRelease("up1", 0, 1, 1);
        queue.offerPress("down2", 2);
        queue.poll(25);
        queue.poll(25);
        queue.offerRelease("up2", 2, 100, 100);

        assertFalse(queue.offerPress("down3", 200));
        assertFalse(queue.offerRelease("up3", 200, 225, 225));
    }

    @Test
    @DisplayName("a third button does not cut the hold of a press that waited")
    void thirdButton() {
        queue.offerPress("x down", 0);
        queue.offerRelease("x up", 0, 5, 5);
        queue.offerPress("a down", 10);
        queue.poll(25);
        queue.poll(25);
        // Nothing waits any more, so this one goes straight through
        assertFalse(queue.offerPress("b down", 30));
        assertTrue(queue.offerRelease("a up", 10, 36, 36));
        assertEquals(50, queue.nextTime());
    }

    @Test
    @DisplayName("a button held since long before is let go at once")
    void longHold() {
        queue.offerPress("a down", 0);
        queue.offerPress("x down", 1000);
        queue.offerRelease("x up", 1000, 1005, 1005);
        queue.offerPress("y down", 1010);
        queue.poll(1025);
        queue.poll(1025);
        assertFalse(queue.offerRelease("a up", 0, 1030, 1030));
    }

    @Test
    @DisplayName("another button's events keep their order behind a waiting release")
    void otherButtons() {
        queue.offerPress("a down", 0);
        queue.offerRelease("a up", 0, 5, 5);
        assertTrue(queue.offerPress("b down", 8));
        assertTrue(queue.offerRelease("c up", -500, 9, 9));
        assertEquals("a up", queue.poll(25));
        assertEquals("b down", queue.poll(25));
        assertEquals("c up", queue.poll(25));
    }

    @Test
    @DisplayName("a full queue takes no more, and can be emptied early in order")
    void full() {
        queue.offerPress("down", 0);
        assertTrue(queue.offerRelease("0", 0, 1, 1));
        for (int i = 1; i < TapQueue.CAPACITY; i++) {
            assertFalse(queue.isFull());
            assertTrue(queue.offerPress("" + i, 2));
        }
        assertTrue(queue.isFull());
        assertFalse(queue.offerPress("too many", 3));
        for (int i = 0; i < TapQueue.CAPACITY; i++) {
            assertEquals("" + i, queue.pollEarly(3));
        }
        assertNull(queue.pollEarly(3));
    }
}
