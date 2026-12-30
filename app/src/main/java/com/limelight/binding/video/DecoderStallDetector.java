package com.limelight.binding.video;

/**
 * Notices a decoder that keeps accepting frames but has stopped returning any.
 *
 * <p>Nothing else can. Such a decoder throws no exception, and it keeps handing out input buffers, so
 * the hang check on those never fires: the picture freezes while the stream carries on. This is how
 * the Amlogic HEVC decoder fails; see {@link MediaCodecHelper#isKnownBrokenHevcDecoder}. The answer
 * is to ask the host for an IDR frame, which is what cleared the same failure in another project's
 * recordings from a newer Amlogic chip.
 *
 * <p>Asking is all this leads to. It never flushes or restarts the codec, because one project
 * reports that extra flushes reboot similar Amlogic boxes. It never ends the stream either, because
 * output can also stop for a while when nothing is wrong, for example during a display mode switch. Each request that
 * goes unanswered doubles the wait before the next, so a decoder that is beyond help does not make
 * the host send an IDR frame twice a second for the rest of the session.
 *
 * <p>Called once per frame, on the submit thread only. It needs no clock of its own: the caller
 * passes a timestamp the frame already carries. It does not log either; the caller does.
 */
final class DecoderStallDetector {

    /** How long a decoder may stay silent before the first request. */
    static final long FIRST_WAIT_US = 500_000;

    /** The longest wait between requests that get no answer. */
    static final long MAX_WAIT_US = 4_000_000;

    /**
     * How many frames must be waiting for an answer, however long it has been. A host may send only
     * a few frames a second while nothing moves, and a decoder may hold on to several before it
     * returns the first. Neither is a stall.
     */
    static final int MIN_FRAMES = 10;

    private int lastFramesOut;
    private int framesWaiting;
    private long waitStartUs;
    private long waitLimitUs = FIRST_WAIT_US;

    /**
     * Call for each frame before it is submitted.
     *
     * @param framesOut how many frames the decoder has returned so far; only whether it changes
     *                  matters, so frames lost to a codec restart do no harm
     * @param idrFrame  whether this frame is an IDR frame. One is never reported as stalled, since it
     *                  is the cure, and it gets a fresh wait to show that it worked.
     * @param nowUs     any clock in microseconds that does not run backwards
     * @return true if the decoder has stalled. The caller should ask for an IDR frame instead of
     *         submitting this one.
     */
    boolean isStalled(int framesOut, boolean idrFrame, long nowUs) {
        if (framesOut != lastFramesOut) {
            lastFramesOut = framesOut;
            framesWaiting = 0;
            waitLimitUs = FIRST_WAIT_US;
        }

        if (idrFrame || framesWaiting == 0) {
            framesWaiting = 1;
            waitStartUs = nowUs;
            return false;
        }

        if (framesWaiting >= MIN_FRAMES && nowUs - waitStartUs >= waitLimitUs) {
            framesWaiting = 0;
            waitLimitUs = Math.min(waitLimitUs * 2, MAX_WAIT_US);
            return true;
        }

        framesWaiting++;
        return false;
    }
}
