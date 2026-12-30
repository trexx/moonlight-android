package com.limelight.nvstream.jni;

import java.nio.ByteBuffer;
import java.util.function.IntConsumer;

import com.limelight.nvstream.NvConnectionListener;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;

/**
 * JNI boundary between this app and moonlight-common-c.
 *
 * <p>Traffic crosses in both directions. The {@code send*} and {@code startConnection} natives go
 * down into the library; the {@code bridge*} static methods are called back up from it, on native
 * threads, and dispatched to the renderers and listener registered by {@link #setupBridge}.
 *
 * <p>The constants mirror {@code Limelight.h} and must stay in step with it — they are passed
 * across the boundary as raw values, so a mismatch is silent rather than a build error.
 *
 * <p>The static initialiser loads {@code libmoonlight-core}, which makes this class the load point
 * for every native component in the app.
 */
public class MoonBridge {
    /* See documentation in Limelight.h for information about these functions and constants */

    public static final AudioConfiguration AUDIO_CONFIGURATION_STEREO = new AudioConfiguration(2, 0x3);
    public static final AudioConfiguration AUDIO_CONFIGURATION_51_SURROUND = new AudioConfiguration(6, 0x3F);
    public static final AudioConfiguration AUDIO_CONFIGURATION_71_SURROUND = new AudioConfiguration(8, 0x63F);

    public static final int VIDEO_FORMAT_H264 = 0x0001;
    public static final int VIDEO_FORMAT_H264_HIGH8_444 = 0x0004;
    public static final int VIDEO_FORMAT_H265 = 0x0100;
    public static final int VIDEO_FORMAT_H265_MAIN10 = 0x0200;
    public static final int VIDEO_FORMAT_H265_REXT8_444 = 0x0400;
    public static final int VIDEO_FORMAT_H265_REXT10_444 = 0x0800;
    public static final int VIDEO_FORMAT_AV1_MAIN8 = 0x1000;
    public static final int VIDEO_FORMAT_AV1_MAIN10 = 0x2000;
    public static final int VIDEO_FORMAT_AV1_HIGH8_444 = 0x4000;
    public static final int VIDEO_FORMAT_AV1_HIGH10_444 = 0x8000;

    public static final int VIDEO_FORMAT_MASK_H264 = 0x000F;
    public static final int VIDEO_FORMAT_MASK_H265 = 0x0F00;
    public static final int VIDEO_FORMAT_MASK_AV1 = 0xF000;
    public static final int VIDEO_FORMAT_MASK_10BIT = 0xAA00;
    public static final int VIDEO_FORMAT_MASK_YUV444 = 0xCC04;

    public static final int BUFFER_TYPE_PICDATA = 0;
    public static final int BUFFER_TYPE_SPS = 1;
    public static final int BUFFER_TYPE_PPS = 2;
    public static final int BUFFER_TYPE_VPS = 3;

    public static final int FRAME_TYPE_PFRAME = 0;
    public static final int FRAME_TYPE_IDR = 1;

    public static final int COLORSPACE_REC_601 = 0;
    public static final int COLORSPACE_REC_709 = 1;
    public static final int COLORSPACE_REC_2020 = 2;

    public static final int COLOR_RANGE_LIMITED = 0;
    public static final int COLOR_RANGE_FULL = 1;

    public static final int CAPABILITY_DIRECT_SUBMIT = 1;
    public static final int CAPABILITY_REFERENCE_FRAME_INVALIDATION_AVC = 2;
    public static final int CAPABILITY_REFERENCE_FRAME_INVALIDATION_HEVC = 4;
    public static final int CAPABILITY_REFERENCE_FRAME_INVALIDATION_AV1 = 0x40;
    public static final int CAPABILITY_INTRA_REFRESH = 0x80;

    public static final int DR_OK = 0;
    public static final int DR_NEED_IDR = -1;

    public static final int CONN_STATUS_OKAY = 0;
    public static final int CONN_STATUS_POOR = 1;

