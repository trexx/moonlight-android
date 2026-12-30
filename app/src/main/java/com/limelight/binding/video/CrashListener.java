package com.limelight.binding.video;

/**
 * Notified when the decoder fails unrecoverably.
 *
 * <p>Implemented by {@code Game}. Called from whichever decoder thread hit the failure.
 */
public interface CrashListener {
    /**
     * The app is about to crash. {@code Game} persists a crash count so the next session can start
     * with riskier decoder features disabled — see {@code MediaCodecDecoderRenderer}'s
     * {@code consecutiveCrashCount}.
     *
     * @param e the failure, already annotated with stream state for reporting
     */
    void notifyCrash(Exception e);

    /**
     * The decoder is gone for good, but the app and the connection are not. No picture will follow,
     * so the stream has to be ended. Must not block: the codec threads are waiting.
     */
    void notifyDecoderGaveUp();
}
