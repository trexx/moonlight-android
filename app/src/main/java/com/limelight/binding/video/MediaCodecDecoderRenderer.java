package com.limelight.binding.video;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.profiling.LatencyHistogram;
import com.limelight.profiling.Profiler;
import com.limelight.profiling.ProfilingCategory;
import com.limelight.utils.TrafficStatsHelper;
import com.limelight.preferences.PreferenceConfiguration;

import android.app.Activity;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaCodec.BufferInfo;
import android.media.MediaCodec.CodecException;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PerformanceHintManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Range;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.Choreographer;
import android.view.SurfaceHolder;

/**
 * Hardware video decoder and presenter, built on {@link MediaCodec}.
 *
 * <p>This is where stream latency is won or lost, so most of what looks like complexity here is
 * latency work or device workarounds:
 *
 * <ul>
 *   <li><b>Decoder selection.</b> Not every decoder that advertises a codec can actually keep up,
 *       and some are outright broken. {@link MediaCodecHelper} holds the blacklists and quirk
 *       tables; the {@code find*Decoder()} methods below combine those with the platform's own
 *       performance points to pick a codec.</li>
 *   <li><b>Frame pacing.</b> Four modes, chosen by preference. In
 *       {@code FRAME_PACING_BALANCED} a dedicated Choreographer thread presents at most one frame
 *       per vsync via {@link #doFrame}; every other mode presents from the renderer thread as
 *       soon as frames come out, dropping all but the newest to stay current. Min-latency also
 *       relies on SurfaceFlinger dropping a queued frame once a newer one is due, which on the
 *       Shield hinges on the input PTS rather than the render timestamp — see
 *       {@link PresentationTimestamps}.</li>
 *   <li><b>Scheduler hints.</b> An ADPF hint session ({@link #createPerformanceHintSession()})
 *       tells the platform the per-frame deadline so CPU clocks are held where they need to be
 *       rather than ramped reactively after frames have already been missed.</li>
 *   <li><b>Codec recovery.</b> Decoders die mid-stream, particularly on cheap TV boxes. Rather
 *       than dropping the connection, the three threads that touch the codec are quiesced, the
 *       codec is restarted, reset or created again, and streaming resumes — see
 *       {@link #doCodecRecoveryIfRequired(int)}.</li>
 * </ul>
 *
 * <h2>Threads</h2>
 * Four, and the {@code CR_FLAG_*} constants exist because three of them touch the codec:
 * <ol>
 *   <li>The decode thread from moonlight-common-c, which calls {@link #submitDecodeUnit}.</li>
 *   <li>The renderer thread, which dequeues output buffers and (outside balanced pacing) presents
 *       them.</li>
 *   <li>The Choreographer thread, in balanced pacing only, which presents on vsync.</li>
 *   <li>The UI thread, which constructs this object and drives {@link #setup} and {@link #stop}.</li>
 * </ol>
 */
public class MediaCodecDecoderRenderer extends VideoDecoderRenderer implements Choreographer.FrameCallback {

    // Debug switches for measuring decoder latency via onFrameRendered() instead of estimating it
    private static final boolean USE_FRAME_RENDER_TIME = false;
    private static final boolean FRAME_RENDER_TIME_ONLY = USE_FRAME_RENDER_TIME && false;

    // Decoder chosen for each codec at construction time, or null if there's no usable one
    private MediaCodecInfo avcDecoder;
    private MediaCodecInfo hevcDecoder;
    private MediaCodecInfo av1Decoder;

    // Codec-specific data (parameter sets) retained so they can be replayed after a codec
    // restart, since the host won't resend them unless asked
    private final ArrayList<byte[]> vpsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> spsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> ppsBuffers = new ArrayList<>();
    private boolean submittedCsd;
    // Written by common-c's callback thread under codecRecoveryMonitor. Volatile because setup()
    // reads it without the monitor, possibly after the control stream is already up. The array is
    // replaced, never modified, so a reader that takes the reference once sees one whole value.
    private volatile byte[] currentHdrMetadata;
    // What this host announced last time, which the stream starts with. Null if unknown.
    private byte[] expectedHdrMetadata;
    // Restarts caused by an HDR change. Guarded by codecRecoveryMonitor.
    private int hdrRestarts;

    // Input buffer currently being filled by submitDecodeUnit(), held across calls because one
    // frame can arrive as several decode units
    private int nextInputBufferIndex = -1;
    private ByteBuffer nextInputBuffer;

    private Context context;
    private Activity activity;
    private MediaCodec videoDecoder;
    private Thread rendererThread;

    // Device quirks resolved from MediaCodecHelper; see the corresponding methods there
    private boolean adaptivePlayback, directSubmit, fusedIdrFrame;
    private boolean refFrameInvalidationAvc, refFrameInvalidationHevc, refFrameInvalidationAv1;
    private byte optimalSlicesPerFrame;
    private boolean refFrameInvalidationActive;
    private boolean intraRefresh;

    private int initialWidth, initialHeight;
    private int videoFormat;
    private SurfaceHolder renderTarget;
    // Set on the UI thread, or by a codec thread that gives up on the decoder, and read by the
    // decode and renderer threads to wind themselves down
    private volatile boolean stopping;
    // Debug builds only; see prepareForStop()
    private volatile boolean streamSummaryLogged;
    private CrashListener crashListener;
    private boolean reportedCrash;
    // Crashes in previous sessions, used to progressively disable risky features
    private int consecutiveCrashCount;
    private String glRenderer;
    private PerfOverlayListener perfListener;

    // The overlay text is built here rather than on the decode thread that produces the numbers.
    // Main looper because the listener updates a view, so this also removes the hop that
    // Game.onPerfUpdate would otherwise have to make.
    private final Handler overlayHandler = new Handler(Looper.getMainLooper());

    // Codec recovery. Escalating strategies, tried in order of how much they disturb the stream:
    // restart stops the codec and starts it again, reset rebuilds it entirely. A higher number
    // replaces a lower one that is still pending.
    //
    // There is deliberately no flush. Nothing ever asked for one, and one project reports that
    // flushing reboots similar Amlogic boxes.
    //
    // Read without a lock on the frame path, but only ever changed under codecRecoveryMonitor.
    private static final int CR_RECOVERY_TYPE_NONE = 0;
    private static final int CR_RECOVERY_TYPE_RESTART = 1;
    private static final int CR_RECOVERY_TYPE_RESET = 2;
    private final AtomicInteger codecRecoveryType = new AtomicInteger(CR_RECOVERY_TYPE_NONE);
    private final Object codecRecoveryMonitor = new Object();

    // Each thread that touches the MediaCodec object or any associated buffers must have a flag
    // here and must call doCodecRecoveryIfRequired() on a regular basis.
    private static final int CR_FLAG_INPUT_THREAD = 0x1;
    private static final int CR_FLAG_RENDER_THREAD = 0x2;
    private static final int CR_FLAG_CHOREOGRAPHER = 0x4;
    private static final int CR_FLAG_ALL = CR_FLAG_INPUT_THREAD | CR_FLAG_RENDER_THREAD | CR_FLAG_CHOREOGRAPHER;
    private int codecRecoveryThreadQuiescedFlags = 0;
    // Guarded by codecRecoveryMonitor
    private final RecoveryBudget recoveryBudget = new RecoveryBudget();

    private MediaFormat inputFormat;
    private MediaFormat outputFormat;
    private MediaFormat configuredFormat;

    // First exception seen, held back briefly in case a more informative one follows: the initial
    // failure is often a generic IllegalStateException while the real cause surfaces moments later
    private RendererException initialException;
    private long initialExceptionTimestamp;
    private static final int EXCEPTION_REPORT_DELAY_MS = 3000;

    // How long the decoder may refuse to hand back an input buffer before we call it hung. The
    // user has been looking at a frozen picture for this whole time, so it cannot be generous.
    private static final int DECODER_HANG_THRESHOLD_MS = 5000;

    // Stats for the current one-second window, the previous one (what the overlay displays), and
    // the whole session (what the post-stream summary displays)
    private final VideoStats activeWindowVideoStats = new VideoStats();
    private final VideoStats lastWindowVideoStats = new VideoStats();
    private final VideoStats globalVideoStats = new VideoStats();
    private final TrafficStatsHelper trafficStats = new TrafficStatsHelper();

    private long lastTimestampUs;
    // Whether input timestamps come from System.nanoTime() rather than common-c's enqueue time.
    // Fixed in setup(): Game writes prefConfig.framePacing before startConnection() and never
    // again (see startRendererThread()), and setup() runs on the connection thread before the
    // decode thread exists. Plain rather than volatile for the same reason videoFormat and
    // refreshRate are - the thread that reads it is created after the write.
    private boolean monotonicPts;
    private int lastFrameNumber;
    // The stream's frame rate, not the display's, despite the name
    private int refreshRate;
    // 80% of one stream frame interval, precomputed in setup() because doFrame() needs it on every
    // vsync. Safe to cache where the vsync offset is not: this derives from the stream rate, which
    // is fixed for the session, rather than from the display, which is not. 0 means "no rate known
    // yet", which presents on every vsync - the same effect the division had before it could throw.
    private long minPresentIntervalNanos;
    private volatile Display vsyncDisplay;
    private volatile int rendererTid;
    // Created on the submit thread at the first IDR, closed on the presenting thread when its
    // loop ends, read on both: volatile, and every reader copies it to a local first.
    private volatile PerformanceHintManager.Session perfHintSession;
    // Submit thread only. Set once the session has been created or refused, so the attempt is not
    // repeated per IDR.
    private boolean perfHintSessionAttempted;
    private long targetFrameTimeNanos;
    // System.nanoTime() at the most recent startPicData(), written on the submit thread and read
    // on the presenting thread, so the duration reported to ADPF spans the frame's whole journey
    // through this process - submit, codec and release - rather than the release call alone.
    // Only written while a session exists, so API 30 pays a null check and nothing else. Zero
    // until the first frame after the session is created: the IDR that creates it has already
    // passed the write. Both report sites skip a zero, which would otherwise tell the governor
    // that one frame took as long as the box has been up.
    private volatile long lastSubmitNanos;
    private PreferenceConfiguration prefs;

    // Decoded frames waiting for a vsync to present on, in balanced pacing mode only. Bounded at
    // two: enough to absorb jitter, few enough not to starve the decoder of output buffers or add
    // a frame of latency.
    private final OutputBufferRing outputBufferQueue = new OutputBufferRing(OUTPUT_BUFFER_QUEUE_LIMIT);
    private static final int OUTPUT_BUFFER_QUEUE_LIMIT = 2;
    private long lastRenderedFrameTimeNanos;
    private HandlerThread choreographerHandlerThread;
    private Handler choreographerHandler;
    // Choreographer.getInstance() is a ThreadLocal lookup, and doFrame() needs it on every vsync to
    // request the next callback. Resolved once on the Choreographer thread and only ever read from
    // that same thread, so it needs no volatile. Unlike the display handle above it, this is not a
    // property of the display configuration and cannot go stale across a mode change.
    private Choreographer choreographer;

    private int numSpsIn;
    private int numPpsIn;
    private int numVpsIn;
    private int numFramesIn;
    // Written by the renderer thread alone, which is why ++ on a volatile is safe here. Volatile
    // because the submit thread reads it once per frame to see whether the decoder still answers.
    private volatile int numFramesOut;

    // The input buffer size asked of the codec after a frame did not fit, or 0 to leave it to the
    // codec. Written by the submit thread and read during a recovery it has joined.
    private int requestedInputSize;
    private int oversizedFrames;

    // The largest input buffer use so far, and the smallest buffer it had to fit in. Submit thread
    // only.
    private int largestInputSize;
    private int smallestInputCapacity = Integer.MAX_VALUE;

    // How often the decoder had no input buffer free right after taking a frame, so the next frame
    // had to ask again. Submit thread only.
    private int numPrefetchMisses;

    // Submit thread only
    private final DecoderStallDetector stallDetector = new DecoderStallDetector();

    // Debug-only accounting for the copy-free picture data path, reported by buildStreamSummary().
    //
    // The counters exist because a passing test run is not evidence unless you can show it reached
    // the risky cases. Native writes picture data at the input buffer's *position*, which is only
    // non-zero when CSD has been prepended for a fused IDR frame - so a session that never
    // prepended CSD never tested the offset arithmetic at all, and reads identically to one that
    // did. Same for the abort path, which healthy hardware essentially never takes.
    //
    // picDataExpectedLength and csdBytesPrepended are what startPicData() promised native, checked
    // against what came back in submitPicData(). Every write to them is behind BuildConfig.DEBUG
    // as well: they are written once per frame, and the rule is that per-frame diagnostics are
    // absent from release rather than merely unread.
    private int picDataFusedCsdFrames;
    private int picDataInvariantFailures;
    private int picDataAborts;
    private int picDataExpectedLength;
    private int csdBytesPrepended;
    private boolean picDataInvariantReported;

    private MediaCodecInfo findAvcDecoder() {
        MediaCodecInfo decoder = MediaCodecHelper.findProbableSafeDecoder("video/avc", MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        if (decoder == null) {
            decoder = MediaCodecHelper.findFirstDecoder("video/avc");
        }
        return decoder;
    }

    /**
     * @return true if the decoder claims it can handle the configured resolution and frame rate.
     *         Uses the platform's performance points where the device publishes them, and falls
     *         back to the achievable frame rate range otherwise.
     */
    private boolean decoderCanMeetPerformancePoint(MediaCodecInfo.VideoCapabilities caps, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities.PerformancePoint targetPerfPoint = new MediaCodecInfo.VideoCapabilities.PerformancePoint(prefs.width, prefs.height, prefs.fps);
        List<MediaCodecInfo.VideoCapabilities.PerformancePoint> perfPoints = caps.getSupportedPerformancePoints();
        if (perfPoints != null) {
            for (MediaCodecInfo.VideoCapabilities.PerformancePoint perfPoint : perfPoints) {
                // If we find a performance point that covers our target, we're good to go
                if (perfPoint.covers(targetPerfPoint)) {
                    return true;
                }
            }

            // We had performance point data but none met the specified streaming settings
            return false;
        }

        // Fall-through to try the Android M API if there's no performance point data

        try {
            // We'll ask the decoder what it can do for us at this resolution and see if our
            // requested frame rate falls below or inside the range of achievable frame rates.
            Range<Double> fpsRange = caps.getAchievableFrameRatesFor(prefs.width, prefs.height);
            if (fpsRange != null) {
                return prefs.fps <= fpsRange.getUpper();
            }

            // Fall-through to try the Android L API if there's no performance point data
        } catch (IllegalArgumentException e) {
            // Video size not supported at any frame rate
            return false;
        }

        // As a last resort, we will use areSizeAndRateSupported() which is explicitly NOT a
        // performance metric, but it can work at least for the purpose of determining if
        // the codec is going to die when given a stream with the specified settings.
        return caps.areSizeAndRateSupported(prefs.width, prefs.height, prefs.fps);
    }

    /**
     * @return true if HEVC is the only one of the two that can sustain the configured settings,
     *         which is grounds for using a HEVC decoder that isn't otherwise whitelisted
     */
    private boolean decoderCanMeetPerformancePointWithHevcAndNotAvc(MediaCodecInfo hevcDecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(hevcCaps, prefs);
    }

    /** @return true if AV1 can sustain the configured settings where HEVC cannot */
    private boolean decoderCanMeetPerformancePointWithAv1AndNotHevc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo hevcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(hevcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
    }

    /** @return true if AV1 can sustain the configured settings where H.264 cannot */
    private boolean decoderCanMeetPerformancePointWithAv1AndNotAvc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
    }

    /**
     * Chooses an HEVC decoder, or null to stay on H.264.
     *
     * <p>HEVC is not taken just because a decoder exists: many report support they can't deliver,
     * so a decoder has to be whitelisted in {@link MediaCodecHelper} or justified by something
     * that H.264 can't do — HDR, resolutions above 4K, an explicit user choice, or H.264 being
     * unable to meet the performance point.
     *
     * @param requestedHdr HDR was requested, which mandates HEVC Main10
     */
    private MediaCodecInfo findHevcDecoder(PreferenceConfiguration prefs, boolean requestedHdr) {
        // Don't return anything if H.264 is forced
        if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_H264) {
            return null;
        }

        // We don't try the first HEVC decoder. We'd rather fall back to hardware accelerated AVC instead
        //
        // We need HEVC Main profile, so we could pass that constant to findProbableSafeDecoder, however
        // some decoders (at least Qualcomm's Snapdragon 805) don't properly report support
        // for even required levels of HEVC.
        MediaCodecInfo hevcDecoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/hevc", -1);

        // Refuse decoders that are known to wedge mid-stream, ahead of the whitelist check below.
        // This is deliberately not one of the "not whitelisted, but justified" cases: HDR, over-4K
        // and an explicit user request can all override the whitelist, and none of them are worth
        // a stream that freezes. Falling back to H.264 is the only useful thing left to do.
        if (hevcDecoderInfo != null && MediaCodecHelper.isKnownBrokenHevcDecoder(hevcDecoderInfo)) {
            LimeLog.severe("Refusing HEVC on " + hevcDecoderInfo.getName() + ": this decoder is" +
                    " known to stop producing output mid-stream and never recover. Falling back to" +
                    " H.264. See moonlight-stream/moonlight-android#1504.");
            return null;
        }

