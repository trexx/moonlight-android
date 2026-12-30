package com.limelight.utils;

import java.util.HashMap;
import java.util.Map;

/**
 * Remembers which host name each host's launcher shortcut was last written with, so that
 * {@link ShortcutHelper} can skip rewriting it on every poll.
 *
 * <p>Split from {@code ShortcutHelper}, which needs an {@code Activity}, so the one rule that is
 * easy to get wrong can be tested: a shortcut that has been disabled must be written again when its
 * host comes back, because only a write enables it.
 *
 * <p>Synchronised because every host is polled on its own thread, while hosts are removed on the UI
 * thread.
 */
final class HostShortcutNames {

    private final Map<String, String> namesByUuid = new HashMap<>();

    /**
     * Records {@code name} as written for this host.
     *
     * @return true if the shortcut has to be written: nothing was written yet this session, the
     *         name changed, or the shortcut was disabled since
     */
    synchronized boolean needsWrite(String uuid, String name) {
        return !name.equals(namesByUuid.put(uuid, name));
    }

    /** Forgets a host whose shortcut has been disabled, so the next report writes it again. */
    synchronized void forget(String uuid) {
        namesByUuid.remove(uuid);
    }
}
