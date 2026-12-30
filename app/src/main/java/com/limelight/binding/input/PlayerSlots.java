package com.limelight.binding.input;

/**
 * Which player numbers are in use.
 *
 * <p>The host was told at launch how many pads to expect, and those numbers count as present until a
 * pad takes them, so that it does not see them leave before they have been used.
 *
 * <p>The methods that change anything need the caller's lock. {@link #mask} may be read from any
 * thread; it is part of every controller packet.
 */
final class PlayerSlots {

    /** Limited by the bits in the mask that the host gets. */
    static final int MAX_PLAYERS = 16;
    static final int NONE = -1;

    private volatile int taken;
    private volatile int expected;

    /** @param expectedMask one bit per pad that was attached when the stream was launched */
    PlayerSlots(short expectedMask) {
        this.expected = expectedMask & 0xFFFF;
    }

    /** @return the lowest free number, now taken, or {@link #NONE} */
    int take() {
        for (int number = 0; number < MAX_PLAYERS; number++) {
            if ((taken & (1 << number)) == 0) {
                // In this order, so that the number never looks absent in between
                taken |= 1 << number;
                expected &= ~(1 << number);
                return number;
            }
        }
        return NONE;
    }

    void release(int number) {
        taken &= ~(1 << number);
    }

    /** @return one bit per player that is present, as the host expects it */
    short mask() {
        // The other way round than take() writes them. Reading taken first could miss a number that
        // moves from expected to taken in between.
        int stillExpected = expected;
        return (short) (taken | stillExpected);
    }
}
