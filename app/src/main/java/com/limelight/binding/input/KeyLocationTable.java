package com.limelight.binding.input;

import android.view.KeyEvent;

import java.util.Arrays;
import java.util.function.IntUnaryOperator;

/**
 * The table behind {@code KeyboardTranslator}'s layout mapping: for each keycode a keyboard
 * produces, the QWERTY keycode at the same physical location.
 *
 * <p>Built by asking the device which keycode each QWERTY location produces
 * ({@code InputDevice.getKeyCodeForKeyLocation()}, API 33, so the Homatics only) and inverting
 * that. A vendor keyboard layout can answer with a keycode above {@code KeyEvent.getMaxKeyCode()},
 * which indexed past the end of the table and crashed {@code Game.onCreate()} with an
 * {@code ArrayIndexOutOfBoundsException}. Such a key is dropped. The lookup already treated it as
 * unknown, so nothing that could be looked up changes. Negative keycodes are dropped by the same
 * bound: no layout is known to return one, but the table is indexed by whatever the layout returns.
 *
 * <p>Split out so it can be tested on a JVM: {@code KeyboardTranslator} needs an
 * {@code InputDevice} to ask. {@code KeyEvent.KEYCODE_UNKNOWN} is a compile-time constant, so
 * using it here loads nothing from the stubbed android.jar.
 *
 * <p>Latency: {@link #build} runs once per keyboard when the stream starts. {@link #lookup} runs
 * once per key event, not per frame: two compares and an array read, with no allocation.
 */
final class KeyLocationTable {

    private KeyLocationTable() {
    }

    /**
     * @param maxKeyCode the highest keycode the platform defines, {@code KeyEvent.getMaxKeyCode()}
     * @param keyCodeForLocation the keycode the keyboard produces at a QWERTY key's location
     * @return a table indexed by the keyboard's keycode, holding the QWERTY keycode, or
     *         {@code KEYCODE_UNKNOWN} where the layout does not produce that keycode
     */
    static int[] build(int maxKeyCode, IntUnaryOperator keyCodeForLocation) {
        int[] table = new int[maxKeyCode + 1];

        // Any unmatched keycodes are treated as unknown
        Arrays.fill(table, KeyEvent.KEYCODE_UNKNOWN);

        for (int location = 0; location <= maxKeyCode; location++) {
            int deviceKeyCode = keyCodeForLocation.applyAsInt(location);
            if (isInTable(table, deviceKeyCode)) {
                table[deviceKeyCode] = location;
            }
        }
        return table;
    }

    /**
     * @return the QWERTY keycode the keyboard's {@code deviceKeyCode} corresponds to, or
     *         {@code KEYCODE_UNKNOWN} if the layout does not move this key
     */
    static int lookup(int[] table, int deviceKeyCode) {
        return isInTable(table, deviceKeyCode) ? table[deviceKeyCode] : KeyEvent.KEYCODE_UNKNOWN;
    }

    // KEYCODE_UNKNOWN is 0, so this also excludes it, which build() relies on: a location the
    // layout has no keycode for must not overwrite slot 0.
    private static boolean isInTable(int[] table, int keyCode) {
        return keyCode > KeyEvent.KEYCODE_UNKNOWN && keyCode < table.length;
    }
}
