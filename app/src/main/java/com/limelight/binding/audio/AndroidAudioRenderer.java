package com.limelight.binding.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;

import com.limelight.LimeLog;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * Default audio output, backed by {@link AudioTrack}.
 *
 * <p>Used for every stream unless the user has opted into the native AAudio path and it is
 * viable; see {@link LowLatencyAudioRenderer}, which picks between the two.
 *
 * <p>Setup is a search rather than a single attempt: buffers smaller than
 * {@link AudioTrack#getMinBufferSize} and {@code PERFORMANCE_MODE_LOW_LATENCY} both cut latency
 * but are rejected on some devices, so the four combinations are tried from lowest to highest
 * latency and the first one that plays wins.
 *
 * @see AudioRenderer for the lifecycle and threading contract
 */
public class AndroidAudioRenderer implements AudioRenderer {

    // Null while the output is gone and no new track could be opened yet
    private AudioTrack track;

    // What setup() was asked for, to open the same track again
    private int channelConfig;
    private int sampleRate;
    private int bytesPerFrame;

    private final TrackRestarts restarts = new TrackRestarts();

    // Whether the platform actually granted PERFORMANCE_MODE_LOW_LATENCY, as opposed to it
    // having been requested. Asking is free; some TV boxes decline silently and land the track on
    // the deep-buffer output, which is where section 3's 169.6 ms on the Homatics came from.
    private boolean fastPath;

    /**
     * @return true if the track runs on the fast mixer path. False after a successful
     *         {@link #setup} means the deep-buffer output, and is the cue for
     *         {@link LowLatencyAudioRenderer} to try AAudio instead.
     */
    public boolean hasFastPath() {
        return fastPath;
    }

    /**
     * @param lowLatency request {@code PERFORMANCE_MODE_LOW_LATENCY}, which the platform may
     *                   silently decline
     * @throws RuntimeException if the platform rejects this combination of parameters
     */
    private AudioTrack createAudioTrack(int channelConfig, int sampleRate, int bufferSize, boolean lowLatency) {
        AudioAttributes.Builder attributesBuilder = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME);
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build();

        AudioTrack.Builder trackBuilder = new AudioTrack.Builder()
                .setAudioFormat(format)
                .setAudioAttributes(attributesBuilder.build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferSize);

        if (lowLatency) {
            trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }

        return trackBuilder.build();
    }

    /**
     * {@inheritDoc}
     *
     * <p>See {@link #openTrack} for how the track is chosen.
     */
    @Override
    public int setup(MoonBridge.AudioConfiguration audioConfiguration, int sampleRate, int samplesPerFrame) {
        switch (audioConfiguration.channelCount()) {
            case 2 -> channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
            case 4 -> channelConfig = AudioFormat.CHANNEL_OUT_QUAD;
            case 6 -> channelConfig = AudioFormat.CHANNEL_OUT_5POINT1;
            case 8 -> channelConfig = AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;
            default -> {
                LimeLog.severe("Decoder returned unhandled channel count");
                return -1;
            }
        }

        LimeLog.info("Audio channel config: "+String.format("0x%X", channelConfig));

        // 2 bytes per sample, since the format is fixed at 16-bit PCM
        bytesPerFrame = audioConfiguration.channelCount() * samplesPerFrame * 2;
        this.sampleRate = sampleRate;

        // -2 if we couldn't create any audio track for playback
        return openTrack() ? 0 : -2;
    }

    /**
     * Opens and starts {@link #track}.
     *
     * <p>Tries the four buffer and performance mode combinations from lowest to highest latency,
     * keeping the first that the platform accepts.
     *
     * @return false if it accepts none, and {@code track} is null
     */
    private boolean openTrack() {
        // We're not supposed to request less than the minimum
        // buffer size for our buffer, but it appears that we can
        // do this on many devices and it lowers audio latency.
        // We'll try the small buffer size first and if it fails,
        // use the recommended larger buffer size.

        for (int i = 0; i < 4; i++) {
            // We will try:
            // 1) Small buffer, low latency mode
            // 2) Large buffer, low latency mode
            // 3) Small buffer, standard mode
            // 4) Large buffer, standard mode
            boolean lowLatency = switch (i) {
                case 0, 1 -> true;
                default -> false;
            };

            int bufferSize = switch (i) {
                case 0, 2 -> bytesPerFrame * 2;
                default -> {
                    // Try the larger buffer size, rounded up to the next whole frame
                    int minBufferSize = Math.max(AudioTrack.getMinBufferSize(sampleRate,
                            channelConfig,
                            AudioFormat.ENCODING_PCM_16BIT),
                            bytesPerFrame * 2);
                    yield ((minBufferSize + (bytesPerFrame - 1)) / bytesPerFrame) * bytesPerFrame;
                }
            };

            // The fast mixer only runs at the device's native rate, so asking for low latency
            // at any other rate silently gets a resampler and none of the benefit
            // Skip low latency options if hardware sample rate doesn't match the content
            if (AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC) != sampleRate && lowLatency) {
                continue;
            }

            try {
                track = createAudioTrack(channelConfig, sampleRate, bufferSize, lowLatency);
                track.play();

                // Successfully created working AudioTrack. We're done here. Log what was granted
                // beside what was asked for: the buffer the platform actually allocated and the
                // performance mode it settled on are the two numbers that explain audio latency
                // on a box, and neither is visible any other way.
                fastPath = track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
                LimeLog.info("Audio track configuration: "+bufferSize+" "+lowLatency+
                        ", granted "+track.getBufferSizeInFrames()+" frames, performance mode "+
                        track.getPerformanceMode());
                break;
            } catch (Exception e) {
                // Try to release the AudioTrack if we got far enough
                e.printStackTrace();
                try {
                    if (track != null) {
                        track.release();
                        track = null;
                    }
                } catch (Exception ignored) {}
            }
        }

        return track != null;
    }

    /**
     * Replaces the track after a failed write or a failed replacement, as often as
     * {@link TrackRestarts} allows.
     *
     * <p>Android moves an ordinary track to the new output by itself. Not one that plays straight to the
     * output, though, as surround sound does over HDMI: every write to it fails from then on, and the
     * rest of the stream was silent.
     */
    private void replaceTrack() {
        if (!restarts.tryRestart(SystemClock.uptimeMillis())) {
            return;
        }

        if (track != null) {
            track.release();
            track = null;
        }
        if (openTrack()) {
            restarts.onRestarted();
            LimeLog.warning("Replaced the audio track after its output went away");
        }
    }

    // Frames dropped because moonlight-common-c's queue was already too deep. Counted rather than
    // logged as they happen: audio arrives roughly every 5 ms, so logging per drop meant up to two
    // hundred string builds a second on the audio path at precisely the moment it was struggling.
    // The total is reported once at cleanup, which is when it can actually be read.
    private int droppedFrames;

    /**
     * {@inheritDoc}
     *
     * <p>{@link AudioTrack#write(short[], int, int)} blocks once the track's buffer is full, and
     * the check above it bounds how far moonlight-common-c's own decode queue may run ahead when
     * that happens.
     *
     * <p>It does <em>not</em> bound output latency, despite how it reads.
     * {@link MoonBridge#getPendingAudioDuration()} reports that decode queue, not what is sitting
     * inside {@link AudioTrack} — and on a device denied the fast path, the track's own buffer is
     * where the latency actually lives. See {@code HARDWARE_TESTING.md} §3 for the measurement.
     */
    @Override
    public void playDecodedAudio(short[] audioData) {
        // Read once. This is a JNI call and it runs per audio packet, so the old second call in
        // the drop path cost a round trip purely to build a log message.
        int pendingAudioMs = MoonBridge.getPendingAudioDuration();

        // Only queue up to 40 ms of pending audio data in addition to what AudioTrack is buffering for us.
        if (pendingAudioMs < 40) {
            // This will block until the write is completed. That can cause a backlog
            // of pending audio data, so we do the above check to bound how deep that
            // queue is allowed to get.
            //
            // A negative result means the output is gone. The samples are lost, like all others until
            // there is a new track.
            if (track == null || track.write(audioData, 0, audioData.length) < 0) {
                replaceTrack();
            }
        }
        else {
            droppedFrames++;
        }
    }

    @Override
    public void start() {
        // Playback is already running: setup() calls AudioTrack.play() on the track it settles on.
    }

    @Override
    public void stop() {
        // Nothing to unwind here; cleanup() releases the track.
    }

    /**
     * {@inheritDoc}
     *
     * <p>Pauses and flushes before releasing so that buffered audio is discarded rather than
     * played out after the stream has ended.
     */
    @Override
    public void cleanup() {
        if (droppedFrames != 0) {
            LimeLog.warning("AudioTrack renderer dropped " + droppedFrames +
                    " frames to bound the decode queue depth");
        }
        if (restarts.getRestarts() != 0) {
            LimeLog.warning("AudioTrack was replaced " + restarts.getRestarts() + " times");
        }

        if (track != null) {
            // Immediately drop all pending data
            track.pause();
            track.flush();

            track.release();
        }
    }
}
