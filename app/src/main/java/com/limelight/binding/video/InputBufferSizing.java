package com.limelight.binding.video;

/**
 * Decides what to do when a frame does not fit the decoder's input buffer.
 *
 * <p>The app asks for no size at first, so each decoder picks its own, and neither supported box's is
 * known. A keyframe at a high bitrate can be larger. The codec can be told what we need, but only
 * when it is configured, so the answer to a frame that does not fit is to configure it again with
 * more room and ask the host for a new keyframe. Dropping the frame alone would not do: the keyframe
 * that follows is about as large, so the picture would never come back.
 */
final class InputBufferSizing {

    /** Returned when asking again is pointless. */
    static final int GIVE_UP = 0;

    /** Largest size ever asked for. Nearly three times the most common-c can put into one frame. */
    static final int MAX_REQUEST = 16 * 1024 * 1024;

    private InputBufferSizing() {}

    /**
     * @param needed    bytes the frame takes up, including any parameter sets written before it
     * @param requested the size the codec was last configured with, or 0 if none was asked for
     * @return the size to configure the codec with, or {@link #GIVE_UP} if the codec was already asked
     *         for enough and ignored it
     */
    static int nextRequest(int needed, int requested) {
        if (requested >= needed || needed > MAX_REQUEST) {
            return GIVE_UP;
        }

        // A quarter more than this frame, so that a slightly larger one does not mean another restart
        return Math.min(needed + needed / 4, MAX_REQUEST);
    }
}