    public static final int ML_ERROR_GRACEFUL_TERMINATION = 0;
    public static final int ML_ERROR_NO_VIDEO_TRAFFIC = -100;
    public static final int ML_ERROR_NO_VIDEO_FRAME = -101;
    public static final int ML_ERROR_UNEXPECTED_EARLY_TERMINATION = -102;
    public static final int ML_ERROR_PROTECTED_CONTENT = -103;
    public static final int ML_ERROR_FRAME_CONVERSION = -104;

    public static final int ML_PORT_INDEX_TCP_47984 = 0;
    public static final int ML_PORT_INDEX_TCP_47989 = 1;
    public static final int ML_PORT_INDEX_TCP_48010 = 2;
    public static final int ML_PORT_INDEX_UDP_47998 = 8;
    public static final int ML_PORT_INDEX_UDP_47999 = 9;
    public static final int ML_PORT_INDEX_UDP_48000 = 10;
    public static final int ML_PORT_INDEX_UDP_48010 = 11;

    public static final int ML_PORT_FLAG_TCP_47984 = 0x0001;
    public static final int ML_PORT_FLAG_TCP_47989 = 0x0002;
    public static final int ML_PORT_FLAG_TCP_48010 = 0x0004;
    public static final int ML_PORT_FLAG_UDP_47998 = 0x0100;
    public static final int ML_PORT_FLAG_UDP_47999 = 0x0200;
    public static final int ML_PORT_FLAG_UDP_48000 = 0x0400;
    public static final int ML_PORT_FLAG_UDP_48010 = 0x0800;

    public static final byte SS_KBE_FLAG_NON_NORMALIZED = 0x01;

    public static final int LI_ERR_UNSUPPORTED = -5501;

    // Only the event types a controller touchpad can produce. Limelight.h also defines HOVER,
    // BUTTON_ONLY and HOVER_LEAVE, which belong to the screen-touch and pen paths this fork does
    // not have — neither supported device has a touchscreen or accepts a stylus.
    public static final byte LI_TOUCH_EVENT_DOWN        = 0x01;
    public static final byte LI_TOUCH_EVENT_UP          = 0x02;
    public static final byte LI_TOUCH_EVENT_MOVE        = 0x03;
    public static final byte LI_TOUCH_EVENT_CANCEL      = 0x04;
    public static final byte LI_TOUCH_EVENT_CANCEL_ALL  = 0x07;

    public static final byte LI_CTYPE_UNKNOWN  = 0x00;
    public static final byte LI_CTYPE_XBOX     = 0x01;
    public static final byte LI_CTYPE_PS       = 0x02;
    public static final byte LI_CTYPE_NINTENDO = 0x03;
    // Only ever produced by guessControllerType(), which reads SDL's controller database
    // natively; no Java caller assigns it, since nothing here can recognise a Steam pad
    // from an InputDevice alone.
    public static final byte LI_CTYPE_STEAM    = 0x04;

    public static final short LI_CCAP_ANALOG_TRIGGERS = 0x01;
    public static final short LI_CCAP_RUMBLE          = 0x02;
    public static final short LI_CCAP_TRIGGER_RUMBLE  = 0x04;
    public static final short LI_CCAP_TOUCHPAD        = 0x08;
    public static final short LI_CCAP_ACCEL           = 0x10;
    public static final short LI_CCAP_GYRO            = 0x20;
    public static final short LI_CCAP_BATTERY_STATE   = 0x40;
    public static final short LI_CCAP_RGB_LED         = 0x80;

    // Mirrors Limelight.h but intentionally unused. Android's InputDevice API exposes a
    // single SOURCE_TOUCHPAD per device with no way to address a second one, so we must
    // never advertise this capability to the host.
    public static final short LI_CCAP_DUAL_TOUCHPAD   = 0x100;

    // Mirrors Limelight.h but intentionally unwired. Android has no API to apply
    // adaptive trigger effects, so the setAdaptiveTriggers callback is left NULL and
    // moonlight-common-c substitutes its own stub.
    public static final int DS_EFFECT_PAYLOAD_SIZE  = 10;
    public static final byte DS_EFFECT_RIGHT_TRIGGER = 0x04;
    public static final byte DS_EFFECT_LEFT_TRIGGER  = 0x08;