        if (hevcDecoderInfo != null) {
            if (!MediaCodecHelper.decoderIsWhitelistedForHevc(hevcDecoderInfo)) {
                LimeLog.info("Found HEVC decoder, but it's not whitelisted - "+hevcDecoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_HEVC) {
                    LimeLog.info("Forcing HEVC enabled despite non-whitelisted decoder");
                }
                // HDR implies HEVC forced on, since HEVCMain10HDR10 is required for HDR.
                else if (requestedHdr) {
                    LimeLog.info("Forcing HEVC enabled for HDR streaming");
                }
                // > 4K streaming also requires HEVC, so force it on there too.
                else if (prefs.width > 4096 || prefs.height > 4096) {
                    LimeLog.info("Forcing HEVC enabled for over 4K streaming");
                }
                // Use HEVC if the H.264 decoder is unable to meet the performance point
                else if (avcDecoder != null && decoderCanMeetPerformancePointWithHevcAndNotAvc(hevcDecoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted HEVC decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return hevcDecoderInfo;
    }

    /**
     * Chooses an AV1 decoder, or null. Opt-in only: AV1 hardware decoding is new enough that it
     * is never selected automatically, however capable the decoder claims to be.
     */
    private MediaCodecInfo findAv1Decoder(PreferenceConfiguration prefs) {
        // For now, don't use AV1 unless explicitly requested
        if (prefs.videoFormat != PreferenceConfiguration.FormatOption.FORCE_AV1) {
            return null;
        }

        MediaCodecInfo decoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/av01", -1);
        if (decoderInfo != null) {
            if (!MediaCodecHelper.isDecoderWhitelistedForAv1(decoderInfo)) {
                LimeLog.info("Found AV1 decoder, but it's not whitelisted - "+decoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_AV1) {
                    LimeLog.info("Forcing AV1 enabled despite non-whitelisted decoder");
                }
                // Use AV1 if the HEVC decoder is unable to meet the performance point
                else if (hevcDecoder != null && decoderCanMeetPerformancePointWithAv1AndNotHevc(decoderInfo, hevcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                // Use AV1 if the H.264 decoder is unable to meet the performance point and we have no HEVC decoder
                else if (hevcDecoder == null && decoderCanMeetPerformancePointWithAv1AndNotAvc(decoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return decoderInfo;
    }

    /** Sets the surface frames are presented to. Must be called before {@link #setup}. */
    public void setRenderTarget(SurfaceHolder renderTarget) {
        this.renderTarget = renderTarget;
    }

    /**
     * Selects decoders and resolves device quirks, but does not create a codec — that happens in
     * {@link #setup}. Constructed early so the capabilities it discovers can shape the stream
     * configuration that is then negotiated with the host.
     *
     * @param consecutiveCrashCount crashes in previous sessions; risky features are disabled as
     *                              this rises, so a device that crashes repeatedly degrades into
     *                              a working configuration instead of failing forever
     * @param requestedHdr          HDR was requested, which forces HEVC
     * @param glRenderer            GL renderer string, used for GPU-specific quirks
     */
    public MediaCodecDecoderRenderer(Activity activity, PreferenceConfiguration prefs,
                                     CrashListener crashListener, int consecutiveCrashCount,
                                     boolean requestedHdr,
                                     String glRenderer, PerfOverlayListener perfListener) {
        // Every decoder on the device with its raw profile and level integers. Debug builds only,
        // following the BuildConfig.DEBUG gating NvHTTP uses for its verbose logging.
        //
        // Raw integers rather than named constants on purpose. The platform exposes no constant
        // for HEVC RExt 4:4:4 or AV1 High 4:4:4, so whether any decoder here supports 4:4:4 at all
        // can only be answered by comparing these against the Codec2/OMX values - which is the
        // experiment that has to come before any 4:4:4 negotiation is worth writing. It is also
        // the table you want when adding an entry to MediaCodecHelper's quirk lists.
        if (BuildConfig.DEBUG) {
            try {
                LimeLog.info("Decoder capabilities:\n" + MediaCodecHelper.dumpDecoders());
            } catch (Exception e) {
                LimeLog.warning("Unable to dump decoders: " + e.getMessage());
            }
        }

        this.context = activity;
        this.activity = activity;
        this.prefs = prefs;
        this.crashListener = crashListener;
        this.consecutiveCrashCount = consecutiveCrashCount;
        this.glRenderer = glRenderer;
        this.perfListener = perfListener;

        avcDecoder = findAvcDecoder();
        if (avcDecoder != null) {
            LimeLog.info("Selected AVC decoder: "+avcDecoder.getName());
        }
        else {
            LimeLog.warning("No AVC decoder found");
        }

        hevcDecoder = findHevcDecoder(prefs, requestedHdr);
        if (hevcDecoder != null) {
            LimeLog.info("Selected HEVC decoder: "+hevcDecoder.getName());
        }
        else {
            LimeLog.info("No HEVC decoder found");
        }

        av1Decoder = findAv1Decoder(prefs);
        if (av1Decoder != null) {
            LimeLog.info("Selected AV1 decoder: "+av1Decoder.getName());
        }
        else {
            LimeLog.info("No AV1 decoder found");
        }

        // Set attributes that are queried in getCapabilities(). This must be done here
        // because getCapabilities() may be called before setup() in current versions of the common
        // library. The limitation of this is that we don't know whether we're using HEVC or AVC.
        int avcOptimalSlicesPerFrame = 0;
        int hevcOptimalSlicesPerFrame = 0;
        if (avcDecoder != null) {
            directSubmit = MediaCodecHelper.decoderCanDirectSubmit(avcDecoder.getName());
            refFrameInvalidationAvc = MediaCodecHelper.decoderSupportsRefFrameInvalidationAvc(avcDecoder.getName(), prefs.height);
            avcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(avcDecoder.getName());

            LimeLog.info("Decoder "+avcDecoder.getName()+(directSubmit ?
                    " will use direct submit" : " will be fed from its own thread"));
            if (refFrameInvalidationAvc) {
                LimeLog.info("Decoder "+avcDecoder.getName()+" will use reference frame invalidation for AVC");
            }
            LimeLog.info("Decoder "+avcDecoder.getName()+" wants "+avcOptimalSlicesPerFrame+" slices per frame");
        }

        if (hevcDecoder != null) {
            refFrameInvalidationHevc = MediaCodecHelper.decoderSupportsRefFrameInvalidationHevc(hevcDecoder);
            hevcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(hevcDecoder.getName());

            if (refFrameInvalidationHevc) {
                LimeLog.info("Decoder "+hevcDecoder.getName()+" will use reference frame invalidation for HEVC");
            }

            LimeLog.info("Decoder "+hevcDecoder.getName()+" wants "+hevcOptimalSlicesPerFrame+" slices per frame");
        }

        if (av1Decoder != null) {
            refFrameInvalidationAv1 = MediaCodecHelper.decoderSupportsRefFrameInvalidationAv1(av1Decoder);

            if (refFrameInvalidationAv1) {
                LimeLog.info("Decoder "+av1Decoder.getName()+" will use reference frame invalidation for AV1");
            }
        }

        // Opting in makes the host encode a rolling intra refresh wave instead of periodic IDR
        // frames, trading the bitrate spike and visible hitch of an IDR for recovery spread over
        // many frames. Only Sunshine on NVENC honours it, and it can shimmer on static content,
        // so it stays a user setting rather than something we infer from the decoder.
        intraRefresh = prefs.enableIntraRefresh;
        if (intraRefresh) {
            LimeLog.info("Intra refresh requested");
        }

        // Use the larger of the two slices per frame preferences
        optimalSlicesPerFrame = (byte)Math.max(avcOptimalSlicesPerFrame, hevcOptimalSlicesPerFrame);
        LimeLog.info("Requesting "+optimalSlicesPerFrame+" slices per frame");

        // All three codecs, not just AVC and HEVC: whichever one is actually streaming is the
        // one whose RFI needs withdrawing, and leaving AV1 set means this backs off everything
        // except the codec that just crashed.
        if (consecutiveCrashCount % 2 == 1) {
            refFrameInvalidationAvc = refFrameInvalidationHevc = refFrameInvalidationAv1 = false;
            LimeLog.warning("Disabling RFI due to previous crash");
        }
    }

    /** @return true if an HEVC decoder was selected; see {@link #findHevcDecoder} for the criteria */
    public boolean isHevcSupported() {
        return hevcDecoder != null;
    }

    /** @return true if an H.264 decoder was found. False here means streaming is impossible. */
    public boolean isAvcSupported() {
        return avcDecoder != null;
    }

    /** @return true if the selected HEVC decoder supports Main10 HDR10, a prerequisite for HDR */
    public boolean isHevcMain10Hdr10Supported() {
        if (hevcDecoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : hevcDecoder.getCapabilitiesForType("video/hevc").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
                LimeLog.info("HEVC decoder "+hevcDecoder.getName()+" supports HEVC Main10 HDR10");
                return true;
            }
        }

        return false;
    }

    /** @return true if an AV1 decoder was selected, which requires the user to have opted in */
    public boolean isAv1Supported() {
        return av1Decoder != null;
    }

    /** @return true if the selected AV1 decoder supports Main 10 HDR10 */
    public boolean isAv1Main10Supported() {
        if (av1Decoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : av1Decoder.getCapabilitiesForType("video/av01").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10) {
                LimeLog.info("AV1 decoder "+av1Decoder.getName()+" supports AV1 Main 10 HDR10");
                return true;
            }
        }

        return false;
    }

    /** @return the colorspace to ask the host to encode in, as a {@code MoonBridge.COLORSPACE_*} */
    public int getPreferredColorSpace() {
        // Default to Rec 709 which is probably better supported on modern devices.
        //
        // We are sticking to Rec 601 on older devices unless the device has an HEVC decoder
        // to avoid possible regressions (and they are < 5% of installed devices). If we have
        // an HEVC decoder, we will use Rec 709 (even for H.264) since we can't choose a
        // colorspace by codec (and it's probably safe to say a SoC with HEVC decoding is
        // plenty modern enough to handle H.264 VUI colorspace info).
        return MoonBridge.COLORSPACE_REC_709;
    }

    /**
     * @return full or limited range, per the user's preference. Getting this wrong shows up as
     *         washed out or crushed blacks, so it is negotiated rather than assumed.
     */
    public int getPreferredColorRange() {
        if (prefs.fullRange) {
            return MoonBridge.COLOR_RANGE_FULL;
        }
        else {
            return MoonBridge.COLOR_RANGE_LIMITED;
        }
    }

    /** @return the {@code MoonBridge.VIDEO_FORMAT_*} currently being decoded */
    public int getActiveVideoFormat() {
        return this.videoFormat;
    }

    /**
     * Builds the {@link MediaFormat} common to all codecs: dimensions, frame rate, adaptive
     * playback bounds and colour information.
     *
     * <p>Colour keys are only set when the stream is SDR. In HDR the decoder detects transitions
     * in the bitstream itself, and hardcoding them here would fight that.
     */
    private MediaFormat createBaseMediaFormat(String mimeType) {
        MediaFormat videoFormat = MediaFormat.createVideoFormat(mimeType, initialWidth, initialHeight);

        // Hint the stream's frame rate so the decoder can size its internal buffering.
        // (Upstream gated this on API 23+; unconditional now that minSdk is 30.)
        videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, refreshRate);

        // Populate keys for adaptive playback
        if (adaptivePlayback) {
            videoFormat.setInteger(MediaFormat.KEY_MAX_WIDTH, initialWidth);
            videoFormat.setInteger(MediaFormat.KEY_MAX_HEIGHT, initialHeight);
        }

        // Colour options on the MediaFormat, available since Android 7.0
        videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE,
                getPreferredColorRange() == MoonBridge.COLOR_RANGE_FULL ?
                MediaFormat.COLOR_RANGE_FULL : MediaFormat.COLOR_RANGE_LIMITED);

        // If the stream is HDR-capable, the decoder will detect transitions in color standards
        // rather than us hardcoding them into the MediaFormat.
        if ((getActiveVideoFormat() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) == 0) {
            // Set color format keys when not in HDR mode, since we know they won't change
            videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            switch (getPreferredColorSpace()) {
                case MoonBridge.COLORSPACE_REC_601:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
                    break;
                case MoonBridge.COLORSPACE_REC_709:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    break;
                case MoonBridge.COLORSPACE_REC_2020:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                    break;
            }
        }

        return videoFormat;
    }

    /**
     * Configures the codec against the render surface and starts it.
     *
     * <p>Also resets the codec-specific data state, since a freshly configured codec has to be
     * given the parameter sets again before it will decode anything.
     *
     * @throws IllegalStateException if the codec rejects the format, which the caller turns into
     *                               a fallback or a recovery attempt
     */
    private void configureAndStartDecoder(MediaFormat format) {
        // Set HDR metadata if present. Read once: the host can turn HDR off during setup(), and a
        // second read could then return null.
        byte[] hdrMetadataBytes = currentHdrMetadata;
        if (hdrMetadataBytes != null) {
            ByteBuffer hdrStaticInfo = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer hdrMetadata = ByteBuffer.wrap(hdrMetadataBytes).order(ByteOrder.LITTLE_ENDIAN);

            // Create a HDMI Dynamic Range and Mastering InfoFrame as defined by CTA-861.3
            hdrStaticInfo.put((byte) 0); // Metadata type
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // RX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // RY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // GX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // GY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // BX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // BY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // White X
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // White Y
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max mastering luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Min mastering luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max content luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max frame average luminance

            hdrStaticInfo.rewind();
            format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo);
        }
        else {
            format.removeKey(MediaFormat.KEY_HDR_STATIC_INFO);
        }

        // Set here rather than on the format when it is built, so that it also survives a recovery
        // that recreates the codec from scratch
        if (requestedInputSize != 0) {
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, requestedInputSize);
        }

        LimeLog.info("Configuring with format: "+format);

        videoDecoder.configure(format, renderTarget.getSurface(), null, 0);

        configuredFormat = format;

        // After reconfiguration, we must resubmit CSD buffers
        submittedCsd = false;
        vpsBuffers.clear();
        spsBuffers.clear();
        ppsBuffers.clear();

        // This will contain the actual accepted input format attributes
        inputFormat = videoDecoder.getInputFormat();
        LimeLog.info("Input format: "+inputFormat);

        videoDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);

        // Start the decoder
        videoDecoder.start();
    }

    /**
     * Attempts one codec configuration, releasing the codec again if it fails.
     *
     * @param throwOnCodecError rethrow instead of returning false. Used when the caller has run
     *                          out of fallback formats and wants the real exception surfaced.
     * @return true if the codec is configured and running
     */
    private boolean tryConfigureDecoder(MediaCodecInfo selectedDecoderInfo, MediaFormat format, boolean throwOnCodecError) {
        boolean configured = false;
        try {
            videoDecoder = MediaCodec.createByCodecName(selectedDecoderInfo.getName());
            configureAndStartDecoder(format);
            LimeLog.info("Using codec " + selectedDecoderInfo.getName() + " for hardware decoding " + format.getString(MediaFormat.KEY_MIME));
            configured = true;
        } catch (IllegalArgumentException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IllegalStateException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IOException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                // The recovery that asked for this handles IllegalStateException, and nothing else
                // that could carry this one
                throw new IllegalStateException(e);
            }
        } finally {
            if (!configured && videoDecoder != null) {
                videoDecoder.release();
                videoDecoder = null;
            }
        }
        return configured;
    }

    /**
     * Picks the decoder for the negotiated video format, resolves its quirks, and configures it,
     * retrying with progressively more conservative formats if the first attempt is rejected.
     *
     * @param throwOnCodecError propagate codec exceptions instead of reporting failure
     * @return 0 on success, or a negative code identifying which decoder was missing or which
     *         format was unusable
     */
    public int initializeDecoder(boolean throwOnCodecError) {
        String mimeType;
        MediaCodecInfo selectedDecoderInfo;

        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
            mimeType = "video/avc";
            selectedDecoderInfo = avcDecoder;

            if (avcDecoder == null) {
                LimeLog.severe("No available AVC decoder!");
                return -1;
            }

            if (initialWidth > 4096 || initialHeight > 4096) {
                LimeLog.severe("> 4K streaming only supported on HEVC");
                return -1;
            }

            refFrameInvalidationActive = refFrameInvalidationAvc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
            mimeType = "video/hevc";
            selectedDecoderInfo = hevcDecoder;

            if (hevcDecoder == null) {
                LimeLog.severe("No available HEVC decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationHevc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
            mimeType = "video/av01";
            selectedDecoderInfo = av1Decoder;

            if (av1Decoder == null) {
                LimeLog.severe("No available AV1 decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationAv1;
        }
        else {
            // Unknown format
            LimeLog.severe("Unknown format");
            return -3;
        }

        adaptivePlayback = MediaCodecHelper.decoderSupportsAdaptivePlayback(selectedDecoderInfo, mimeType);
        fusedIdrFrame = MediaCodecHelper.decoderSupportsFusedIdrFrame(selectedDecoderInfo, mimeType);

        for (int tryNumber = 0;; tryNumber++) {
            LimeLog.info("Decoder configuration try: "+tryNumber);

            MediaFormat mediaFormat = createBaseMediaFormat(mimeType);

            // This will try low latency options until we find one that works (or we give up).
            boolean newFormat = MediaCodecHelper.setDecoderLowLatencyOptions(mediaFormat, selectedDecoderInfo, tryNumber);

            // Throw the underlying codec exception on the last attempt if the caller requested it
            if (tryConfigureDecoder(selectedDecoderInfo, mediaFormat, !newFormat && throwOnCodecError)) {
                // Success!
                break;
            }

            if (!newFormat) {
                // We couldn't even configure a decoder without any low latency options
                return -5;
            }
        }

        // Registered whenever this is a debug build, not only when the overlay is on. The listener
        // has to be attached before the codec starts to be reliable across devices, so deciding
        // later is not an option - and counting from stream start means turning the overlay on
        // mid-stream shows real history rather than starting from zero. Release attaches no
        // listener at all, so the per-frame callback is only ever delivered in a build meant for
        // diagnosis. See CLAUDE.md on keeping per-frame instrumentation out of release.
        if (BuildConfig.DEBUG || USE_FRAME_RENDER_TIME) {
            videoDecoder.setOnFrameRenderedListener(new MediaCodec.OnFrameRenderedListener() {
                @Override
                public void onFrameRendered(MediaCodec mediaCodec, long presentationTimeUs, long renderTimeNanos) {
                    if (USE_FRAME_RENDER_TIME) {
                        // Only meaningful under min-latency pacing, where the PTS is
                        // System.nanoTime() in microseconds and this is submit-to-present on
                        // one clock. In every other mode the PTS is session-relative, the delta
                        // is hugely negative, and the filter below discards it.
                        long delta = (renderTimeNanos / 1000000L) - (presentationTimeUs / 1000);
                        if (delta >= 0 && delta < 1000) {
                            activeWindowVideoStats.totalTimeMs += delta;
                        }
                    }

                    if (BuildConfig.DEBUG) {
                        recordPresentedFrame(renderTimeNanos);
                    }
                }
            }, null);
        }

        return 0;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Called by moonlight-common-c once the stream format has been negotiated with the host.
     * Codec errors are swallowed here so that a failure surfaces as a return code the connection
     * logic can act on, rather than as an exception out of native code.
     */
    @Override
    public int setup(int format, int width, int height, int redrawRate) {
        this.initialWidth = width;
        this.initialHeight = height;
        this.videoFormat = format;
        this.refreshRate = redrawRate;
        // Guard the zero explicitly rather than letting doFrame() divide by it. recordPresentedFrame()
        // already treats a zero rate as reachable, and a rate that never arrives should present every
        // vsync rather than throw once per frame.
        this.minPresentIntervalNanos = redrawRate > 0 ? 800000000L / redrawRate : 0;
        // Decided here rather than per frame so the submit path reads a field, and so the class
        // is initialised off the frame path. See PresentationTimestamps for why the clock the
        // PTS comes from matters on the Shield.
        this.monotonicPts = PresentationTimestamps.useMonotonicClock(prefs.framePacing);

        // The host may have picked a format without HDR. The control stream is already up, so leave
        // the metadata alone if the host has announced its own by now.
        if ((format & MoonBridge.VIDEO_FORMAT_MASK_10BIT) == 0) {
            synchronized (codecRecoveryMonitor) {
                if (currentHdrMetadata == expectedHdrMetadata) {
                    currentHdrMetadata = null;
                }
            }
        }

        return initializeDecoder(false);
    }

    /**
     * Rendezvous point for codec recovery, and the reason every codec-touching thread has a
     * {@code CR_FLAG_*} of its own.
     *
     * <p>{@link MediaCodec} cannot be recovered while other threads are inside it, so recovery is
     * a barrier: each thread marks itself quiesced here and blocks, and whichever thread is last
     * in performs the recovery on everyone's behalf before waking the others. Recovery escalates
     * — restart, reset, and finally recreating the decoder from scratch — with each step
     * falling through to the next if it throws.
     *
     * <p>Deliberately does not check {@code stopping}: bailing out mid-barrier would leave the
     * already-quiesced threads waiting for a signal that never comes.
     *
     * @param quiescenceFlag the calling thread's {@code CR_FLAG_*}
     * @return true if recovery took place, meaning the caller's codec state is now invalid and
     *         any buffer it was holding is gone
     */
    // All threads that interact with the MediaCodec instance must call this function regularly!
    private boolean doCodecRecoveryIfRequired(int quiescenceFlag) {
        // NB: We cannot check 'stopping' here because we could end up bailing in a partially
        // quiesced state that will cause the quiesced threads to never wake up.
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            // Common case
            return false;
        }

        // Traced from here rather than at entry: this method runs several times per frame across
        // three threads, and the no-op path above would cost more in markers than the check it
        // guards. Everything below happens only when recovery is genuinely under way.
        if (ProfilingCategory.VIDEO) {
            Profiler.begin("MC.codecRecovery");
        }
        try {
            return doCodecRecovery(quiescenceFlag);
        } finally {
            if (ProfilingCategory.VIDEO) {
                Profiler.end();
            }
        }
    }

    /** The uncommon half of {@link #doCodecRecoveryIfRequired}: recovery is actually needed. */
    private boolean doCodecRecovery(int quiescenceFlag) {
        // We need some sort of recovery, so quiesce all threads before starting that
        synchronized (codecRecoveryMonitor) {
            if (choreographerHandlerThread == null) {
                // If we have no choreographer thread, we can just mark that as quiesced right now.
                codecRecoveryThreadQuiescedFlags |= CR_FLAG_CHOREOGRAPHER;
            }

            codecRecoveryThreadQuiescedFlags |= quiescenceFlag;

            // This is the final thread to quiesce, so let's perform the codec recovery now.
            if (codecRecoveryThreadQuiescedFlags == CR_FLAG_ALL) {
                // Input and output buffers are invalidated by stop() and reset().
                nextInputBuffer = null;
                nextInputBufferIndex = -1;
                outputBufferQueue.clear();

                // NONE if prepareForStop() called the recovery off while this thread was on its way
                // here. The other threads still have to be woken.
                if (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                    LimeLog.info("Codec recovery attempt: "+
                            recoveryBudget.spend(SystemClock.uptimeMillis()));
                }

                // For "recoverable" exceptions, we can just stop, reconfigure, and restart.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESTART) {
                    LimeLog.warning("Trying to restart decoder after CodecException");
                    try {
                        videoDecoder.stop();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        abandonDecoder(e);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the restart, let's use a bigger hammer
                        // and try a reset instead.
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESET);
                    }
                }

                // For "non-recoverable" exceptions on L+, we can call reset() to recover
                // without having to recreate the entire decoder again.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    LimeLog.warning("Trying to reset decoder after CodecException");
                    try {
                        videoDecoder.reset();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        abandonDecoder(e);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the reset, we'll have to resort to
                        // releasing and recreating the decoder now.
                    }
                }

                // If we _still_ haven't managed to recover, go for the nuclear option and just
                // throw away the old decoder and reinitialize a new one from scratch.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    LimeLog.warning("Trying to recreate decoder after CodecException");
                    videoDecoder.release();

                    try {
                        int err = initializeDecoder(true);
                        if (err != 0) {
                            throw new IllegalStateException("Decoder reset failed: " + err);
                        }
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        abandonDecoder(e);
                    } catch (IllegalStateException e) {
                        // If we failed to recover after all of these attempts, just crash
                        if (!reportedCrash) {
                            reportedCrash = true;
                            crashListener.notifyCrash(e);
                        }
                        throw new RendererException(this, e);
                    }
                }

                // Wake all quiesced threads and allow them to begin work again
                codecRecoveryThreadQuiescedFlags = 0;
                codecRecoveryMonitor.notifyAll();
            }
            else {
                // If we haven't quiesced all threads yet, wait to be signalled after recovery.
                // The final thread to be quiesced will handle the codec recovery.
                //
                // A finished recovery clears our flag, and that has to end the wait even if the type
                // is set again. A new recovery can be requested before we wake, and waiting for it
                // here would hang every codec thread, because our flag would never be set for it.
                while (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE
                        && (codecRecoveryThreadQuiescedFlags & quiescenceFlag) != 0) {
                    try {
                        LimeLog.info("Waiting to quiesce decoder threads: "+codecRecoveryThreadQuiescedFlags);
                        codecRecoveryMonitor.wait(1000);
                    } catch (InterruptedException e) {
                        e.printStackTrace();

                        // InterruptedException clears the thread's interrupt status. Since we can't
                        // handle that here, we will re-interrupt the thread to set the interrupt
                        // status back to true.
                        Thread.currentThread().interrupt();

                        break;
                    }
                }
            }
        }

        return true;
    }

