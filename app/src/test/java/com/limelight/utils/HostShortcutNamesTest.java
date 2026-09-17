package com.limelight.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for when a host's launcher shortcut is written again.
 *
 * <p>Writing too often costs three round trips into system_server per host every 1.5 s. Writing
 * too rarely is worse and silent: the shortcut of a host that was removed and added back stays
 * disabled in the launcher.
 */
class HostShortcutNamesTest {

    private final HostShortcutNames names = new HostShortcutNames();

    @Test
    void writesOncePerHost() {
        assertTrue(names.needsWrite("uuid-a", "Desk"));
        assertFalse(names.needsWrite("uuid-a", "Desk"));
        assertFalse(names.needsWrite("uuid-a", "Desk"));
    }

    @Test
    void writesAgainWhenTheHostIsRenamed() {
        names.needsWrite("uuid-a", "Desk");
        assertTrue(names.needsWrite("uuid-a", "Office"));
        assertFalse(names.needsWrite("uuid-a", "Office"));
    }

    @Test
    void hostsWithTheSameNameAreSeparate() {
        names.needsWrite("uuid-a", "Desk");
        assertTrue(names.needsWrite("uuid-b", "Desk"));
    }

    @Test
    void writesAgainAfterTheShortcutWasDisabled() {
        names.needsWrite("uuid-a", "Desk");
        names.needsWrite("uuid-b", "Couch");
        names.forget("uuid-a");
        assertTrue(names.needsWrite("uuid-a", "Desk"));
        assertFalse(names.needsWrite("uuid-b", "Couch"));
    }
}
