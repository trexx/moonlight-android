package com.limelight.binding.video;

/**
 * How wide a display mode may be chosen for a stream.
 *
 * <p>Many TVs offer 4096x2160 next to 3840x2160. That is not the panel's own size, so the TV scales it
 * or cuts off the sides, and {@code Game} used to end up on it for a 4K stream: it goes through the
 * modes in the order Android lists them, and 4096x2160 has the right refresh rate and is no smaller.
 *
 * <p>Pure and JVM-testable.
 */
public final class DisplayModeLimit {

    private static final int UHD = 3840;
    private static final int DCI_4K = 4096;

    private DisplayModeLimit() {
    }

    /**
     * @param streamWidth  the width of the stream
     * @param currentWidth the width of the mode the display is in. If the user runs it at 4096 there is
     *                     no reason to refuse that, and only the refresh rate may have to change.
     * @return the widest mode to consider
     */
    public static int widest(int streamWidth, int currentWidth) {
        if (streamWidth > DCI_4K) {
            return Integer.MAX_VALUE;
        }
        boolean currentIsDci = currentWidth > UHD && currentWidth <= DCI_4K;
        return streamWidth > UHD || currentIsDci ? DCI_4K : UHD;
    }
}