    /**
     * Restarts the codec with input buffers that a frame of this size fits in. The frame itself is
     * lost, and the caller must request an IDR frame.
     *
     * <p>This used to crash the app. It still does if the codec was already asked for enough and gave
     * too little, because then no keyframe will ever fit.
     *
     * @param inputSize bytes the frame takes up, including any parameter sets written before it
     */
    private void restartWithLargerInputBuffers(int inputSize) {
        int newSize = InputBufferSizing.nextRequest(inputSize, requestedInputSize);
        if (newSize == InputBufferSizing.GIVE_UP) {
            IllegalArgumentException exception = new IllegalArgumentException(
                    "Frame of "+inputSize+" bytes too large for input buffer "+nextInputBuffer.limit()+
                    ", requested "+requestedInputSize);
            if (!reportedCrash) {
                reportedCrash = true;
                crashListener.notifyCrash(exception);
            }
            throw new RendererException(this, exception);
        }

        LimeLog.warning("Frame of "+inputSize+" bytes does not fit the decoder's "+
                nextInputBuffer.limit()+" byte input buffer; restarting with "+newSize);
        oversizedFrames++;
        requestedInputSize = newSize;

        // A recovery that is already pending will use the new size too
        raiseCodecRecovery(CR_RECOVERY_TYPE_RESTART);
        doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
    }

    /**
     * Gives up on the decoder because it cannot be configured on our Surface any more.
     *
     * <p>Usually that is because the Surface is gone and the user is leaving, which ends the stream
     * by itself. When it is not, nothing would: the connection stays up and every frame after this
     * one is accepted and dropped, so the last picture would stay on screen until the user quit.
     * {@code Game} is therefore told, and it can tell the two cases apart.
     *
     * <p>Called from {@link #doCodecRecovery} with every codec thread quiesced. {@link #videoDecoder}
     * may be null afterwards.
     */
    private void abandonDecoder(IllegalArgumentException e) {
        e.printStackTrace();

        boolean alreadyStopping = stopping;
        stopping = true;
        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);

