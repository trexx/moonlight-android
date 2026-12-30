package com.limelight.nvstream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.Semaphore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for which connection may use moonlight-core, and who gives it back. */
@Timeout(10)
class ConnectionSlotTest {

    private final Semaphore core = new Semaphore(1);
    private final ConnectionSlot slot = new ConnectionSlot(core);

    @Test
    @DisplayName("a connection holds the core until it is released")
    void normalLife() throws InterruptedException {
        assertTrue(slot.acquire());
        assertTrue(slot.isHeld());
        assertEquals(0, core.availablePermits());
        assertTrue(slot.stop());
        assertEquals(0, core.availablePermits());
        slot.release();
        assertFalse(slot.isHeld());
        assertEquals(1, core.availablePermits());
    }

    @Test
    @DisplayName("a connection stopped before it got the core never gets it")
    void stoppedFirst() throws InterruptedException {
        assertFalse(slot.stop());
        assertTrue(slot.isStopped());
        assertFalse(slot.acquire());
        assertEquals(1, core.availablePermits());
    }

    @Test
    @DisplayName("releasing twice, or without holding it, lets nobody extra in")
    void releaseIsExact() throws InterruptedException {
        slot.release();
        assertEquals(1, core.availablePermits());
        slot.acquire();
        slot.release();
        slot.release();
        assertEquals(1, core.availablePermits());
    }

    @Test
    @DisplayName("the next connection waits for the one before")
    void nextWaits() throws InterruptedException {
        slot.acquire();
        ConnectionSlot next = new ConnectionSlot(core);
        boolean[] acquired = {false};
        Thread thread = new Thread(() -> {
            try {
                acquired[0] = next.acquire();
            } catch (InterruptedException e) {
                // Leaves acquired false, which fails the test
            }
        });
        thread.start();
        thread.join(50);
        assertTrue(thread.isAlive());

        slot.release();
        thread.join();
        assertTrue(acquired[0]);
    }

    @Test
    @DisplayName("stopping ends a pause at once")
    void stopEndsSleep() throws InterruptedException {
        Thread thread = new Thread(() -> {
            try {
                slot.sleep(3_600_000);
            } catch (InterruptedException e) {
                // Ends too
            }
        });
        thread.start();
        // Stopping before the pause has begun would not show that it can be cut short
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            Thread.sleep(1);
        }
        slot.stop();
        thread.join();
        // And there is none after that
        slot.sleep(3_600_000);
    }

    @Test
    @DisplayName("an undisturbed pause lasts its time")
    void sleepLasts() throws InterruptedException {
        long start = System.nanoTime();
        slot.sleep(20);
        assertTrue(System.nanoTime() - start >= 20_000_000);
    }
}