    public static final byte LI_MOTION_TYPE_ACCEL = 0x01;
    public static final byte LI_MOTION_TYPE_GYRO  = 0x02;

    public static final byte LI_BATTERY_STATE_UNKNOWN      = 0x00;
    public static final byte LI_BATTERY_STATE_NOT_PRESENT  = 0x01;
    public static final byte LI_BATTERY_STATE_DISCHARGING  = 0x02;
    public static final byte LI_BATTERY_STATE_CHARGING     = 0x03;
    public static final byte LI_BATTERY_STATE_NOT_CHARGING = 0x04; // Connected to power but not charging
    public static final byte LI_BATTERY_STATE_FULL         = 0x05;

    public static final byte LI_BATTERY_PERCENTAGE_UNKNOWN = (byte)0xFF;

    /** The stage after the control connection comes up. Must match Limelight.h. */
    public static final int STAGE_VIDEO_STREAM_START = 9;

    private static AudioRenderer audioRenderer;
    private static VideoDecoderRenderer videoRenderer;
    private static NvConnectionListener connectionListener;
    private static IntConsumer stageHook;

    static {
        System.loadLibrary("moonlight-core");
        init();
    }

    /** @return the capability bits encoding a requested slice count, for {@code getCapabilities()} */
    public static int CAPABILITY_SLICES_PER_FRAME(byte slices) {
        return slices << 24;
    }

    /**
     * The negotiated audio format: how many channels, and which speakers they map to.
     *
     * <p>A record because it is exactly a pair of values compared by content. The hand-written
     * {@code equals}/{@code hashCode} it replaces both delegated to {@link #toInt()}, which is a
     * lossless function of the two components for any value in range — so the generated pair
     * computes the same answer without the code.
     */
    public record AudioConfiguration(int channelCount, int channelMask) {

        /**
         * Decodes the integer form moonlight-common-c uses. See
         * {@code CHANNEL_COUNT_FROM_AUDIO_CONFIGURATION()} and
         * {@code CHANNEL_MASK_FROM_AUDIO_CONFIGURATION()} in Limelight.h.
         *
         * <p>A factory rather than an extra constructor: the magic byte has to be checked before
         * the components are derived, and a delegating constructor cannot run anything ahead of
         * its {@code this(...)} call.
         */
        private static AudioConfiguration fromNative(int audioConfiguration) {
            // Check the magic byte before decoding to make sure we got something that's actually
            // a MAKE_AUDIO_CONFIGURATION()-based value and not something else like an older version
            // hardcoded AUDIO_CONFIGURATION value from an earlier version of moonlight-common-c.
            if ((audioConfiguration & 0xFF) != 0xCA) {
                throw new IllegalArgumentException("Audio configuration has invalid magic byte!");
            }

            return new AudioConfiguration((audioConfiguration >> 8) & 0xFF,
                    (audioConfiguration >> 16) & 0xFFFF);
        }

        // See SURROUNDAUDIOINFO_FROM_AUDIO_CONFIGURATION() in Limelight.h
        public int getSurroundAudioInfo() {
            return channelMask << 16 | channelCount;
        }

        // Returns the integer value expected by moonlight-common-c
        // See MAKE_AUDIO_CONFIGURATION() in Limelight.h
        public int toInt() {
            return ((channelMask) << 16) | (channelCount << 8) | 0xCA;
        }
    }

    /** Callback from native: set up the video decoder for the negotiated format. */
    public static int bridgeDrSetup(int videoFormat, int width, int height, int redrawRate) {
        if (videoRenderer != null) {
            return videoRenderer.setup(videoFormat, width, height, redrawRate);
        }
        else {
            return -1;
        }
    }

    /** Callback from native: start decoding. */
    public static void bridgeDrStart() {
        if (videoRenderer != null) {
            videoRenderer.start();
        }
    }

