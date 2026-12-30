package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Tests for the controller table that several threads read while pads come and go. */
class DeviceTableTest {

    private final DeviceTable<String> table = new DeviceTable<>();

    @Test
    @DisplayName("finds, replaces and removes by ID, and keeps the order")
    void putGetRemove() {
        table.put(7, "a");
        table.put(-1, "b");
        table.put(3, "c");
        table.put(-1, "B");
        assertEquals("B", table.get(-1));

        table.remove(7);
        table.remove(99);
        assertNull(table.get(7));

        DeviceTable.Snapshot<String> snapshot = table.snapshot();
        assertEquals(2, snapshot.size());
        assertEquals("B", snapshot.valueAt(0));
        assertEquals("c", snapshot.valueAt(1));
    }

    @Test
    @DisplayName("a loop under way keeps the devices it started with")
    void snapshotStays() {
        table.put(1, "a");
        table.put(2, "b");
        DeviceTable.Snapshot<String> snapshot = table.snapshot();

        table.remove(1);
        table.put(3, "c");
        assertEquals(2, snapshot.size());
        assertEquals("a", snapshot.valueAt(0));
        assertEquals("b", snapshot.valueAt(1));
    }

    @Test
    @DisplayName("reading while another thread changes it never sees a hole")
    void concurrent() throws InterruptedException {
        AtomicBoolean done = new AtomicBoolean();
        AtomicBoolean failed = new AtomicBoolean();
        table.put(1, "always");

        Thread reader = new Thread(() -> {
            while (!done.get()) {
                DeviceTable.Snapshot<String> snapshot = table.snapshot();
                for (int i = 0; i < snapshot.size(); i++) {
                    if (snapshot.valueAt(i) == null) {
                        failed.set(true);
                    }
                }
                if (table.get(1) == null) {
                    failed.set(true);
                }
            }
        });
        reader.start();
        for (int i = 0; i < 20_000; i++) {
            table.put(2 + i % 3, "other");
            table.remove(2 + (i + 1) % 3);
        }
        done.set(true);
        reader.join();
        assertFalse(failed.get());
    }
}