        if (!alreadyStopping) {
            LimeLog.severe("Giving up on the decoder: it cannot be configured on this surface");
            crashListener.notifyDecoderGaveUp();
        }
    }

    /**
     * Asks for a recovery, which runs once every codec thread has reached
     * {@link #doCodecRecoveryIfRequired}. Does nothing if one at least as thorough is pending.
     *
     * <p>Takes the lock that {@link #prepareForStop} clears the request under, and looks at
     * {@code stopping} again while holding it. Without that a request could slip in after the
     * clearing, when some of the codec threads have already exited. The others would then wait for
     * them for good, and leaving the stream would hang.
     *
     * @return false if the stream is being stopped, so there will be no recovery
     */
    private boolean raiseCodecRecovery(int type) {
        synchronized (codecRecoveryMonitor) {
            if (stopping) {
                return false;
            }
            if (codecRecoveryType.get() < type) {
                codecRecoveryType.set(type);
            }
            return true;
        }
    }

    /**
     * Asks for a recovery after an error, unless there have been too many.
     *
     * @return true if the exception needs no further handling: a recovery is pending, or the stream
     *         is being stopped and it no longer matters
     */
    private boolean requestCodecRecovery(int type, IllegalStateException e) {
        synchronized (codecRecoveryMonitor) {
            if (stopping) {
                return true;
            }
            if (recoveryBudget.isSpent(SystemClock.uptimeMillis())) {
                return false;
            }

            LimeLog.warning(type == CR_RECOVERY_TYPE_RESTART ?
                    "Decoder requires a restart" : "Decoder requires a reset");
            e.printStackTrace();

            // An error from when the budget was spent has turned out not to be the end. Left in place
            // it would be reported for a later one, and keep the hang check in fetchNextInputBuffer()
            // from ever failing.
            initialException = null;
            return raiseCodecRecovery(type);
        }
    }

    /**
     * Classifies a codec exception and schedules recovery if it looks survivable.
     *
     * <p>Recovery is capped by {@link RecoveryBudget}, past which the exception is treated as fatal.
     *
     * @return true if the exception was transient and the caller should simply carry on
     */
    // Returns true if the exception is transient
    private boolean handleDecoderException(IllegalStateException e) {
        // Eat decoder exceptions if we're in the process of stopping
        if (stopping) {
            return false;
        }

        if (e instanceof CodecException) {
            CodecException codecExc = (CodecException) e;

            if (codecExc.isTransient()) {
                // We'll let transient exceptions go
                LimeLog.warning(codecExc.getDiagnosticInfo());
                return true;
            }

            LimeLog.severe(codecExc.getDiagnosticInfo());

            // A recoverable exception needs a restart. Anything else needs the codec rebuilt.
            if (requestCodecRecovery(codecExc.isRecoverable() ?
                    CR_RECOVERY_TYPE_RESTART : CR_RECOVERY_TYPE_RESET, e)) {
                // The recovery will take place when all threads reach doCodecRecoveryIfRequired().
                return false;
            }
        }
        else if (requestCodecRecovery(CR_RECOVERY_TYPE_RESET, e)) {
            // IllegalStateException was primarily used prior to the introduction of CodecException.
            // Recovery from this requires a full decoder reset.
            //
            // NB: CodecException is an IllegalStateException, so we must check for it first.
            return false;
        }

        // Only throw if we're not in the middle of codec recovery
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            //
            // There seems to be a race condition with decoder/surface teardown causing some
            // decoders to to throw IllegalStateExceptions even before 'stopping' is set.
            // To workaround this while allowing real exceptions to propagate, we will eat the
            // first exception. If we are still receiving exceptions 3 seconds later, we will
            // throw the original exception again.
            //
            if (initialException != null) {
                // This isn't the first time we've had an exception processing video
                if (SystemClock.uptimeMillis() - initialExceptionTimestamp >= EXCEPTION_REPORT_DELAY_MS) {
                    // It's been over 3 seconds and we're still getting exceptions. Throw the original now.
                    if (!reportedCrash) {
                        reportedCrash = true;
                        crashListener.notifyCrash(initialException);
                    }
                    throw initialException;
                }
            }
            else {
                // This is the first exception we've hit
                initialException = new RendererException(this, e);
                initialExceptionTimestamp = SystemClock.uptimeMillis();
            }
        }

        // Not transient
        return false;
    }

    /**
     * Vsync callback, used in balanced frame pacing only.
     *
     * <p>Presents at most one queued frame per vsync and re-arms itself. Presenting on the vsync
     * rather than as soon as frames arrive is what removes the microstutter you get when the
     * stream rate doesn't divide into the display rate, at the cost of up to one frame of
     * latency — which is why it isn't the default.
     *
     * <p>Runs on the dedicated Choreographer thread; see {@link #startChoreographerThread()}.
     */
    @Override
    public void doFrame(long frameTimeNanos) {
        // Split so the span can wrap the whole callback without the early returns below having to
        // carry a finally each. The stopping check stays outside it: a traced section on a
        // callback that does nothing is noise.
        if (stopping) {
            return;
        }

        if (ProfilingCategory.VIDEO) {
            Profiler.begin("MC.doFrame");
        }
        try {
            doFrameInternal(frameTimeNanos);
        } finally {
            if (ProfilingCategory.VIDEO) {
                Profiler.end();
            }
        }
    }

    private void doFrameInternal(long frameTimeNanos) {

        // Start of the window reported to ADPF, if a frame is presented below: when the most
        // recent frame was handed to the submit thread. A volatile read, no clock.
        long submitNanos = lastSubmitNanos;
        boolean presented = false;

        // Queried per frame on purpose: see startChoreographerThread(). getDisplay() can
        // return null where the old getDefaultDisplay() could not, so tolerate that.
        Display display = vsyncDisplay;
        if (display != null) {
            frameTimeNanos -= display.getAppVsyncOffsetNanos();
        }

        // Don't render unless a new frame is due. This prevents microstutter when streaming
        // at a frame rate that doesn't match the display (such as 60 FPS on 120 Hz).
        //
        // The threshold is keyed to the stream rate, not the display's, which is what makes this
        // correct under a variable refresh rate: it throttles to the stream when the display runs
        // faster, and passes every vsync when the display drops below the stream.
        long actualFrameTimeDeltaNs = frameTimeNanos - lastRenderedFrameTimeNanos;
        if (actualFrameTimeDeltaNs >= minPresentIntervalNanos) {
            // Render up to one frame when in frame pacing mode.
            //
            // NB: Since the queue limit is 2, we won't starve the decoder of output buffers
            // by holding onto them for too long. This also ensures we will have that 1 extra
            // frame of buffer to smooth over network/rendering jitter.
            int nextOutputBuffer = outputBufferQueue.poll();
            if (nextOutputBuffer != OutputBufferRing.EMPTY) {
                try {
                    if (ProfilingCategory.VIDEO) {
                        Profiler.begin("MC.releaseOutput");
                    }
                    try {
                        videoDecoder.releaseOutputBuffer(nextOutputBuffer, frameTimeNanos);
                    } finally {
                        if (ProfilingCategory.VIDEO) {
                            Profiler.end();
                        }
                    }

                    // The frame reached the display, so its span ends here.
                    if (ProfilingCategory.VIDEO) {
                        endFrameSpanForBuffer(nextOutputBuffer);
                    }

                    lastRenderedFrameTimeNanos = frameTimeNanos;
                    activeWindowVideoStats.totalFramesRendered++;
                    presented = true;
                } catch (IllegalStateException ignored) {
                    try {
                        // Try to avoid leaking the output buffer by releasing it without rendering
                        videoDecoder.releaseOutputBuffer(nextOutputBuffer, false);
                    } catch (IllegalStateException e) {
                        // This will leak nextOutputBuffer, but there's really nothing else we can do
                        e.printStackTrace();
                        handleDecoderException(e);
                    }
                }
            }
        }

        // Attempt codec recovery even if we have nothing to render right now. Recovery can still
        // be required even if the codec died before giving any output.
        doCodecRecoveryIfRequired(CR_FLAG_CHOREOGRAPHER);

        // Tell the scheduler how long this frame took from submit to release, so it can size
        // clocks to our deadline. Only when a frame was actually presented: a vsync that found
        // the ring empty would otherwise report an ever-growing duration and ask for clocks the
        // stream does not need. A non-positive duration is rejected by the API, so floor it at 1.
        //
        // The SDK_INT check is redundant at runtime - createPerformanceHintSession() returns early
        // below API 31, so a non-null session already implies the API level - but it is NOT dead
        // code and must stay. Lint's NewApi rule cannot infer the API level from the null check
        // and fails the release build without it, which is what CI gates on.
        PerformanceHintManager.Session session = perfHintSession;
        if (presented && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && session != null &&
                submitNanos != 0) {
            session.reportActualWorkDuration(Math.max(1, System.nanoTime() - submitNanos));
        }

        // Request another callback for next frame
        choreographer.postFrameCallback(this);
    }

    /**
     * Creates an ADPF performance hint session covering the threads on the frame-critical
     * path, telling the scheduler our per-frame deadline so it holds clocks there instead of
     * ramping reactively.
     *
     * Called once from the submit thread - moonlight-common-c's receive thread with direct submit,
     * or its decoder thread without - at the first IDR, by which point the renderer thread has
     * published its TID. The receive thread is the one that decrypts, recovers lost packets and puts
     * the frames together, so it has to be in the session either way. Without direct submit it never
     * calls into Java, and is looked up by its name, which costs a few milliseconds once.
     *
     * The session used to be created from the presenting thread and cover that thread alone, with the
     * reported window spanning only the release call: a few hundred microseconds against a 16.7 ms
     * target, so every frame told the governor the app was idle and the heavy thread was not in the
     * session at all. Now the session holds the receive and submit threads, the renderer thread and,
     * in BALANCED pacing, the Choreographer thread, and the window runs from submit to release (see
     * lastSubmitNanos).
     *
     * PerformanceHintManager is API 31, so this does nothing on an Android 11 box such as the
     * Shield TV. Failure is non-fatal: the session simply stays null and both report sites skip
     * the clock read entirely.
     */
    private void createPerformanceHintSession() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }

        PerformanceHintManager hintManager = activity.getSystemService(PerformanceHintManager.class);
        if (hintManager == null) {
            return;
        }

        // Duplicates are rejected by the API, hence distinct(). getThreadId() is -1
        // until the Choreographer thread has run, and one bad TID would cost the whole session.
        int submitTid = Process.myTid();
        int receiveTid = ThreadLookup.find(ThreadLookup.OWN_THREADS, "VideoRecv");
        int choreographerTid = choreographerHandlerThread != null ? choreographerHandlerThread.getThreadId() : 0;
        int[] tids = IntStream.of(submitTid, receiveTid, rendererTid, choreographerTid)
                .filter(tid -> tid > 0)
                .distinct()
                .toArray();

        // Target one stream frame interval. refreshRate here is the *stream* frame rate
        // passed to setup(), not the display's.
        targetFrameTimeNanos = 1000000000L / refreshRate;

        try {
            PerformanceHintManager.Session session = hintManager.createHintSession(tids, targetFrameTimeNanos);
            if (session != null) {
                LimeLog.info("Created ADPF hint session with target " +
                        (targetFrameTimeNanos / 1000000.0) + " ms for " + tids.length + " threads");
            }
            perfHintSession = session;
        } catch (Exception e) {
            // Device may not implement the hint API even on a supported API level
            LimeLog.warning("Unable to create ADPF hint session: " + e.getMessage());
            perfHintSession = null;
        }
    }

    /**
     * Closes the hint session, on the thread that reports to it, once that thread has stopped
     * reporting. Closing it from the UI thread in {@link #prepareForStop} raced the report sites:
     * a frame thread past its null check could call into a session whose native handle had just
     * been freed.
     */
    private void closePerfHintSession() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PerformanceHintManager.Session session = perfHintSession;
            perfHintSession = null;
            if (session != null) {
                session.close();
            }
        }
    }

    /**
     * Starts the vsync-driven presentation thread, in balanced pacing mode only. In every other
     * mode the renderer thread presents directly and this returns immediately.
     */
    private void startChoreographerThread() {
        if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
            // Not using Choreographer in this pacing mode
            return;
        }

        // We use a separate thread to avoid any main thread delays from delaying rendering
        choreographerHandlerThread = new HandlerThread("Video - Choreographer", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        choreographerHandlerThread.start();

        // Start the frame callbacks
        choreographerHandler = new Handler(choreographerHandlerThread.getLooper());

        // Resolve the Display handle once. The handle is stable; the DisplayInfo behind it is
        // refreshed by the platform on every getter call, which is what makes the per-frame
        // getAppVsyncOffsetNanos() in doFrame() correct across display mode changes.
        //
        // Do NOT cache the offset value itself. It is a property of the active display
        // configuration, and Android models refresh-rate switches (60<->120,
        // Surface.setFrameRate(), HDR mode changes on some TVs) as mode changes. Caching it
        // and refreshing via DisplayManager.DisplayListener does not work: that callback is
        // posted to a Handler, so doFrame() would keep applying a stale offset for the frames
        // between the actual switch and the callback running - i.e. wrong exactly during a
        // VRR transition. The per-frame call is a lock plus a cached lookup, which is
        // nothing against a frame budget.
        vsyncDisplay = activity.getDisplay();
        if (vsyncDisplay == null) {
            vsyncDisplay = activity.getSystemService(DisplayManager.class)
                    .getDisplay(Display.DEFAULT_DISPLAY);
        }

        choreographerHandler.post(new Runnable() {
            @Override
            public void run() {
                choreographer = Choreographer.getInstance();
                choreographer.postFrameCallback(MediaCodecDecoderRenderer.this);
            }
        });
    }

    /**
     * Starts the thread that drains decoded frames.
     *
     * <p>Outside balanced pacing it also presents them, dropping everything but the newest frame
     * so the display always shows the most recent one the decoder has produced. In balanced
     * pacing it only queues them for {@link #doFrame} to present on vsync.
     */
    private void startRendererThread()
    {
        rendererThread = new Thread() {
            @Override
            public void run() {
                // Thread.setPriority() below only sets the Java priority, which has little
                // effect on Android. Set the real scheduler priority here instead.
                //
                // URGENT_DISPLAY (-8) rather than DISPLAY (-4): this thread dequeues and
                // presents every frame, so it is the present path. NB this must be verified
                // on device - raising it too far can starve the decoder's own threads and
                // make frame times worse rather than better.
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);

                // Publish our TID so the ADPF hint session can include this thread
                rendererTid = Process.myTid();

                // Read the pacing mode once. Game writes prefConfig.framePacing before
                // startConnection() and never again, so these are fixed for the session - unlike
                // anything derived from the display, which is not. Reading the field per frame
                // meant two getfields each time round a loop that runs once per decoded frame.
                final boolean balancedPacing =
                        prefs.framePacing == PreferenceConfiguration.FRAME_PACING_BALANCED;
                final boolean neverDropFrames =
                        prefs.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS ||
                        prefs.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS;

                BufferInfo info = new BufferInfo();
                while (!stopping) {
                    try {
                        // Try to output a frame
                        int outIndex = videoDecoder.dequeueOutputBuffer(info, 50000);
                        if (outIndex >= 0) {
                            // Start of the window reported to ADPF: when the most recent frame
                            // was handed to us. With one frame in flight that is this frame; with
                            // two it is the newer one and the report runs short, which errs on the
                            // side of not asking for clocks. A volatile read, no clock.
                            long submitNanos = lastSubmitNanos;

                            long presentationTimeUs = info.presentationTimeUs;
                            int lastIndex = outIndex;

                            numFramesOut++;

                            // Render the latest frame now if frame pacing isn't in balanced mode
                            if (!balancedPacing) {
                                // Get the last output buffer in the queue
                                while ((outIndex = videoDecoder.dequeueOutputBuffer(info, 0)) >= 0) {
                                    videoDecoder.releaseOutputBuffer(lastIndex, false);

                                    // Superseded before it could be shown. Close its span here or
                                    // it stays open forever, and a trace full of unterminated
                                    // spans is harder to read than one that shows the drop.
                                    if (ProfilingCategory.VIDEO) {
                                        Profiler.endAsync(FRAME_SPAN_NAME,
                                                frameSpanCookie(presentationTimeUs));
                                    }

                                    numFramesOut++;

                                    lastIndex = outIndex;
                                    presentationTimeUs = info.presentationTimeUs;
                                }

                                if (ProfilingCategory.VIDEO) {
                                    Profiler.begin("MC.releaseOutput");
                                }
                                try {
                                    if (neverDropFrames) {
                                        // In max smoothness or cap FPS mode, we want to never drop
                                        // frames. A render timestamp of zero lies outside
                                        // SurfaceFlinger's drop window, so every frame is shown.
                                        videoDecoder.releaseOutputBuffer(lastIndex, 0);
                                    }
                                    else {
                                        // A timely render timestamp lets SurfaceFlinger drop this
                                        // frame if another is queued before the same vsync. On the
                                        // Shield this value is ignored and the input PTS takes its
                                        // place, which is why prepareInputBufferForData() draws the
                                        // PTS from this same clock in this mode - see
                                        // PresentationTimestamps.
                                        videoDecoder.releaseOutputBuffer(lastIndex, System.nanoTime());
                                    }
                                } finally {
                                    if (ProfilingCategory.VIDEO) {
                                        Profiler.end();
                                    }
                                }

                                // This thread presents in every mode except balanced, so the span
                                // closes here rather than in doFrame().
                                if (ProfilingCategory.VIDEO) {
                                    Profiler.endAsync(FRAME_SPAN_NAME,
                                            frameSpanCookie(presentationTimeUs));
                                }

                                activeWindowVideoStats.totalFramesRendered++;

                                // Redundant at runtime but required by lint's NewApi rule - see
                                // the matching report in doFrame(). Copied to a local because the
                                // field is cleared by closePerfHintSession() below.
                                PerformanceHintManager.Session session = perfHintSession;
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && session != null &&
                                        submitNanos != 0) {
                                    session.reportActualWorkDuration(
                                            Math.max(1, System.nanoTime() - submitNanos));
                                }
                            }
                            else {
                                // For balanced frame pacing case, the Choreographer callback will handle rendering.
                                // We just put all frames into the output buffer queue and let it handle things.

                                // Discard the oldest buffer if we've exceeded our limit.
                                //
                                // NB: We have to do this on the producer side because the consumer may not
                                // run for a while (if there is a huge mismatch between stream FPS and display
                                // refresh rate).
                                //
                                // Evicting and inserting are one call, so there is no window between
                                // them for the consumer to empty the ring. See OutputBufferRing for what
                                // used to go wrong here.
                                // Record the timestamp before the offer: once the buffer is in the
                                // ring the Choreographer thread may poll it immediately, and it
                                // has only the index to identify the frame by.
                                if (ProfilingCategory.VIDEO) {
                                    rememberTracedPts(lastIndex, presentationTimeUs);
                                }

                                int evictedIndex = outputBufferQueue.offerEvictingOldest(lastIndex);
                                if (evictedIndex != OutputBufferRing.EMPTY) {
                                    videoDecoder.releaseOutputBuffer(evictedIndex, false);

                                    // Dropped without ever being shown; close its span rather than
                                    // leaving it open.
                                    if (ProfilingCategory.VIDEO) {
                                        endFrameSpanForBuffer(evictedIndex);
                                    }
                                }

                                // Queue depth is only meaningful here: the ring is used solely in
                                // balanced pacing, and every other mode presents immediately.
                                if (ProfilingCategory.VIDEO) {
                                    Profiler.counter("video.queue_depth", outputBufferQueue.size());
                                }
                            }

                            if (ProfilingCategory.VIDEO) {
                                Profiler.counter("video.frames_in_flight", numFramesIn - numFramesOut);
                            }

                            // Add delta time to the totals (excluding probable outliers).
                            //
                            // Measured against the submit time we recorded ourselves, not against
                            // the presentation timestamp: the PTS carries moonlight-common-c's
                            // clock, and subtracting it from SystemClock put the result in no
                            // timebase at all. Every sample then failed the sanity check below and
                            // the overlay reported a flat 0.00 ms while the decoder was really
                            // taking several milliseconds a frame - and kept reporting 0.00
                            // through a decoder hang, which is when the number mattered most.
                            long delta = BuildConfig.DEBUG
                                    ? takeDecodeStartDelta(presentationTimeUs) : -1;
                            if (delta >= 0 && delta < 1000) {
                                activeWindowVideoStats.decoderTimeMs += delta;
                                if (!USE_FRAME_RENDER_TIME) {
                                    activeWindowVideoStats.totalTimeMs += delta;
                                }

                                if (BuildConfig.DEBUG) {
                                    // Same sanity window as the millisecond path above, applied
                                    // in microseconds so an outlier cannot poison the tail.
                                    long decUs = lastMatchedDecoderUs;
                                    long recvUs = lastMatchedRecvUs;
                                    if (decUs >= 0 && decUs < 1000000) {
                                        decoderHist.record(decUs);
                                        if (recvUs >= 0) {
                                            endToEndHist.record(recvUs + decUs);
                                        }

                                        // Per-window worst, for the overlay. The histogram above
                                        // is session-scoped by design and cannot answer "was the
                                        // last second bad", which is what someone watching the
                                        // overlay mid-stream is asking.
                                        if (decUs > activeWindowVideoStats.worstDecoderTimeUs) {
                                            activeWindowVideoStats.worstDecoderTimeUs = decUs;
                                        }

                                        // Log the tail samples with their position in the session
                                        // so they can be correlated against loss events and codec
                                        // restarts. Roughly six per 90 s run, so the cost of the
                                        // string build is not on any path that matters.
                                        if (decUs > 50000) {
                                            LimeLog.info("Slow frame at t+" +
                                                    ((SystemClock.uptimeMillis() - streamStartUptimeMs) / 1000.0)
                                                    + "s: " + (decUs / 1000.0) + "ms in decoder");
                                        }
                                    }
                                }
                            }
                        } else {
                            switch (outIndex) {
                                case MediaCodec.INFO_TRY_AGAIN_LATER:
                                    break;
                                case MediaCodec.INFO_OUTPUT_FORMAT_CHANGED:
                                    LimeLog.info("Output format changed");
                                    outputFormat = videoDecoder.getOutputFormat();
                                    LimeLog.info("New output format: " + outputFormat);
                                    break;
                                default:
                                    break;
                            }
                        }
                    } catch (IllegalStateException e) {
                        handleDecoderException(e);
                    } finally {
                        doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
                    }
                }

                // This thread is the one reporting to the session in every mode but BALANCED,
                // where the Choreographer thread closes it instead; see prepareForStop().
                if (!balancedPacing) {
                    closePerfHintSession();
                }
            }
        };
        rendererThread.setName("Video - Renderer (MediaCodec)");
        rendererThread.setPriority(Thread.NORM_PRIORITY + 2);
        rendererThread.start();
    }

    // Whether the performance overlay is on screen, refreshed on the stats tick below. Read from
    // the frame paths, written from the decode thread, hence volatile.
    private volatile boolean perfMetricsEnabled;

    // The overlay's time-series plots. Every other figure on the overlay is a number with no time
    // axis, so a step change, a spike and a slow drift read identically; these carry the axis.
    //
    // Built once and mutated in place, so a window rollover pushes four floats and formats three
    // labels rather than allocating a plot structure a second. Touched only on the overlay
    // handler, never on a frame path - the samples come from figures the stats window has already
    // computed, so collecting them costs nothing extra.
    private final SparklineSeries incomingFpsSeries = new SparklineSeries();
    private final SparklineSeries renderedFpsSeries = new SparklineSeries();
    private final SparklineSeries rttSeries = new SparklineSeries();
    // Decoder time is only measured in debug builds, so its plot exists only there rather than
    // drawing a flat zero - the same rule the debug-only text rows follow.
    private final SparklineSeries decoderTimeSeries =
            BuildConfig.DEBUG ? new SparklineSeries() : null;

    private List<SparklinePlot> perfPlots;
    private SparklinePlot fpsPlot;
    private SparklinePlot rttPlot;
    private SparklinePlot decoderPlot;

    // Plot colours. Incoming and rendered share an axis, so they have to be told apart at a glance
    // from across a room: cyan against amber rather than two shades of one hue.
    private static final int PLOT_COLOUR_INCOMING = 0xFF4FC3F7;
    private static final int PLOT_COLOUR_RENDERED = 0xFFFFB74D;
    private static final int PLOT_COLOUR_RTT = 0xFF81C784;
    private static final int PLOT_COLOUR_DECODER = 0xFFE57373;

    // Presentation gaps, measured from the codec's own render timestamps. Debug builds only.
    //
    // This is the counter that catches a frozen picture. "Rendering frame rate" counts frames
    // released to the surface, so it reported a healthy 60.02 FPS at a completely frozen screen
    // while the decoder discarded every frame it was handed. Render timestamps say what actually
    // reached the display.
    //
    // Counters rather than a log line per gap: logging here would mean up to sixty writes a second
    // on a callback thread during precisely the stall being diagnosed.
    //
    // The counters themselves now live in VideoStats, so they reset with the window. They used to
    // be volatile fields here that nothing ever cleared, which meant one hitch pinned the overlay's
    // worst-gap figure for the remainder of the stream. VideoStats is written from the decode
    // threads as well as from this callback thread, which is already true of totalFramesRendered
    // and is covered by that class's unsynchronised stance - the values are statistics, and a torn
    // read costs an odd number on screen for one second.
    private long lastPresentedFrameNanos;

    /**
     * Counts a frame the display actually showed, and notes how long it went without one. Called
     * once per presented frame on the codec's callback thread.
     */
    private void recordPresentedFrame(long renderTimeNanos) {
        activeWindowVideoStats.totalFramesPresented++;

        if (lastPresentedFrameNanos != 0) {
            long gapNanos = renderTimeNanos - lastPresentedFrameNanos;

            // Two frame intervals: one missed frame is noise at this granularity, and the
            // interval has to come from the stream rate rather than a constant because
            // refreshRate is whatever the stream negotiated.
            if (refreshRate > 0 && gapNanos > (2 * 1000000000L / refreshRate)) {
                final VideoStats activeWindow = activeWindowVideoStats;
                activeWindow.presentationGapCount++;

                if (gapNanos > activeWindow.worstPresentationGapNanos) {
                    activeWindow.worstPresentationGapNanos = gapNanos;
                }
            }
        }

        lastPresentedFrameNanos = renderTimeNanos;
    }

    // Submit times for frames the decoder still holds, so decode latency can be measured in one
    // clock. Debug builds only - see CLAUDE.md on keeping per-frame instrumentation out of
    // release. Sized well past any sane decoder's depth and never allocated on the hot path: both
    // operations are a bounded walk over a fixed array, which costs less than the map lookup the
    // obvious implementation would need.
    //
    // Gated on BuildConfig.DEBUG alone, deliberately, and not additionally on perfMetricsEnabled.
    // These feed the end-of-stream percentiles, and CLAUDE.md says to benchmark from that summary
    // rather than from the overlay precisely so the overlay's own cost is not attributed to the
    // change being measured. Requiring the overlay to be up in order to collect them made that
    // impossible: a run with the overlay off reported "Decoder: no samples" while receive-to-
    // enqueue, which was never so gated, filled normally. The trace markers alongside these make
    // the same choice via ProfilingCategory.VIDEO.
    private static final int DECODE_START_SLOTS = 16;
    private final long[] decodeStartPtsUs =
            BuildConfig.DEBUG ? new long[DECODE_START_SLOTS] : null;
    private final long[] decodeStartUptimeMs =
            BuildConfig.DEBUG ? new long[DECODE_START_SLOTS] : null;
    private int decodeStartPos;

    // Microsecond-resolution companions to the millisecond fields above, for the percentile
    // histograms. nanoTime() rather than uptimeMillis() because a decoder that holds a frame for
    // 1.4 ms is otherwise recorded as 1 or 2, and that quantisation is a large part of why the
    // session means are unusable. Both ends of the subtraction use the same clock, which is the
    // property the millisecond version had to be fixed to get - see takeDecodeStartDelta.
    private final long[] decodeStartNanos =
            BuildConfig.DEBUG ? new long[DECODE_START_SLOTS] : null;
    private final long[] decodeStartRecvUs =
            BuildConfig.DEBUG ? new long[DECODE_START_SLOTS] : null;

    // When the frame currently being submitted was received and enqueued, on moonlight-common-c's
    // clock. Carried from updateFrameCounters() to recordDecodeStart(), which measures how long the
    // frame took from there to the decoder, so that the end-to-end sample has no gap: with a decoder
    // thread of common-c's own there is a queue in between, and on every box there can be a wait for an
    // input buffer. Both run on the submit thread for a given frame. The first is -1 without a frame.
    private long pendingReceiveTimeUs = -1;
    private long pendingEnqueueTimeUs;

    // Debug-only percentile histograms. A session mean cannot tell a stream where every frame
    // takes 5 ms from one where most take 2 ms and a few take 60, and four identical 90-second
    // runs produced decoder means of 1, 4, 2 and 2 ms - noise wide enough to hide anything worth
    // finding.
    private final LatencyHistogram recvToEnqueueHist =
            BuildConfig.DEBUG ? new LatencyHistogram("Receive to enqueue") : null;
    private final LatencyHistogram enqueueToDecoderHist =
            BuildConfig.DEBUG ? new LatencyHistogram("Enqueue to decoder") : null;
    private final LatencyHistogram decoderHist =
            BuildConfig.DEBUG ? new LatencyHistogram("Decoder") : null;
    private final LatencyHistogram endToEndHist =
            BuildConfig.DEBUG ? new LatencyHistogram("End to end") : null;

    /** Perfetto track name for the per-frame async span. */
    private static final String FRAME_SPAN_NAME = "frame";

    /**
     * Presentation timestamp of each output buffer the renderer thread has handed to the ring,
     * indexed by MediaCodec buffer index.
     *
     * <p>Only needed for balanced frame pacing, where the producer and consumer are different
     * threads and {@link OutputBufferRing} carries an index but not a timestamp. The span's cookie
     * is derived from the timestamp, so the consumer has to be able to recover it.
     *
     * <p>A side table rather than two more arrays inside {@link OutputBufferRing}: widening that
     * class's signature would put the stores on the release hot path, where nothing could remove
     * them, whereas this whole field is null in release and every access to it sits behind
     * {@link ProfilingCategory#VIDEO}.
     *
     * <p>Written on the renderer thread and read on the Choreographer thread without
     * synchronisation, matching how the surrounding statistics are handled. A stale read closes
     * one span against the wrong cookie, which shows up as a single odd-looking span in a trace
     * rather than as bad data.
     *
     * <p>Sized well above any plausible output buffer count; an index outside it is treated as
     * "no span" rather than as an error, so an unusual codec cannot turn tracing into a crash.
     */
    private final long[] tracedPtsByBufferIndex =
            ProfilingCategory.VIDEO ? new long[64] : null;

    /**
     * Cookie identifying one frame's span across the threads that handle it.
     *
     * <p>The renderer threads know a buffer only by its presentation timestamp, never by frame
     * number, so the timestamp is the one identifier available on both sides. Truncating to 32
     * bits wraps about every 71 minutes, which cannot collide in practice because a span lives for
     * milliseconds.
     */
    private static int frameSpanCookie(long presentationTimeUs) {
        return (int) presentationTimeUs;
    }

    /**
     * Records a buffer's timestamp so {@link #endFrameSpanForBuffer} can recover it later.
     *
     * <p>Call only under {@link ProfilingCategory#VIDEO}: the side table is null otherwise, which
     * is what keeps it out of release entirely. The guard belongs at the call site rather than in
     * here so javac can fold the whole thing away.
     */
    private void rememberTracedPts(int bufferIndex, long presentationTimeUs) {
        if (bufferIndex >= 0 && bufferIndex < tracedPtsByBufferIndex.length) {
            tracedPtsByBufferIndex[bufferIndex] = presentationTimeUs;
        }
    }

    /**
     * Closes the span for a buffer identified only by its index, which is all the consumer side of
     * the ring has. Does nothing if the index was never recorded.
     *
     * <p>Call only under {@link ProfilingCategory#VIDEO}, for the reason given on
     * {@link #rememberTracedPts}.
     */
    private void endFrameSpanForBuffer(int bufferIndex) {
        if (bufferIndex >= 0 && bufferIndex < tracedPtsByBufferIndex.length) {
            Profiler.endAsync(FRAME_SPAN_NAME, frameSpanCookie(tracedPtsByBufferIndex[bufferIndex]));
        }
    }

    {
        if (BuildConfig.DEBUG) {
            // -1 rather than the default 0, so an empty slot can never match a real timestamp.
            // Guarded because the array itself is null in release.
            java.util.Arrays.fill(decodeStartPtsUs, -1);
        }
    }

    /** Records when a frame went into the decoder, keyed by the timestamp it was submitted with. */
    private void recordDecodeStart(long timestampUs) {
        decodeStartPtsUs[decodeStartPos] = timestampUs;
        decodeStartUptimeMs[decodeStartPos] = SystemClock.uptimeMillis();
        decodeStartNanos[decodeStartPos] = System.nanoTime();
        if (pendingReceiveTimeUs >= 0) {
            long nowUs = MoonBridge.getMicroseconds();
            enqueueToDecoderHist.record(nowUs - pendingEnqueueTimeUs);
            decodeStartRecvUs[decodeStartPos] = nowUs - pendingReceiveTimeUs;
            // Parameter sets come through here too, ahead of their frame, and have no times
            pendingReceiveTimeUs = -1;
        }
        else {
            decodeStartRecvUs[decodeStartPos] = -1;
        }
        decodeStartPos = (decodeStartPos + 1) % DECODE_START_SLOTS;
    }

    // Uptime of the first frame submitted, so debug logging can place an event in the session
    // rather than on the wall clock. Debug-only; never read in release.
    private long streamStartUptimeMs;

    // Set by takeDecodeStartDelta() when it matches a slot, so the caller can pair the decoder
    // time it just measured with that frame's time from receive to decoder. Single-threaded with
    // respect to the output loop, which is the only reader.
    private long lastMatchedRecvUs = -1;
    private long lastMatchedDecoderUs = -1;

    /**
     * @return milliseconds the decoder held this frame, or -1 if its submit time is no longer
     *         known - which happens after a recovery, or if the decoder buffers more frames than
     *         there are slots. Callers treat -1 as "no sample", so it is simply not counted.
     */
    private long takeDecodeStartDelta(long timestampUs) {
        for (int i = 0; i < DECODE_START_SLOTS; i++) {
            if (decodeStartPtsUs[i] == timestampUs) {
                // Clear the slot so a stale entry can't match a later frame that happens to
                // reuse the timestamp after a recovery resets the sequence.
                decodeStartPtsUs[i] = -1;
                lastMatchedDecoderUs = (System.nanoTime() - decodeStartNanos[i]) / 1000;
                lastMatchedRecvUs = decodeStartRecvUs[i];
                return SystemClock.uptimeMillis() - decodeStartUptimeMs[i];
            }
        }

        return -1;
    }

    /**
     * Obtains an input buffer to write the next decode unit into, blocking until one is free.
     *
     * <p>A decoder that stops returning input buffers is hung, and is tolerated only briefly:
     * the user is watching a frozen picture. The wait is therefore bounded by
     * {@link #DECODER_HANG_THRESHOLD_MS} rather than running until {@code stopping} is set.
     * Without that bound the wait was unbounded and the hang check below sat after it, so a
     * genuine hang spun here forever and was never reported — the report could only fire once
     * the user gave up and quit, by which time it was indistinguishable from ordinary shutdown.
     *
     * <p>A codec recovery that another thread has asked for comes first, both before a buffer is
     * handed out and while waiting for one. That thread is already parked, so this one has to join
     * it before anything can move again.
     *
     * @return true if {@link #nextInputBuffer} is ready to be filled. False means the caller must
     *         request an IDR frame.
     */
    private boolean fetchNextInputBuffer() {
        long startTime;
        boolean codecRecovered;

        if (nextInputBuffer != null) {
            // We already have an input buffer, taken by prefetchInputBuffer() after the last frame. The decoder
            // may have failed since then, and usually it is the renderer thread that finds out. A
            // codec that fails can release its buffers on the spot, and native writes picture data
            // through a raw pointer, so handing this one out would mean writing to freed memory.
            // Recover first, which also drops the buffer. In the usual case this is one volatile
            // read.
            return !doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        startTime = SystemClock.uptimeMillis();

        // Traced, unlike dequeueOutputBuffer: this one blocking wide means the decoder is
        // genuinely backed up, whereas the output side blocks on every idle iteration by design
        // and a span there would say nothing.
        if (ProfilingCategory.VIDEO) {
            Profiler.begin("MC.fetchInputBuffer");
        }
        try {
            // If we don't have an input buffer index yet, fetch one now.
            //
            // Bounded by the hang threshold so a decoder that never returns a buffer falls out
            // of here and gets reported while the stream is still up. Each iteration has
            // already blocked 10 ms inside dequeueInputBuffer(), so the clock read costs
            // nothing measurable and never runs at all in the steady state - the common case
            // returns on the first call.
            //
            // Also given up as soon as a recovery is pending. The renderer thread is then parked
            // until this thread joins it, so it returns no output buffers, and a decoder that needs
            // one back before it accepts more input would keep us here for the whole threshold.
            while (nextInputBufferIndex < 0 && !stopping &&
                    codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
                nextInputBufferIndex = videoDecoder.dequeueInputBuffer(10000);

                if (nextInputBufferIndex < 0 &&
                        SystemClock.uptimeMillis() - startTime >= DECODER_HANG_THRESHOLD_MS) {
                    break;
                }
            }

            resolveNextInputBuffer();
        } catch (IllegalStateException e) {
            handleDecoderException(e);
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);

            if (ProfilingCategory.VIDEO) {
                Profiler.end();
            }
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        // prepareForStop() deliberately breaks the wait above, so reaching here with 'stopping'
        // set says nothing about the decoder's health. A codec backpressured for several
        // seconds - after heavy packet loss, say - that the user then quits would otherwise
        // clear the hang threshold on the way out and record a crash that never happened.
        // Bail before the timing checks so teardown does not count as a long dequeue either.
        if (stopping) {
            return false;
        }

        int deltaMs = (int)(SystemClock.uptimeMillis() - startTime);

        // Counted, not logged: during a backlog this fires for every decode unit, and a log line
        // is a string build on the receive thread while it is already behind. The count reaches
        // the end-of-stream summary; the hang threshold below covers the pathological case.
        if (deltaMs >= 20) {
            activeWindowVideoStats.longInputDequeues++;
            activeWindowVideoStats.worstInputDequeueMs =
                    Math.max(activeWindowVideoStats.worstInputDequeueMs, deltaMs);
        }

        if (nextInputBuffer == null) {
            // The decoder has refused us a buffer for the whole threshold and no other exception
            // was reported, so call it hung.
            if (deltaMs >= DECODER_HANG_THRESHOLD_MS && initialException == null) {
                DecoderHungException decoderHungException = new DecoderHungException(deltaMs);
                if (!reportedCrash) {
                    reportedCrash = true;
                    crashListener.notifyCrash(decoderHungException);
                }
                throw new RendererException(this, decoderHungException);
            }

            return false;
        }

        return true;
    }

    /** Gets the memory behind {@link #nextInputBufferIndex}, if there is one. */
    private void resolveNextInputBuffer() {
        if (nextInputBufferIndex >= 0) {
            nextInputBuffer = videoDecoder.getInputBuffer(nextInputBufferIndex);
            if (nextInputBuffer == null) {
                // According to the Android docs, getInputBuffer() can return null "if the
                // index is not a dequeued input buffer". I don't think this ever should
                // happen but if it does, let's try to get a new input buffer next time.
                nextInputBufferIndex = -1;
            }
        }
    }

    /**
     * Takes the buffer for the next frame if the decoder has one free, so that frame does not have
     * to ask. Never waits: no frame needs the buffer yet.
     *
     * <p>It used to wait, for up to {@link #DECODER_HANG_THRESHOLD_MS}. Under direct submit this is
     * the thread that reads video packets from the socket, so while a busy decoder kept it here the
     * socket's buffer filled up and the kernel threw packets away. A decoder that was only slow for
     * a moment then looked like a bad network. Now the next frame waits for its buffer in
     * {@link #fetchNextInputBuffer}, and only once all of it has arrived.
     *
     * @return false if a codec recovery ran or is needed, so the caller must request an IDR frame.
     *         Having no buffer yet is not a failure.
     */
    private boolean prefetchInputBuffer() {
        boolean codecRecovered;

        try {
            nextInputBufferIndex = videoDecoder.dequeueInputBuffer(0);
            resolveNextInputBuffer();

            if (nextInputBuffer == null) {
                numPrefetchMisses++;
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        return !codecRecovered;
    }

    /** {@inheritDoc} Starts the presentation threads; the codec itself is already running. */
    @Override
    public void start() {
        startRendererThread();
        startChoreographerThread();
    }

    /**
     * First half of teardown: signals the threads to wind down and releases the resources that
     * reference them, without touching the codec itself.
     *
     * <p>Separate from {@link #stop()} because moonlight-common-c may still be submitting decode
     * units when the UI decides to leave; this lets the UI stop the presentation side promptly
     * while the connection unwinds at its own pace.
     */
    // !!! May be called even if setup()/start() fails !!!
    public void prepareForStop() {
        // Let the decoding code know to ignore codec exceptions now
        stopping = true;

        // Overlay updates still waiting for the main thread must not run once the connection is gone
        overlayHandler.removeCallbacksAndMessages(null);

        // Halt the rendering thread
        if (rendererThread != null) {
            rendererThread.interrupt();
        }

        // Stop any active codec recovery operations
        synchronized (codecRecoveryMonitor) {
            codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
            codecRecoveryMonitor.notifyAll();
        }

        // Post a quit message to the Choreographer looper (if we have one)
        if (choreographerHandler != null) {
            choreographerHandler.post(new Runnable() {
                @Override
                public void run() {
                    // In BALANCED pacing this thread is the one reporting to the ADPF session,
                    // so it closes it, after its last doFrame() and before its own exit. The
                    // renderer thread does the same in every other mode.
                    closePerfHintSession();

                    // Don't allow any further messages to be queued
                    choreographerHandlerThread.quit();

                    // Deregister the frame callback (if registered)
                    Choreographer.getInstance().removeFrameCallback(MediaCodecDecoderRenderer.this);
                }
            });
        }

        // The stream counters are otherwise only reachable by crashing: their one formatter lives
        // in RendererException, so a session that ended cleanly - which is every session worth
        // measuring - printed nothing at all. Once per stream, off every frame path, debug only.
        //
        // warning() rather than info() because the debug build sets minifyEnabled too, and
        // proguard-rules.pro declares LimeLog.info() free of side effects so R8 may delete the call
        // outright - AGP claims it disables optimizations for debuggable builds, which would spare
        // it, but that is a guarantee about the toolchain rather than about this rule. warning() is
        // preserved by that file on purpose, so it survives either way. This is the one build that
        // can emit this line; it is not worth making it depend on a shrinker detail.
        //
        // Once, because stop() calls this method again unconditionally. That has a flag of its own
        // rather than going by 'stopping', which abandonDecoder() sets before this has ever run.
        if (BuildConfig.DEBUG && !streamSummaryLogged) {
            streamSummaryLogged = true;
            LimeLog.warning("Stream summary:"+RendererException.DELIMITER+buildStreamSummary(this));
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Joins the presentation threads so that nothing is inside the codec by the time
     * {@link #cleanup()} releases it.
     */
    @Override
    public void stop() {
        // May be called already, but we'll call it now to be safe
        prepareForStop();

        // Wait for the Choreographer looper to shut down (if we have one)
        if (choreographerHandlerThread != null) {
            try {
                choreographerHandlerThread.join();
            } catch (InterruptedException e) {
                e.printStackTrace();

                // InterruptedException clears the thread's interrupt status. Since we can't
                // handle that here, we will re-interrupt the thread to set the interrupt
                // status back to true.
                Thread.currentThread().interrupt();
            }
        }

        // Wait for the renderer thread to shut down
        try {
            rendererThread.join();
        } catch (InterruptedException e) {
            e.printStackTrace();

            // InterruptedException clears the thread's interrupt status. Since we can't
            // handle that here, we will re-interrupt the thread to set the interrupt
            // status back to true.
            Thread.currentThread().interrupt();
        }
    }

    /** {@inheritDoc} Releases the codec. Only safe once {@link #stop()} has joined the threads. */
    @Override
    public void cleanup() {
        // Null if recovery had to replace the decoder and could not; see abandonDecoder()
        if (videoDecoder != null) {
            videoDecoder.release();
        }
    }

    /**
     * Starts the stream with the HDR metadata this host announced last time. If it announces the same
     * again, {@link #setHdrMode} has nothing to do and the restart at the start of every HDR stream is
     * gone. Call before the connection starts, and only for a stream that may be HDR.
     *
     * @param hdrMetadata see {@link HdrMetadataMemory#expected()}
     */
    public void setExpectedHdrMetadata(byte[] hdrMetadata) {
        expectedHdrMetadata = hdrMetadata;
        currentHdrMetadata = hdrMetadata;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The mastering metadata is part of the codec configuration, so a change means restarting
     * the codec. The early returns matter: HDR mode is re-announced routinely, and restarting on
     * every announcement would drop frames for no reason. The first announcement of a stream is
     * usually no change either; see {@link #setExpectedHdrMetadata}.
     *
     * @param hdrMetadata CTA-861.3 mastering display metadata, or null when HDR is off
     */
    @Override
    public void setHdrMode(boolean enabled, byte[] hdrMetadata) {
        // Wait out any recovery in progress. It may already have read the old metadata, and it
        // clears the recovery type when it finishes, so a change made meanwhile would be lost.
        // Only common-c's callback thread waits here, which rumble and LED updates share.
        synchronized (codecRecoveryMonitor) {
            if (stopping) {
                // The codec threads are exiting, so a new recovery could wait forever for them
                return;
            }

            if (currentHdrMetadata != null && (!enabled || hdrMetadata == null)) {
                currentHdrMetadata = null;
            }
            else if (enabled && hdrMetadata != null && !Arrays.equals(currentHdrMetadata, hdrMetadata)) {
                currentHdrMetadata = hdrMetadata;
            }
            else {
                // Nothing to do
                return;
            }

            // If we reach this point, we need to restart the MediaCodec instance to
            // pick up the HDR metadata change. This will happen on the next input
            // or output buffer.

            // An expected "recovery", which must not count against the ones errors may need
            recoveryBudget.reset();
            hdrRestarts++;

            raiseCodecRecovery(CR_RECOVERY_TYPE_RESTART);
        }
    }

    /**
     * Submits the filled input buffer to the decoder.
     *
     * @param timestampUs presentation timestamp: {@code System.nanoTime()} in microseconds under
     *                    min-latency pacing, moonlight-common-c's enqueue time otherwise (see
     *                    {@link PresentationTimestamps}); also the key the decoder-latency ring
     *                    matches output frames to input by
     * @param codecFlags  {@code MediaCodec.BUFFER_FLAG_*} for this buffer
     * @return true if the buffer was accepted. False means the caller must request an IDR frame,
     *         because whatever was queued before it can no longer be decoded.
     */
    private boolean queueNextInputBuffer(long timestampUs, int codecFlags) {
        boolean codecRecovered;

        if (ProfilingCategory.VIDEO) {
            Profiler.begin("MC.queueInputBuffer");
        }
        try {
            if (BuildConfig.DEBUG) {
                recordDecodeStart(timestampUs);
            }

            videoDecoder.queueInputBuffer(nextInputBufferIndex,
                    0, nextInputBuffer.position(),
                    timestampUs, codecFlags);

            // We need a new buffer now
            nextInputBufferIndex = -1;
            nextInputBuffer = null;
        } catch (IllegalStateException e) {
            if (handleDecoderException(e)) {
                // We encountered a transient error. In this case, just hold onto the buffer
                // (to avoid leaking it), clear it, and keep it for the next frame. We'll return
                // false to trigger an IDR frame to recover.
                nextInputBuffer.clear();
            }
            else {
                // We encountered a non-transient error. In this case, we will simply leak the
                // buffer because we cannot be sure we will ever succeed in queuing it.
                nextInputBufferIndex = -1;
                nextInputBuffer = null;
            }
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);

            if (ProfilingCategory.VIDEO) {
                Profiler.end();
            }
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        // Fetch a new input buffer now while we have some time between frames
        // to have it ready immediately when the next frame arrives.
        //
        // We must propagate the return value here in order to properly handle
        // codec recovery happening in prefetchInputBuffer(). If we don't, we'll
        // never get an IDR frame to complete the recovery process.
        return prefetchInputBuffer();
    }

    /**
     * Applies this decoder's workarounds to an H.264 SPS.
     *
     * <p>Runs once per SPS, so only on IDR frames of an H.264 stream. The parsing and rewriting are
     * done natively by mini-sps-patcher, which the other Moonlight clients also use.
     *
     * @return the patched SPS with its start code, or an unmodified copy if it could not be parsed
     */
    private byte[] patchH264Sps(byte[] spsData, int spsLength) {
        // In both of these, 0 leaves the host's value alone
        int levelIdc = 0;
        int numRefFrames = 0;

        // Some decoders rely on H264 level to decide how many buffers are needed
        // Since we only need one frame buffered, we'll set the level as low as we can
        // for known resolution combinations. Reference frame invalidation may need
        // these, so leave them be for those decoders.
        if (!refFrameInvalidationActive) {
            if (initialWidth <= 720 && initialHeight <= 480 && refreshRate <= 60) {
                // Max 5 buffered frames at 720x480x60
                LimeLog.info("Patching level_idc to 31");
                levelIdc = 31;
            }
            else if (initialWidth <= 1280 && initialHeight <= 720 && refreshRate <= 60) {
                // Max 5 buffered frames at 1280x720x60
                LimeLog.info("Patching level_idc to 32");
                levelIdc = 32;
            }
            else if (initialWidth <= 1920 && initialHeight <= 1080 && refreshRate <= 60) {
                // Max 4 buffered frames at 1920x1080x64
                LimeLog.info("Patching level_idc to 42");
                levelIdc = 42;
            }
            else {
                // Leave the profile alone (currently 5.0)
            }
        }

        // TI OMAP4 requires a reference frame count of 1 to decode successfully. Exynos 4
        // also requires this fixup.
        //
        // I'm doing this fixup for all devices because I haven't seen any devices that
        // this causes issues for. At worst, it seems to do nothing and at best it fixes
        // issues with video lag, hangs, and crashes.
        //
        // It does break reference frame invalidation, so we will not do that for decoders
        // where we've enabled reference frame invalidation.
        if (!refFrameInvalidationActive) {
            LimeLog.info("Patching num_ref_frames in SPS");
            numRefFrames = 1;
        }

        // The SPS that comes in the current H264 bytestream doesn't set bitstream_restriction_flag
        // or max_dec_frame_buffering which increases decoding latency on Tegra.
        //
        // Some devices throw errors if maxDecFrameBuffering < numRefFrames, so the patcher sets it
        // to numRefFrames. The other restrictions are only filled in if the host sent none.
        int flags = MoonBridge.H264_SPS_PATCH_FLAG_ADD_OR_PATCH_BITSTREAM_RESTRICTIONS;

        // Clear constraint flags 4 & 5 in case the host set them. With High profile they mean
        // Constrained High, which some decoders (Marvell, Exynos 4) don't like. Upstream stopped
        // clearing them on Android 8 and later.
        flags |= MoonBridge.H264_SPS_PATCH_FLAG_CLEAR_CONSTRAINT_FLAGS_4_5;

        // The 0 keeps the host's profile
        byte[] patchedSps = MoonBridge.patchH264Sps(spsData, spsLength, levelIdc, numRefFrames,
                0, flags);
        if (patchedSps == null) {
            LimeLog.warning("Failed to patch H.264 SPS; passing it through unmodified");
            return Arrays.copyOf(spsData, spsLength);
        }
        return patchedSps;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The hot path: called from moonlight-common-c's decode thread for every decode unit, and
     * responsible for stats, parameter-set handling, the per-device bitstream fixups, and getting
     * the data into the codec.
     *
     * <p>Parameter sets get special treatment. They are cached so they can be replayed after a
     * codec restart, and an H.264 SPS is rewritten first so the decoder buffers as few frames as
     * possible; see {@link #patchH264Sps}.
     *
     * @return {@code MoonBridge.DR_OK}, or {@code DR_NEED_IDR} to ask the host for a fresh IDR
     *         frame when the decoder has lost its state
     */
    @Override
    public int submitDecodeUnit(byte[] decodeUnitData, int decodeUnitLength, int decodeUnitType,
                                int frameNumber, int frameType, char frameHostProcessingLatency,
                                long receiveTimeUs, long enqueueTimeUs) {
        if (stopping) {
            // Don't bother if we're stopping
            return MoonBridge.DR_OK;
        }

        updateFrameTracking(frameNumber, frameType);

        boolean csdSubmittedForThisFrame = false;

        // IDR frames require special handling for CSD buffer submission
        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            // H264 SPS
            if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS && (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                numSpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                spsBuffers.add(patchH264Sps(decodeUnitData, decodeUnitLength));
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_VPS) {
                numVpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                vpsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            // Only the HEVC SPS hits this path (H.264 is handled above)
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS) {
                numSpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                spsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_PPS) {
                numPpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                ppsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else {
                int csdResult = submitCsdBeforePicData();
                if (csdResult == CSD_FAILED) {
                    return MoonBridge.DR_NEED_IDR;
                }
                csdSubmittedForThisFrame = (csdResult == CSD_SUBMITTED);
            }
        }

        updateFrameCounters(frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs);

        if (!prepareInputBufferForData(decodeUnitLength, frameType, enqueueTimeUs, csdSubmittedForThisFrame)) {
            return MoonBridge.DR_NEED_IDR;
        }

        // Copy data from our buffer list into the input buffer
        nextInputBuffer.put(decodeUnitData, 0, decodeUnitLength);

        if (!queueNextInputBuffer(pendingTimestampUs, pendingCodecFlags)) {
            return MoonBridge.DR_NEED_IDR;
        }

        return MoonBridge.DR_OK;
    }

    /**
     * Per-frame bookkeeping done before anything touches the codec: loss detection, discarding
     * stale parameter sets at an IDR boundary, and rolling the measurement window over.
     *
     * <p>Shared by both submission paths so the statistics do not depend on which one a decode
     * unit arrived through.
     */
    private void updateFrameTracking(int frameNumber, int frameType) {
        final VideoStats activeWindow = activeWindowVideoStats;

        if (lastFrameNumber == 0) {
            activeWindow.measurementStartTimestamp = SystemClock.uptimeMillis();
            if (BuildConfig.DEBUG) {
                streamStartUptimeMs = activeWindow.measurementStartTimestamp;
            }
        } else if (frameNumber != lastFrameNumber && frameNumber != lastFrameNumber + 1) {
            // We can receive the same "frame" multiple times if it's an IDR frame.
            // In that case, each frame start NALU is submitted independently.
            activeWindow.framesLost += frameNumber - lastFrameNumber - 1;
            activeWindow.totalFrames += frameNumber - lastFrameNumber - 1;
            activeWindow.frameLossEvents++;

            if (BuildConfig.DEBUG) {
                // When in the session a loss happened, to test whether the recurring single
                // loss event is a startup artefact (a display mode switch renegotiating HDMI)
                // rather than network loss, and whether it coincides with the decoder tail.
                // Inside the loss branch, which a healthy stream never takes.
                LimeLog.info("Frame loss at t+" +
                        ((SystemClock.uptimeMillis() - streamStartUptimeMs) / 1000.0) + "s: " +
                        (frameNumber - lastFrameNumber - 1) + " frames");
            }
        }

        boolean frameAdvanced = lastFrameNumber != frameNumber;

        // Reset CSD data for each IDR frame
        if (frameAdvanced && frameType == MoonBridge.FRAME_TYPE_IDR) {
            vpsBuffers.clear();
            spsBuffers.clear();
            ppsBuffers.clear();
        }

        lastFrameNumber = frameNumber;

        // Only consider flipping the window when the frame number has actually moved on. This
        // runs per decode unit, and an IDR frame arrives as several - VPS, SPS, PPS and then the
        // picture data - so the clock was being read four or five times over for one frame's
        // worth of statistics. The window is a whole second, so evaluating its boundary a frame
        // late changes nothing it measures.
        if (!frameAdvanced) {
            return;
        }

        // Flip stats windows roughly every second. Read once and reused below: apart from the PTS
        // that prepareInputBufferForData() takes from System.nanoTime() in min-latency pacing,
        // this is the only clock read left on the steady-state path, and the window that closes
        // here and the one that opens should meet at the same instant rather than a few
        // microseconds apart.
        final long nowUptimeMs = SystemClock.uptimeMillis();
        if (nowUptimeMs >= activeWindow.measurementStartTimestamp + 1000) {
            // Cache the overlay's visibility for the per-frame paths. They need it 60 times a
            // second and this is the only place already asking, so they read a field rather than
            // making an interface call. Visibility rather than the preference: the game menu's
            // toggle flips it mid-stream without touching prefConfig.
            perfMetricsEnabled = perfListener.isPerfOverlayVisible();

            if (perfMetricsEnabled) {
                // Snapshot here, format on the main thread. This runs on the decode thread, and
                // building the text meant a dozen resource lookups, three JNI stats calls, a
                // TrafficStats sample and a StringBuilder on the frame path once a second.
                //
                // The snapshot is required regardless: activeWindowVideoStats is cleared a few
                // lines below, so the formatter cannot be handed a live reference. The frame
                // rates are computed here too, since they derive from the time elapsed since the
                // window opened and would drift by however long the thread hop took.
                final VideoStats lastTwo = new VideoStats();
                lastTwo.add(lastWindowVideoStats);
                lastTwo.add(activeWindow);

                final VideoStatsFps fps = lastTwo.getFps(nowUptimeMs);
                final String decoder;

                if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                    decoder = avcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
                    decoder = hevcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
                    decoder = av1Decoder.getName();
                } else {
                    decoder = "(unknown)";
                }

                overlayHandler.post(() -> {
                    // The text asks common-c for the round trip time, which takes a lock that is
                    // destroyed when the connection stops. Bionic aborts the process on that.
                    if (stopping) {
                        return;
                    }

                    updatePerfPlots(lastTwo, fps);
                    perfListener.onPerfPlots(perfPlots);
                    perfListener.onPerfUpdate(buildPerfOverlayText(lastTwo, fps, decoder));
                });
            }

            globalVideoStats.add(activeWindow);
            lastWindowVideoStats.copy(activeWindow);
            activeWindow.clear();
            activeWindow.measurementStartTimestamp = nowUptimeMs;
        }
    }

    /**
     * Accumulates the per-decode-unit counters. Shared by both submission paths, and separate
     * from {@link #updateFrameTracking} because the parameter set handling runs between them.
     */
    private void updateFrameCounters(char frameHostProcessingLatency, long receiveTimeUs, long enqueueTimeUs) {
        final VideoStats activeWindow = activeWindowVideoStats;

        if (frameHostProcessingLatency != 0) {
            if (activeWindow.minHostProcessingLatency != 0) {
                activeWindow.minHostProcessingLatency = (char) Math.min(activeWindow.minHostProcessingLatency, frameHostProcessingLatency);
            } else {
                activeWindow.minHostProcessingLatency = frameHostProcessingLatency;
            }
            activeWindow.framesWithHostProcessingLatency += 1;
        }
        activeWindow.maxHostProcessingLatency = (char) Math.max(activeWindow.maxHostProcessingLatency, frameHostProcessingLatency);
        activeWindow.totalHostProcessingLatency += frameHostProcessingLatency;

        activeWindow.totalFramesReceived++;
        activeWindow.totalFrames++;

        if (!FRAME_RENDER_TIME_ONLY) {
            // Count time from first packet received to enqueue time as receive time. The time from
            // there to the decoder is in none of the release figures, because it would take another
            // clock read per frame. Debug builds have enqueueToDecoderHist for it.
            long recvToEnqueueUs = enqueueTimeUs - receiveTimeUs;
            activeWindow.totalTimeMs += recvToEnqueueUs / 1000;

            // Kept in release, unlike the rest of the instrumentation here, because it is a
            // compare against a value the line above already computed - no clock read, no
            // allocation, one predictable not-taken branch per decode unit. The mean beside it
            // cannot show a hitch: a single 200 ms frame moves a sixty-frame average by 3 ms and
            // then vanishes when the window rolls. Without this the release overlay cannot answer
            // the one question it gets opened for.
            if (recvToEnqueueUs > activeWindow.worstRecvToEnqueueUs) {
                activeWindow.worstRecvToEnqueueUs = recvToEnqueueUs;
            }
        }

        if (BuildConfig.DEBUG) {
            // Full microsecond resolution, unlike the truncating division above. Carried to
            // recordDecodeStart() so the rest of the way can be added to it per frame.
            pendingReceiveTimeUs = receiveTimeUs;
            pendingEnqueueTimeUs = enqueueTimeUs;
            recvToEnqueueHist.record(enqueueTimeUs - receiveTimeUs);
        }
    }

    // Outcomes of submitCsdBeforePicData()
    private static final int CSD_NOT_NEEDED = 0;
    private static final int CSD_SUBMITTED = 1;
    private static final int CSD_FAILED = 2;

    /**
     * Submits the accumulated parameter sets ahead of the first picture data of an IDR frame.
     *
     * <p>Despite living among the parameter set handling, this runs on the <em>picture data</em>
     * decode unit, not on the parameter sets themselves: the SPS, PPS and VPS are cached as they
     * arrive, and this flushes them the moment the frame data that needs them shows up. Both
     * submission paths must call it, or a decoder never receives parameter sets at all.
     *
     * <p>AV1 is excluded because its sequence header travels in the frame data rather than as
     * separate parameter set NALUs.
     *
     * @return {@link #CSD_SUBMITTED} if parameter sets were queued, {@link #CSD_NOT_NEEDED} if
     *         they were not required, or {@link #CSD_FAILED} if the caller must request an IDR
     */
    private int submitCsdBeforePicData() {
        // Per IDR rather than per frame, and only until it has been tried once. The first frame
        // of a stream is an IDR, and by then the renderer thread has long since published its
        // TID; if it somehow has not, the next IDR retries.
        if (!perfHintSessionAttempted && rendererTid != 0) {
            perfHintSessionAttempted = true;
            createPerformanceHintSession();
        }

        if ((videoFormat & (MoonBridge.VIDEO_FORMAT_MASK_H264 | MoonBridge.VIDEO_FORMAT_MASK_H265)) == 0) {
            return CSD_NOT_NEEDED;
        }

        // If this is the first CSD blob or we aren't supporting fused IDR frames, we will
        // submit the CSD blob in a separate input buffer for each IDR frame.
        if (submittedCsd && fusedIdrFrame) {
            return CSD_NOT_NEEDED;
        }

        if (!fetchNextInputBuffer()) {
            return CSD_FAILED;
        }

        // Submit all CSD when we receive the first non-CSD blob in an IDR frame. Indexed, here and in
        // prepareInputBufferForData(), because a for-each loop allocates an iterator.
        for (int i = 0; i < vpsBuffers.size(); i++) {
            nextInputBuffer.put(vpsBuffers.get(i));
        }
        for (int i = 0; i < spsBuffers.size(); i++) {
            nextInputBuffer.put(spsBuffers.get(i));
        }
        for (int i = 0; i < ppsBuffers.size(); i++) {
            nextInputBuffer.put(ppsBuffers.get(i));
        }

        if (!queueNextInputBuffer(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
            return CSD_FAILED;
        }

        // Remember that we submitted CSD globally for this MediaCodec instance
        submittedCsd = true;

        return CSD_SUBMITTED;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Runs the same preamble as {@link #submitDecodeUnit} and then stops, handing back the
     * codec's own input buffer so the caller can write the frame straight into it.
     *
     * <p>The parameter set parsing itself is skipped, since those decode units still take the
     * byte array path. {@link #submitCsdBeforePicData()} is <em>not</em> skipped: despite sitting
     * among that parsing, it runs on the picture data rather than on the parameter sets, flushing
     * the cached SPS, PPS and VPS ahead of the frame that needs them. Omitting it means a decoder
     * never receives parameter sets and decodes nothing.
     */
    @Override
    public ByteBuffer startPicData(int decodeUnitLength, int frameNumber, int frameType,
                                   char frameHostProcessingLatency, long receiveTimeUs, long enqueueTimeUs) {
        if (stopping) {
            return null;
        }

        // Opens the window ADPF is told about; see lastSubmitNanos. Null on API 30, so the clock
        // is never read there.
        if (perfHintSession != null) {
            lastSubmitNanos = System.nanoTime();
        }

        updateFrameTracking(frameNumber, frameType);

        // Timed by when common-c queued the frame, so this costs no clock read. Returning null sends
        // native through abortPicData(), which requests the IDR frame.
        if (stallDetector.isStalled(numFramesOut, frameType == MoonBridge.FRAME_TYPE_IDR, enqueueTimeUs)) {
            activeWindowVideoStats.decoderStalls++;
            LimeLog.warning("Decoder has stopped returning frames; requesting an IDR frame");
            return null;
        }

        boolean csdSubmittedForThisFrame = false;
        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            int csdResult = submitCsdBeforePicData();
            if (csdResult == CSD_FAILED) {
                return null;
            }
            csdSubmittedForThisFrame = (csdResult == CSD_SUBMITTED);
        }

        updateFrameCounters(frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs);

        if (!prepareInputBufferForData(decodeUnitLength, frameType, enqueueTimeUs, csdSubmittedForThisFrame)) {
            return null;
        }

        // Remembered so submitPicData() can check that what native wrote matches what it was told
        // to write. See checkPicDataInvariants().
        if (BuildConfig.DEBUG) {
            picDataExpectedLength = decodeUnitLength;
        }

        return nextInputBuffer;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The position has to be advanced here. Native wrote through a raw pointer obtained from
     * {@code GetDirectBufferAddress}, which does not touch the ByteBuffer's own state, and
     * {@link #queueNextInputBuffer} takes the buffer's length from {@code position()}.
     *
     * <p>{@link #nextInputBuffer} is dereferenced without a null check deliberately. It can only be
     * null here if codec recovery completed while native held a raw pointer into the buffer -
     * {@link #doCodecRecoveryIfRequired} nulls it - which is the use-after-free the two-phase
     * protocol is designed to make impossible. Guarding would convert a loud, diagnosable
     * NullPointerException naming this method into a silent dropped frame, and that exception is
     * the only free detector we have for that hazard. Leave it.
     *
     * <p>It says nothing about a codec that fails by itself and releases its buffers without waiting
     * for our recovery. {@link #fetchNextInputBuffer} checks for that before it hands a buffer out,
     * which leaves only the time native spends copying.
     */
    @Override
    public int submitPicData(int bytesWritten) {
        if (BuildConfig.DEBUG) {
            checkPicDataInvariants(nextInputBuffer.position(), bytesWritten);
        }

        nextInputBuffer.position(nextInputBuffer.position() + bytesWritten);

        // Open the frame's span here rather than in submitDecodeUnit(): since the copy-free path
        // landed, that method only ever carries parameter sets, and picture data - the thing worth
        // following to the display - reaches the decoder through startPicData/submitPicData.
        if (ProfilingCategory.VIDEO) {
            Profiler.beginAsync(FRAME_SPAN_NAME, frameSpanCookie(pendingTimestampUs));
        }

        if (!queueNextInputBuffer(pendingTimestampUs, pendingCodecFlags)) {
            // The frame never reached the decoder, so nothing downstream will ever close its span.
            if (ProfilingCategory.VIDEO) {
                Profiler.endAsync(FRAME_SPAN_NAME, frameSpanCookie(pendingTimestampUs));
            }
            return MoonBridge.DR_NEED_IDR;
        }

        return MoonBridge.DR_OK;
    }

    /**
     * Debug-only check that native wrote the bytes it was asked to write, where it was asked to
     * write them.
     *
     * <p>Three things can go wrong in the copy-free path, and only the first would be obvious
     * without this: a wrong length truncates the frame, a wrong offset lands the frame on top of
     * the prepended codec-specific data, and a doubly-prepended CSD (a fused IDR retried after
     * {@link #abortPicData} failed to reset the buffer) shifts everything by a constant. All three
     * produce corrupt video rather than an exception, which on a real device is easy to mistake for
     * ordinary packet loss - so they are checked as numbers rather than judged by eye.
     *
     * <p>Reported once and then counted, because a violation on one frame will recur on every frame
     * after it, and this runs on the decode thread where a per-frame log is a per-frame string
     * build. The counter reaches {@link #buildStreamSummary()}.
     *
     * @param startPosition where native was told to write, i.e. the buffer position it read
     * @param bytesWritten  how many bytes native reports writing
     */
    private void checkPicDataInvariants(int startPosition, int bytesWritten) {
        boolean lengthOk = bytesWritten == picDataExpectedLength;
        boolean offsetOk = startPosition == csdBytesPrepended;

        // Picture data always begins a new unit: an Annex-B start code for H.264/HEVC, an OBU
        // header with its forbidden bit clear for AV1. This is what catches a correct-length write
        // at the wrong offset, which the two checks above cannot see.
        boolean contentOk = true;
        if (bytesWritten >= 4 && startPosition + 4 <= nextInputBuffer.limit()) {
            if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
                contentOk = (nextInputBuffer.get(startPosition) & 0x80) == 0;
            }
            else {
                contentOk = nextInputBuffer.get(startPosition) == 0 &&
                        nextInputBuffer.get(startPosition + 1) == 0 &&
                        (nextInputBuffer.get(startPosition + 2) == 1 ||
                                (nextInputBuffer.get(startPosition + 2) == 0 &&
                                        nextInputBuffer.get(startPosition + 3) == 1));
            }
        }

        if (lengthOk && offsetOk && contentOk) {
            return;
        }

        picDataInvariantFailures++;

        if (!picDataInvariantReported) {
            picDataInvariantReported = true;
            LimeLog.severe("Picture data invariant violated: wrote "+bytesWritten+" bytes (expected "+
                    picDataExpectedLength+") at "+startPosition+" (expected "+csdBytesPrepended+
                    "), unit start "+(contentOk ? "ok" : "BAD"));
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Teardown is reported as success so that the host is not asked for an IDR frame on a
     * connection that is going away, matching what {@link #submitDecodeUnit} returns when
     * {@code stopping} is set.
     *
     * <p>Any input buffer fetched by {@link #startPicData} is retained rather than leaked:
     * {@link #fetchNextInputBuffer} short-circuits while {@code nextInputBuffer} is non-null, so
     * the next decode unit reuses it. It is reset here because a fused IDR frame will already
     * have written codec-specific data into it, and without this the retry would prepend a second
     * copy behind the first. Same reasoning as the transient-error path in
     * {@link #queueNextInputBuffer}.
     */
    @Override
    public int abortPicData() {
        if (BuildConfig.DEBUG) {
            picDataAborts++;
        }

        if (nextInputBuffer != null) {
            nextInputBuffer.clear();
        }

        return stopping ? MoonBridge.DR_OK : MoonBridge.DR_NEED_IDR;
    }

    // Carried between prepareInputBufferForData() and the queueNextInputBuffer() that follows it.
    // Fields rather than parameters because the picture data path splits those two steps across a
    // return to native code. Safe: only the decode thread reaches either, and it already holds
    // nextInputBuffer across calls for the same reason.
    private long pendingTimestampUs;
    private int pendingCodecFlags;

    /**
     * Obtains an input buffer and makes it ready to receive {@code decodeUnitLength} bytes.
     *
     * <p>Everything between the per-frame statistics and the copy itself: fetching a buffer,
     * prepending codec-specific data for fused IDR frames, assigning the presentation timestamp,
     * and checking the data will fit. On success {@link #nextInputBuffer} is positioned where the
     * data belongs and {@link #pendingTimestampUs}/{@link #pendingCodecFlags} describe the pending
     * submission.
     *
     * @param csdSubmittedForThisFrame true if CSD was already queued separately for this frame
     * @return false if the caller must ask the host for a fresh IDR frame
     */
    private boolean prepareInputBufferForData(int decodeUnitLength, int frameType,
                                              long enqueueTimeUs, boolean csdSubmittedForThisFrame) {
        if (!fetchNextInputBuffer()) {
            return false;
        }

        int codecFlags = 0;

        // How far into the buffer the picture data will land. Non-zero only in the fused IDR case
        // below, and that is precisely the case native has to get right: GetDirectBufferAddress
        // reports where the buffer starts, not where the data belongs.
        if (BuildConfig.DEBUG) {
            csdBytesPrepended = 0;
        }

        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            codecFlags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;

            // If we are using fused IDR frames, submit the CSD with each IDR frame
            if (fusedIdrFrame && !csdSubmittedForThisFrame) {
                // Read rather than assumed to be zero: a buffer arriving here already positioned is
                // one of the faults checkPicDataInvariants() exists to catch, and deriving the
                // expected offset from position() alone would absorb it silently. Folded away
                // entirely in release, where nothing reads it.
                //
                // The difference is taken under the same guard, so csdBytesPrepended is written
                // only where positionBeforeCsd means something. Ungated it would still compile to
                // position() - 0 in release - the absolute offset rather than the CSD length - and
                // a later reader outside DEBUG would get a plausible wrong number.
                int positionBeforeCsd = BuildConfig.DEBUG ? nextInputBuffer.position() : 0;

                for (int i = 0; i < vpsBuffers.size(); i++) {
                    nextInputBuffer.put(vpsBuffers.get(i));
                }
                for (int i = 0; i < spsBuffers.size(); i++) {
                    nextInputBuffer.put(spsBuffers.get(i));
                }
                for (int i = 0; i < ppsBuffers.size(); i++) {
                    nextInputBuffer.put(ppsBuffers.get(i));
                }

                if (BuildConfig.DEBUG) {
                    csdBytesPrepended = nextInputBuffer.position() - positionBeforeCsd;
                    picDataFusedCsdFrames++;
                }
            }
        }

        // The PTS ought to be decorative - every pacing mode passes its own render timestamp at
        // release - but the Shield's codec stack hands SurfaceFlinger the PTS instead, so in
        // min-latency pacing it has to come from SurfaceFlinger's clock or a backlog is never
        // shed. Read here rather than at entry: fetchNextInputBuffer() above can block, and the
        // PTS should be the instant the buffer is actually submitted. See PresentationTimestamps.
        long timestampUs = PresentationTimestamps.strictlyAfter(
                monotonicPts ? System.nanoTime() / 1000 : enqueueTimeUs, lastTimestampUs);
        lastTimestampUs = timestampUs;

        numFramesIn++;

        int inputSize = nextInputBuffer.position() + decodeUnitLength;
        if (inputSize > largestInputSize) {
            largestInputSize = inputSize;
        }
        if (nextInputBuffer.limit() < smallestInputCapacity) {
            smallestInputCapacity = nextInputBuffer.limit();
        }

        if (inputSize > nextInputBuffer.limit()) {
            restartWithLargerInputBuffers(inputSize);
            return false;
        }

        pendingTimestampUs = timestampUs;
        pendingCodecFlags = codecFlags;
        return true;
    }

    /**
     * Pushes this window's figures onto the plots and refreshes their labels.
     *
     * <p>Called on {@link #overlayHandler}, immediately before the text is built. Every value here
     * has already been computed for the text, so the plots add no measurement of their own -
     * they add an axis to numbers that already existed.
     *
     * <p>Builds the plots on first use rather than in the constructor, because the frame rate
     * axis is fixed to the stream's rate and {@code refreshRate} is not known until
     * {@link #setup} has run.
     */
    private void updatePerfPlots(VideoStats lastTwo, VideoStatsFps fps) {
        if (perfPlots == null) {
            buildPerfPlots();
        }

        incomingFpsSeries.push(fps.receivedFps);
        renderedFpsSeries.push(fps.renderedFps);

        long rttInfo = MoonBridge.getEstimatedRttInfo();
        int rttMs = (int) (rttInfo >> 32);
        rttSeries.push(rttMs);

        fpsPlot.setLabel(context.getString(R.string.perf_overlay_plot_fps,
                fps.receivedFps, fps.renderedFps));
        rttPlot.setLabel(context.getString(R.string.perf_overlay_plot_rtt, rttMs, (int) rttInfo));

        if (BuildConfig.DEBUG) {
            float decodeTimeMs = (float) lastTwo.decoderTimeMs / lastTwo.totalFramesReceived;
            decoderTimeSeries.push(decodeTimeMs);
            decoderPlot.setLabel(context.getString(R.string.perf_overlay_plot_dectime,
                    decodeTimeMs, lastTwo.worstDecoderTimeUs / 1000.f));
        }
    }

    /**
     * Assembles the plot list once the stream's frame rate is known.
     *
     * <p>Incoming and rendered frame rate share one plot deliberately: the gap between the two
     * lines is the diagnosis, as {@link VideoStats} already says in prose - total above received
     * means network loss, received above rendered means the device cannot keep up. On separate
     * axes that relationship is invisible.
     *
     * <p>The frame rate axis is fixed at the stream rate rather than autoscaled. A stream holding
     * 59.9 to 60.0 autoscales into a mountain range, which reads as instability that is not there.
     * Latency autoscales, because no fixed ceiling suits both a 3 ms network and a 190 ms stall.
     */
    private void buildPerfPlots() {
        var plots = new ArrayList<SparklinePlot>(3);

        fpsPlot = new SparklinePlot("", refreshRate > 0 ? refreshRate : 60,
                new int[] {PLOT_COLOUR_INCOMING, PLOT_COLOUR_RENDERED},
                incomingFpsSeries, renderedFpsSeries);
        plots.add(fpsPlot);

        rttPlot = new SparklinePlot("", 0, new int[] {PLOT_COLOUR_RTT}, rttSeries);
        plots.add(rttPlot);

        if (BuildConfig.DEBUG) {
            decoderPlot = new SparklinePlot("", 0, new int[] {PLOT_COLOUR_DECODER},
                    decoderTimeSeries);
            plots.add(decoderPlot);
        }

        perfPlots = plots;
    }

    /**
     * Formats one overlay update from a snapshot of the window that just closed.
     *
     * <p>Called on {@link #overlayHandler}, never on the decode thread. Everything expensive
     * lives here on purpose: the resource lookups, the three JNI stats calls, the
     * {@link TrafficStats} sample and the string building. The caller does only the snapshot,
     * because {@code activeWindowVideoStats} is cleared immediately afterwards.
     *
     * @param lastTwo the last two windows summed, already detached from the live counters
     * @param fps     rates derived at snapshot time, so the thread hop cannot skew them
     * @param decoder the decoder name for the format actually in use
     */
    private String buildPerfOverlayText(VideoStats lastTwo, VideoStatsFps fps, String decoder) {
        StringBuilder sb = new StringBuilder();
        sb.append(context.getString(R.string.perf_overlay_streamdetails, initialWidth + "x" + initialHeight, fps.totalFps)).append('\n');
        sb.append(context.getString(R.string.perf_overlay_decoder, decoder)).append('\n');
        // Incoming and rendered frame rate, network latency and decode time are no longer rows:
        // they are the sparkline plots, whose labels carry the same current values. Graphing them
        // instead of listing them keeps the overlay roughly the size it was, which matters more
        // than the CPU here - this is a TV, and every row covers part of the picture.
        sb.append(context.getString(R.string.perf_overlay_netdrops,
                (float)lastTwo.framesLost / lastTwo.totalFrames * 100)).append('\n');
        trafficStats.sample();
        sb.append(context.getString(R.string.perf_overlay_bandwidth,
                trafficStats.getRxKBps() / 1024.f, trafficStats.getTxKBps() / 1024.f)).append('\n');
        long[] videoRtpStats = MoonBridge.getRTPVideoStats();
        long[] audioRtpStats = MoonBridge.getRTPAudioStats();
        if (videoRtpStats != null && audioRtpStats != null) {
            sb.append(context.getString(R.string.perf_overlay_fec,
                    videoRtpStats[MoonBridge.RTP_STAT_FEC_RECOVERED],
                    audioRtpStats[MoonBridge.RTP_STAT_FEC_RECOVERED],
                    videoRtpStats[MoonBridge.RTP_STAT_FEC_FAILED],
                    audioRtpStats[MoonBridge.RTP_STAT_FEC_FAILED])).append('\n');

            // Only shown once something has actually failed. A healthy stream reads zero
            // forever, and a line that is always zero stops being read.
            long videoDecryptFailed = videoRtpStats[MoonBridge.RTP_STAT_DECRYPT_FAILED];
            long audioDecryptFailed = audioRtpStats[MoonBridge.RTP_STAT_DECRYPT_FAILED];
            if (videoDecryptFailed != 0 || audioDecryptFailed != 0) {
                sb.append(context.getString(R.string.perf_overlay_decryptfail,
                        videoDecryptFailed, audioDecryptFailed)).append('\n');
            }
        }
        if (lastTwo.framesWithHostProcessingLatency > 0) {
            sb.append(context.getString(R.string.perf_overlay_hostprocessinglatency,
                    (float)lastTwo.minHostProcessingLatency / 10,
                    (float)lastTwo.maxHostProcessingLatency / 10,
                    (float)lastTwo.totalHostProcessingLatency / 10 / lastTwo.framesWithHostProcessingLatency)).append('\n');
        }
        // The worst single frame, beside the averages above. Every other figure here is a mean
        // over the window, and a mean of sixty frames moves by 3 ms for a frame that took 200 -
        // then loses it entirely at the next rollover. This is the row that shows a hitch.
        sb.append(context.getString(R.string.perf_overlay_worstframe,
                lastTwo.worstRecvToEnqueueUs / 1000.f)).append('\n');

        // Debug only, because the measurements behind them are. Release builds must not show these
        // rows at all rather than show them reading zero - that is exactly the failure the decode
        // time metric had for its whole existence, and a blank row invites the same misreading.
        if (BuildConfig.DEBUG) {
            sb.append(context.getString(R.string.perf_overlay_presentgaps,
                    lastTwo.presentationGapCount,
                    (float)lastTwo.worstPresentationGapNanos / 1000000)).append('\n');
            // Presented against released is the frames SurfaceFlinger dropped after release -
            // the number that shows whether the PTS clock choice in PresentationTimestamps is
            // doing its job. Expect a small lag between the two from callbacks still in flight.
            sb.append(context.getString(R.string.perf_overlay_presented,
                    lastTwo.totalFramesRendered, lastTwo.totalFramesPresented));
        }

        return sb.toString();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Advertises the latency features this decoder can handle: slices per frame, reference
     * frame invalidation (recovering from packet loss without a full IDR frame), direct submit
     * and intra refresh. Note that this can be called before {@link #setup}, so it reports
     * capabilities for every codec rather than only the one in use — which is why the constructor
     * resolves them. Intra refresh is the odd one out: it is a user setting rather than a decoder
     * property, since it asks the *host* to encode differently.
     */
    @Override
    public int getCapabilities() {
        int capabilities = 0;

        // Request the optimal number of slices per frame for this decoder
        capabilities |= MoonBridge.CAPABILITY_SLICES_PER_FRAME(optimalSlicesPerFrame);

        // Enable reference frame invalidation on supported hardware
        if (refFrameInvalidationAvc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AVC;
        }
        if (refFrameInvalidationHevc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_HEVC;
        }
        if (refFrameInvalidationAv1) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AV1;
        }

        // Enable direct submit on supported hardware
        if (directSubmit) {
            capabilities |= MoonBridge.CAPABILITY_DIRECT_SUBMIT;
        }

        // Ask the host for intra refresh instead of periodic IDR frames
        if (intraRefresh) {
            capabilities |= MoonBridge.CAPABILITY_INTRA_REFRESH;
        }

        return capabilities;
    }

    /**
     * Stops the latency histograms recording, leaving what they hold readable by
     * {@link #logStreamSummary(String)}.
     *
     * <p>Called when the game menu opens, which is the last moment the numbers still describe
     * streaming. Showing the menu stalls the decoder for roughly 190 ms; the frames queued behind
     * it drain afterwards as a burst of large samples that lands entirely in p99.9 and max. That
     * burst is what made those two figures meaningless in the measurements recorded in
     * HARDWARE_TESTING.md section 26, which were taken before this existed.
     *
     * <p>No-op in release, where the histograms are not allocated at all.
     */
    public void freezeLatencyHistograms() {
        if (BuildConfig.DEBUG) {
            recvToEnqueueHist.freeze();
            enqueueToDecoderHist.freeze();
            decoderHist.freeze();
            endToEndHist.freeze();
        }
    }

    /**
     * Logs the session's video totals, for comparing one run against another.
     *
     * <p>Debug builds only, and once per stream, so it costs nothing on any frame path. It exists
     * because the numbers that matter for a comparison are only otherwise reachable through
     * {@code RendererException}, which is built on a crash, or the post-stream latency toast, which
     * rounds to milliseconds and cannot be read back off the device.
     *
     * <p>Totals rather than the overlay's per-second window, because the overlay perturbs what it
     * measures: it adds a second layer to the composition pass, and its formatting costs the decode
     * thread a dozen resource lookups and three JNI calls a second. It does <em>not</em> force GPU
     * composition - that claim was measured and found wrong, since this box's composer routes every
     * layer through a scratch buffer whatever is on screen. See HARDWARE_TESTING.md section 14.
     */
    public void logStreamSummary(String label) {
        if (!BuildConfig.DEBUG) {
            return;
        }

        LimeLog.info("Stream summary [" + label + "]: " +
                globalVideoStats.totalFramesReceived + " received, " +
                globalVideoStats.totalFramesRendered + " rendered, " +
                globalVideoStats.framesLost + " lost in " +
                globalVideoStats.frameLossEvents + " events, " +
                getAverageReceiveToEnqueueLatency() + " ms receive-to-enqueue");

        LimeLog.info("Stream latency [" + label + "]: " + recvToEnqueueHist.summarise());
        LimeLog.info("Stream latency [" + label + "]: " + enqueueToDecoderHist.summarise());
        LimeLog.info("Stream latency [" + label + "]: " + decoderHist.summarise());
        LimeLog.info("Stream latency [" + label + "]: " + endToEndHist.summarise());
    }

    /**
     * @return mean milliseconds from a frame's first packet arriving to it being handed to the
     *         decoder, over the whole session, or 0 if no frames have been received
     *
     * <p>Receive-to-enqueue, not end-to-end, despite what this figure was called for years. The
     * decoder's own time is added to {@code totalTimeMs} only in debug builds, so in release this
     * has never covered anything past the enqueue. Naming it for what it actually measures is the
     * alternative to deleting it: the number itself is sound, and the post-stream toast wants one.
     * For the whole frame, read {@code endToEndHist} in a debug build - a mean at millisecond
     * resolution cannot separate a uniformly slow stream from a fast one with a bad tail anyway.
     */
    public int getAverageReceiveToEnqueueLatency() {
        if (globalVideoStats.totalFramesReceived == 0) {
            return 0;
        }
        return (int)(globalVideoStats.totalTimeMs / globalVideoStats.totalFramesReceived);
    }

    /** Raised when the decoder stops accepting input buffers entirely; see {@link #fetchNextInputBuffer()}. */
    static class DecoderHungException extends RuntimeException {
        private int hangTimeMs;

        DecoderHungException(int hangTimeMs) {
            this.hangTimeMs = hangTimeMs;
        }

        public String toString() {
            String str = "";

            str += "Hang time: "+hangTimeMs+" ms"+ RendererException.DELIMITER;
            str += super.toString();

            return str;
        }
    }

    /**
     * Wraps a decoder failure together with a snapshot of how far the stream had progressed.
     *
     * <p>The message is built at construction time rather than lazily, and starts with a
     * classification of the failure stage (pre-SPS, pre-IDR, and so on) followed by decoder name,
     * format and counters. Crash reports on a device you don't have in front of you are nearly
     * useless without that context.
     */
    static class RendererException extends RuntimeException {
        private static final long serialVersionUID = 8985937536997012406L;
        protected static final String DELIMITER = BuildConfig.DEBUG ? "\n" : " | ";

        private String text;

        RendererException(MediaCodecDecoderRenderer renderer, Exception e) {
            this.text = generateText(renderer, e);
            // The text carries the codec's diagnostics but not e's stack, so without the cause
            // a dropbox entry ended at this constructor and never showed which codec call threw.
            initCause(e);
        }

        public String toString() {
            return text;
        }

        private String generateText(MediaCodecDecoderRenderer renderer, Exception originalException) {
            String str;

            if (renderer.numVpsIn == 0 && renderer.numSpsIn == 0 && renderer.numPpsIn == 0) {
                str = "PreSPSError";
            }
            else if (renderer.numSpsIn > 0 && renderer.numPpsIn == 0) {
                str = "PrePPSError";
            }
            else if (renderer.numPpsIn > 0 && renderer.numFramesIn == 0) {
                str = "PreIFrameError";
            }
            else if (renderer.numFramesIn > 0 && renderer.outputFormat == null) {
                str = "PreOutputConfigError";
            }
            else if (renderer.outputFormat != null && renderer.numFramesOut == 0) {
                str = "PreOutputError";
            }
            else if (renderer.numFramesOut <= renderer.refreshRate * 30) {
                str = "EarlyOutputError";
            }
            else {
                str = "ErrorWhileStreaming";
            }

            str += buildStreamSummary(renderer);

            if (originalException instanceof CodecException) {
                CodecException ce = (CodecException) originalException;

                str += "Diagnostic Info: "+ce.getDiagnosticInfo()+DELIMITER;
                str += "Recoverable: "+ce.isRecoverable()+DELIMITER;
                str += "Transient: "+ce.isTransient()+DELIMITER;

                str += "Codec Error Code: "+ce.getErrorCode()+DELIMITER;
            }

            str += originalException.toString();

            return str;
        }
    }

    /**
     * Builds the decoder and stream state block shared by the crash report and the debug
     * end-of-session dump.
     *
     * <p>Extracted from {@link RendererException} because it was only ever reachable through a
     * thrown exception: a stream that ended cleanly printed none of these counters, which made
     * {@code Frames in-out}, {@code CSD stats} and the loss counts unreadable on exactly the runs
     * you want to measure. {@link #prepareForStop()} now logs it in debug builds.
     *
     * <p>Static, and reached through the renderer rather than {@code this}, only so the body stays
     * identical to the version that lived in the exception - it is called once per stream and the
     * distinction costs nothing.
     */
    private static String buildStreamSummary(MediaCodecDecoderRenderer renderer) {
        final String DELIMITER = RendererException.DELIMITER;
        String str = "";
        str += "Format: "+String.format("%x", renderer.videoFormat)+DELIMITER;
        str += "AVC Decoder: "+((renderer.avcDecoder != null) ? renderer.avcDecoder.getName():"(none)")+DELIMITER;
        str += "HEVC Decoder: "+((renderer.hevcDecoder != null) ? renderer.hevcDecoder.getName():"(none)")+DELIMITER;
        str += "AV1 Decoder: "+((renderer.av1Decoder != null) ? renderer.av1Decoder.getName():"(none)")+DELIMITER;
        if (renderer.avcDecoder != null) {
            Range<Integer> avcWidthRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getSupportedWidths();
            str += "AVC supported width range: "+avcWidthRange+DELIMITER;
            try {
                Range<Double> avcFpsRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                str += "AVC achievable FPS range: "+avcFpsRange+DELIMITER;
            } catch (IllegalArgumentException e) {
                str += "AVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
            }
        }
        if (renderer.hevcDecoder != null) {
            Range<Integer> hevcWidthRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getSupportedWidths();
            str += "HEVC supported width range: "+hevcWidthRange+DELIMITER;
            try {
                Range<Double> hevcFpsRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                str += "HEVC achievable FPS range: " + hevcFpsRange + DELIMITER;
            } catch (IllegalArgumentException e) {
                str += "HEVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
            }
        }
        if (renderer.av1Decoder != null) {
            Range<Integer> av1WidthRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getSupportedWidths();
            str += "AV1 supported width range: "+av1WidthRange+DELIMITER;
            try {
                Range<Double> av1FpsRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                str += "AV1 achievable FPS range: " + av1FpsRange + DELIMITER;
            } catch (IllegalArgumentException e) {
                str += "AV1 achievable FPS range: UNSUPPORTED!"+DELIMITER;
            }
        }
        str += "Configured format: "+renderer.configuredFormat+DELIMITER;
        str += "Input format: "+renderer.inputFormat+DELIMITER;
        str += "Output format: "+renderer.outputFormat+DELIMITER;
        str += "Adaptive playback: "+renderer.adaptivePlayback+DELIMITER;
        str += "GL Renderer: "+renderer.glRenderer+DELIMITER;
        //str += "Build fingerprint: "+Build.FINGERPRINT+DELIMITER;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            str += "SOC: "+Build.SOC_MANUFACTURER+" - "+Build.SOC_MODEL+DELIMITER;
            str += "Performance class: "+Build.VERSION.MEDIA_PERFORMANCE_CLASS+DELIMITER;
            /*str += "Vendor params: ";
            List<String> params = renderer.videoDecoder.getSupportedVendorParameters();
            if (params.isEmpty()) {
                str += "NONE";
            }
            else {
                for (String param : params) {
                    str += param + " ";
                }
            }
            str += DELIMITER;*/
        }
        str += "Consecutive crashes: "+renderer.consecutiveCrashCount+DELIMITER;
        str += "RFI active: "+renderer.refFrameInvalidationActive+DELIMITER;
        str += "Fused IDR frames: "+renderer.fusedIdrFrame+DELIMITER;
        str += "Video dimensions: "+renderer.initialWidth+"x"+renderer.initialHeight+DELIMITER;
        str += "FPS target: "+renderer.refreshRate+DELIMITER;
        str += "Bitrate: "+renderer.prefs.bitrate+" Kbps"+DELIMITER;
        str += "CSD stats: "+renderer.numVpsIn+", "+renderer.numSpsIn+", "+renderer.numPpsIn+DELIMITER;
        str += "Frames in-out: "+renderer.numFramesIn+", "+renderer.numFramesOut+DELIMITER;
        str += "Total frames received: "+renderer.globalVideoStats.totalFramesReceived+DELIMITER;
        str += "Total frames rendered: "+renderer.globalVideoStats.totalFramesRendered+DELIMITER;
        str += "HDR metadata: "+(renderer.expectedHdrMetadata != null ? "remembered" : "not remembered")+
                ", restarts "+renderer.hdrRestarts+DELIMITER;
        str += "Direct submit: "+renderer.directSubmit+DELIMITER;
        str += "Largest frame / input buffer: "+renderer.largestInputSize+" / "+
                (renderer.largestInputSize == 0 ? 0 : renderer.smallestInputCapacity)+
                " bytes ("+renderer.oversizedFrames+" did not fit)"+DELIMITER;
        str += "Input buffer not ready ahead of the frame: "+renderer.numPrefetchMisses+DELIMITER;
        str += "Decoder stalls: "+renderer.globalVideoStats.decoderStalls+DELIMITER;
        str += "Frame losses: "+renderer.globalVideoStats.framesLost+" in "+renderer.globalVideoStats.frameLossEvents+" loss events"+DELIMITER;
        str += "Input dequeues over 20 ms: "+renderer.globalVideoStats.longInputDequeues+
                ", worst "+renderer.globalVideoStats.worstInputDequeueMs+" ms"+DELIMITER;
        long[] videoRtp = MoonBridge.getRTPVideoStats();
        long[] audioRtp = MoonBridge.getRTPAudioStats();
        if (videoRtp != null) {
            str += "Video RTP packets/FEC/recovered/failed/OOS/invalid/decrypt-failed: "+
                    videoRtp[MoonBridge.RTP_STAT_PACKETS]+", "+videoRtp[MoonBridge.RTP_STAT_FEC]+", "+
                    videoRtp[MoonBridge.RTP_STAT_FEC_RECOVERED]+", "+videoRtp[MoonBridge.RTP_STAT_FEC_FAILED]+", "+
                    videoRtp[MoonBridge.RTP_STAT_OOS]+", "+videoRtp[MoonBridge.RTP_STAT_INVALID]+", "+
                    videoRtp[MoonBridge.RTP_STAT_DECRYPT_FAILED]+DELIMITER;
        }
        if (audioRtp != null) {
            str += "Audio RTP packets/FEC/recovered/failed/OOS/invalid/decrypt-failed: "+
                    audioRtp[MoonBridge.RTP_STAT_PACKETS]+", "+audioRtp[MoonBridge.RTP_STAT_FEC]+", "+
                    audioRtp[MoonBridge.RTP_STAT_FEC_RECOVERED]+", "+audioRtp[MoonBridge.RTP_STAT_FEC_FAILED]+", "+
                    audioRtp[MoonBridge.RTP_STAT_OOS]+", "+audioRtp[MoonBridge.RTP_STAT_INVALID]+", "+
                    audioRtp[MoonBridge.RTP_STAT_DECRYPT_FAILED]+DELIMITER;
        }
        // Named for what it measures. There is deliberately no decoder figure beside it: the
        // decoder's time is only ever accumulated in a debug build, so "Average hardware decoder
        // latency" read a flat 0ms in every release crash report ever filed - the same failure as
        // the old "Average decoding time", which read 0.00 through a total decoder hang and sent a
        // day of debugging at the network, the host, the CPU and the display before the decoder.
        // A number that cannot be trusted is worse than no number, so it is gone rather than
        // explained. Debug builds get the percentiles below, which answer the question properly.
        str += "Average receive-to-enqueue latency: "+renderer.getAverageReceiveToEnqueueLatency()+"ms"+DELIMITER;
        if (BuildConfig.DEBUG) {
            // The average above is a mean over the whole session at millisecond resolution, which
            // cannot separate a uniformly slow stream from a fast one with a bad tail. These are
            // the same data as percentiles, in microseconds, and cover the decoder too. Prefer them.
            str += renderer.recvToEnqueueHist.summarise()+DELIMITER;
            str += renderer.enqueueToDecoderHist.summarise()+DELIMITER;
            str += renderer.decoderHist.summarise()+DELIMITER;
            str += renderer.endToEndHist.summarise()+DELIMITER;
        }
        str += "Frame pacing mode: "+renderer.prefs.framePacing+DELIMITER;
        if (BuildConfig.DEBUG) {
            // Frames SurfaceFlinger showed against frames handed to it. A shortfall beyond the
            // handful still in flight at teardown is frames it dropped as stale, which is what
            // min-latency pacing asks for and what PresentationTimestamps makes possible on the
            // Shield. Debug only because the listener that counts presented frames is.
            str += "Frames presented by display: "+renderer.globalVideoStats.totalFramesPresented+
                    " of "+renderer.globalVideoStats.totalFramesRendered+" released"+DELIMITER;
        }

        // Which cases the copy-free picture data path actually reached. Without these a clean
        // run is not evidence: the offset arithmetic is only exercised when CSD was prepended,
        // and the abort path essentially never runs on healthy hardware, so a session that
        // missed both reads exactly like one that passed them.
        if (BuildConfig.DEBUG) {
            str += "Fused CSD frames: "+renderer.picDataFusedCsdFrames+DELIMITER;
            str += "Picture data aborts: "+renderer.picDataAborts+DELIMITER;
            str += "Picture data invariant failures: "+renderer.picDataInvariantFailures+DELIMITER;
        }

        return str;
    }
}