    /** Callback from native: stop decoding. */
    public static void bridgeDrStop() {
        if (videoRenderer != null) {
            videoRenderer.stop();
        }
    }

    /** Callback from native: release the decoder. */
    public static void bridgeDrCleanup() {
        if (videoRenderer != null) {
            videoRenderer.cleanup();
        }
    }

    public static int bridgeDrSubmitDecodeUnit(byte[] decodeUnitData, int decodeUnitLength, int decodeUnitType,
                                               int frameNumber, int frameType, char frameHostProcessingLatency,
                                               long receiveTimeUs, long enqueueTimeUs) {
        if (videoRenderer != null) {
            return videoRenderer.submitDecodeUnit(decodeUnitData, decodeUnitLength,
                    decodeUnitType, frameNumber, frameType, frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs);
        }
        else {
            return DR_OK;
        }
    }

    /**
     * Callback from native: begin a copy-free picture data submission.
     *
     * <p>See {@link VideoDecoderRenderer#startPicData}. A non-null return obliges the caller to
     * call {@link #bridgeDrSubmitPicData}; a null return obliges it to call
     * {@link #bridgeDrAbortPicData}.
     *
     * @return the decoder's input buffer to write into, or null
     */
    public static ByteBuffer bridgeDrStartPicData(int decodeUnitLength, int frameNumber, int frameType,
                                                  char frameHostProcessingLatency,
                                                  long receiveTimeUs, long enqueueTimeUs) {
        if (videoRenderer != null) {
            return videoRenderer.startPicData(decodeUnitLength, frameNumber, frameType,
                    frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs);
        }
        else {
            return null;
        }
    }

    /** Callback from native: the picture data has been written; queue it. */
    public static int bridgeDrSubmitPicData(int bytesWritten) {
        if (videoRenderer != null) {
            return videoRenderer.submitPicData(bytesWritten);
        }
        else {
            return DR_OK;
        }
    }

    /** Callback from native: bridgeDrStartPicData returned null, so unwind. */
    public static int bridgeDrAbortPicData() {
        if (videoRenderer != null) {
            return videoRenderer.abortPicData();
        }
        else {
            return DR_OK;
        }
    }

    /** Callback from native: set up audio output for the negotiated configuration. */
    public static int bridgeArInit(int audioConfiguration, int sampleRate, int samplesPerFrame) {
        if (audioRenderer != null) {
            return audioRenderer.setup(AudioConfiguration.fromNative(audioConfiguration), sampleRate, samplesPerFrame);
        }
        else {
            return -1;
        }
    }

    /** Callback from native: start audio playback. */
    public static void bridgeArStart() {
        if (audioRenderer != null) {
            audioRenderer.start();
        }
    }

    /** Callback from native: stop audio playback. */
    public static void bridgeArStop() {
        if (audioRenderer != null) {
            audioRenderer.stop();
        }
    }

    /** Callback from native: release the audio output. */
    public static void bridgeArCleanup() {
        if (audioRenderer != null) {
            audioRenderer.cleanup();
        }
    }

    /** Callback from native: play one frame of decoded PCM. The buffer is reused, so do not retain it. */
    public static void bridgeArPlaySample(short[] pcmData) {
        if (audioRenderer != null) {
            audioRenderer.playDecodedAudio(pcmData);
        }
    }

    /** Callback from native: a connection stage has begun. */
    public static void bridgeClStageStarting(int stage) {
        if (stageHook != null) {
            stageHook.accept(stage);
        }
        if (connectionListener != null) {
            connectionListener.stageStarting(getStageName(stage));
        }
    }

    /** Callback from native: a connection stage completed. */
    public static void bridgeClStageComplete(int stage) {
        if (connectionListener != null) {
            connectionListener.stageComplete(getStageName(stage));
        }
    }

    /** Callback from native: a connection stage failed. */
    public static void bridgeClStageFailed(int stage, int errorCode) {
        if (connectionListener != null) {
            connectionListener.stageFailed(getStageName(stage), getPortFlagsFromStage(stage), errorCode);
        }
    }

