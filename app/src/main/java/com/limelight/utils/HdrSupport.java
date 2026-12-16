package com.limelight.utils;

import android.view.Display;

/**
 * Whether the display can show an HDR10 stream: the one test behind both the stream's HDR
 * decision in {@code Game} and whether the settings screen offers the HDR toggle at all.
 *
 * <p>Both used to carry their own copy of the loop. One copy keeps them from disagreeing, which
 * would offer a toggle that the stream then ignores, or hide one that would have worked.
 */
public final class HdrSupport {
    private HdrSupport() {
    }

    /**
     * @return true if the display reports HDR10 among its supported HDR types
     *
     * <p>Reads {@code Display.HdrCapabilities.getSupportedHdrTypes()}, deprecated in API 34 in
     * favour of {@code Display.getMode().getSupportedHdrTypes()}. The old call stays on both boxes.
     * The Shield (API 30) has nothing else. The replacement reports per display mode rather than
     * per display, so switching the Homatics (API 34) to it could change whether HDR is offered
     * there, and that wants checking on the box first (HARDWARE_TESTING §38). One call per stream
     * start and per settings visit.
     */
    @SuppressWarnings("deprecation")
    public static boolean displaySupportsHdr10(Display display) {
        return containsHdr10(display.getHdrCapabilities().getSupportedHdrTypes());
    }

    /**
     * @return true if {@code hdrTypes} includes {@code HDR_TYPE_HDR10}
     *
     * <p>Split out so the decision is testable without a {@code Display}. HDR10 is what the
     * stream's HDR mode sends; a display offering only HLG or Dolby Vision cannot show it.
     */
    static boolean containsHdr10(int[] hdrTypes) {
        for (int hdrType : hdrTypes) {
            if (hdrType == Display.HdrCapabilities.HDR_TYPE_HDR10) {
                return true;
            }
        }
        return false;
    }
}
