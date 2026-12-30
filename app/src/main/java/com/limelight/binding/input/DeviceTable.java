package com.limelight.binding.input;

import java.util.Arrays;

/**
 * The attached controllers by device ID, readable from any thread.
 *
 * <p>The main thread, every USB driver's reader thread and the host's control thread all go through
 * the table, some at a pad's report rate, while pads come and go. A {@code SparseArray} is not safe
 * for that: it moves its entries on removal, and even {@code size()} may. Here every change makes a
 * new array and readers keep the one they started with, so reading takes no lock and no allocation.
 */
final class DeviceTable<T> {

    /** The table at one moment. */
    static final class Snapshot<T> {
        private final int[] ids;
        private final Object[] devices;

        private Snapshot(int[] ids, Object[] devices) {
            this.ids = ids;
            this.devices = devices;
        }

        int size() {
            return ids.length;
        }

        @SuppressWarnings("unchecked")
        T valueAt(int index) {
            return (T) devices[index];
        }

        private int indexOf(int id) {
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] == id) {
                    return i;
                }
            }
            return -1;
        }
    }

    private volatile Snapshot<T> snapshot = new Snapshot<>(new int[0], new Object[0]);

    /** @return the table as it is now. Take it once per loop. */
    Snapshot<T> snapshot() {
        return snapshot;
    }

    /** @return the device with this ID, or null */
    T get(int id) {
        Snapshot<T> current = snapshot;
        int index = current.indexOf(id);
        return index < 0 ? null : current.valueAt(index);
    }

    /** Adds a device, or replaces the one with this ID. */
    synchronized void put(int id, T device) {
        Snapshot<T> old = snapshot;
        int index = old.indexOf(id);
        int size = index < 0 ? old.size() + 1 : old.size();
        if (index < 0) {
            index = old.size();
        }

        int[] ids = Arrays.copyOf(old.ids, size);
        Object[] devices = Arrays.copyOf(old.devices, size);
        ids[index] = id;
        devices[index] = device;
        snapshot = new Snapshot<>(ids, devices);
    }

    /** Does nothing if there is no such device. */
    synchronized void remove(int id) {
        Snapshot<T> old = snapshot;
        int index = old.indexOf(id);
        if (index < 0) {
            return;
        }

        int[] ids = new int[old.size() - 1];
        Object[] devices = new Object[ids.length];
        System.arraycopy(old.ids, 0, ids, 0, index);
        System.arraycopy(old.ids, index + 1, ids, index, ids.length - index);
        System.arraycopy(old.devices, 0, devices, 0, index);
        System.arraycopy(old.devices, index + 1, devices, index, ids.length - index);
        snapshot = new Snapshot<>(ids, devices);
    }
}