    /** Callback from native: the stream is live. */
    public static void bridgeClConnectionStarted() {
        if (connectionListener != null) {
            connectionListener.connectionStarted();
        }
    }

    /** Callback from native: the stream ended, gracefully if the error code is zero. */
    public static void bridgeClConnectionTerminated(int errorCode) {
        if (connectionListener != null) {
            connectionListener.connectionTerminated(errorCode);
        }
    }

    /** Callback from native: the host requested rumble. */
    public static void bridgeClRumble(short controllerNumber, short lowFreqMotor, short highFreqMotor) {
        if (connectionListener != null) {
            connectionListener.rumble(controllerNumber, lowFreqMotor, highFreqMotor);
        }
    }

    /** Callback from native: connection quality changed. */
    public static void bridgeClConnectionStatusUpdate(int connectionStatus) {
        if (connectionListener != null) {
            connectionListener.connectionStatusUpdate(connectionStatus);
        }
    }

    /** Callback from native: the host switched HDR on or off. */
    public static void bridgeClSetHdrMode(boolean enabled, byte[] hdrMetadata) {
        if (connectionListener != null) {
            connectionListener.setHdrMode(enabled, hdrMetadata);
        }
    }

    /** Callback from native: the host requested trigger rumble. */
    public static void bridgeClRumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger) {
        if (connectionListener != null) {
            connectionListener.rumbleTriggers(controllerNumber, leftTrigger, rightTrigger);
        }
    }

    /** Callback from native: the host wants motion reporting started or stopped. */
    public static void bridgeClSetMotionEventState(short controllerNumber, byte eventType, short sampleRateHz) {
        if (connectionListener != null) {
            connectionListener.setMotionEventState(controllerNumber, eventType, sampleRateHz);
        }
    }

    /** Callback from native: the host set a controller's LED colour. */
    public static void bridgeClSetControllerLED(short controllerNumber, byte r, byte g, byte b) {
        if (connectionListener != null) {
            connectionListener.setControllerLED(controllerNumber, r, g, b);
        }
    }

    /**
     * Registers the sinks the native library will call back into. Must be called before
     * {@link #startConnection}.
     *
     * @param stageHook run with the number of each stage about to start, on the thread that called
     *                  {@code startConnection()}
     */
    public static void setupBridge(VideoDecoderRenderer videoRenderer, AudioRenderer audioRenderer,
                                   NvConnectionListener connectionListener, IntConsumer stageHook) {
        MoonBridge.videoRenderer = videoRenderer;
        MoonBridge.audioRenderer = audioRenderer;
        MoonBridge.connectionListener = connectionListener;
        MoonBridge.stageHook = stageHook;
    }

    /** Clears the registered sinks so late callbacks can't reach a torn-down session. */
    public static void cleanupBridge() {
        MoonBridge.videoRenderer = null;
        MoonBridge.audioRenderer = null;
        MoonBridge.connectionListener = null;
        MoonBridge.stageHook = null;
    }

    public static native int startConnection(String address, String appVersion, String gfeVersion,
                                              String rtspSessionUrl, int serverCodecModeSupport,
                                              int width, int height, int fps,
                                              int bitrate, int packetSize, int streamingRemotely,
                                              int audioConfiguration, int supportedVideoFormats,
                                              int clientRefreshRateX100,
                                              byte[] riAesKey, byte[] riAesIv,
                                              int videoCapabilities,
                                              int colorSpace, int colorRange,
                                              int encryptionFlags);

    /**
     * @return true if this CPU has hardware AES, meaning encryption is cheap enough that
     *         encrypting video is reasonable. Only used to warn in settings; it no longer
     *         influences what the client requests.
     */
    public static native boolean hasFastAes();

    public static native void stopConnection();

    public static native void interruptConnection();

    public static native void sendMouseMove(short deltaX, short deltaY);

    public static native void sendMousePosition(short x, short y, short referenceWidth, short referenceHeight);

    public static native void sendMouseMoveAsMousePosition(short deltaX, short deltaY, short referenceWidth, short referenceHeight);

    public static native void sendMouseButton(byte buttonEvent, byte mouseButton);

    public static native void sendMultiControllerInput(short controllerNumber,
                                    short activeGamepadMask, int buttonFlags,
                                    byte leftTrigger, byte rightTrigger,
                                    short leftStickX, short leftStickY,
                                    short rightStickX, short rightStickY);

    public static native int sendControllerArrivalEvent(byte controllerNumber, short activeGamepadMask, byte type, int supportedButtonFlags, short capabilities);

    public static native int sendControllerTouchEvent(byte controllerNumber, byte eventType, int pointerId, float x, float y, float pressure);

    public static native int sendControllerMotionEvent(byte controllerNumber, byte motionType, float x, float y, float z);

    public static native int sendControllerBatteryEvent(byte controllerNumber, byte batteryState, byte batteryPercentage);

    public static native void sendKeyboardInput(short keyMap, byte keyDirection, byte modifier, byte flags);

    public static native void sendMouseHighResScroll(short scrollAmount);

    public static native void sendMouseHighResHScroll(short scrollAmount);

    /** @param text in UTF-8 */
    public static native void sendUtf8Text(byte[] text);

    public static native String getStageName(int stage);

    public static native int getPendingAudioDuration();

    /**
     * @return moonlight-common-c's clock, which stamps a frame's receive and enqueue times. Those can
     *         only be compared with this: its epoch is its own.
     */
    public static native long getMicroseconds();


    // Indices into the arrays returned by getRTPAudioStats()/getRTPVideoStats().
    public static final int RTP_STAT_PACKETS       = 0; // audio or video packets, per stream
    public static final int RTP_STAT_FEC           = 1;
    public static final int RTP_STAT_FEC_RECOVERED = 2;
    public static final int RTP_STAT_FEC_FAILED    = 3;
    public static final int RTP_STAT_OOS           = 4;
    public static final int RTP_STAT_INVALID       = 5;
    public static final int RTP_STAT_FEC_INVALID   = 6;
    // Packets that arrived but could not be decrypted. Read against RTP_STAT_PACKETS, which
    // counts every packet before decryption runs and so is the denominator.
    public static final int RTP_STAT_DECRYPT_FAILED = 7;

    // Counters are cumulative for the lifetime of the stream. Safe to call at any time: the
    // native side copies them out of the library's static queue state, which is zeroed when a
    // stream *starts* rather than when it ends. So they read zero before the first stream, and
    // after a stream ends they keep its final totals until the next one begins.
    public static native long[] getRTPAudioStats();

    public static native long[] getRTPVideoStats();

    public static native int getPortFlagsFromStage(int stage);

    public static native int getPortFlagsFromTerminationErrorCode(int errorCode);

    public static native String stringifyPortFlags(int portFlags, String separator);

    // The RTT is in the top 32 bits, and the RTT variance is in the bottom 32 bits
    public static native long getEstimatedRttInfo();

    public static native String getLaunchUrlQueryParameters();

    public static native byte guessControllerType(int vendorId, int productId);

    public static native boolean guessControllerHasPaddles(int vendorId, int productId);

    public static native boolean guessControllerHasShareButton(int vendorId, int productId);

    // Flags for patchH264Sps(), matching H264_SPS_PATCH_FLAG_* in mini-sps-patcher's sps_patcher.h.
    // Only the ones this app uses.
    public static final int H264_SPS_PATCH_FLAG_ADD_OR_PATCH_BITSTREAM_RESTRICTIONS = 0x04;
    public static final int H264_SPS_PATCH_FLAG_CLEAR_CONSTRAINT_FLAGS_4_5          = 0x40;

    // Returns the first spsLength bytes of spsData, which must include the Annex B start code, with
    // the SPS rewritten, or null if it could not be parsed. 0 for levelIdc, numRefFrames or
    // profileIdc keeps the host's value.
    public static native byte[] patchH264Sps(byte[] spsData, int spsLength,
                                             int levelIdc, int numRefFrames,
                                             int profileIdc, int flags);

    public static native void init();
}
