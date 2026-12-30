package com.limelight;


import com.limelight.binding.PlatformBinding;
import com.limelight.binding.audio.LowLatencyAudioRenderer;
import com.limelight.binding.audio.PadAudioSink;
import com.limelight.binding.input.ControllerBatteries;
import com.limelight.binding.input.ControllerHandler;
import com.limelight.binding.input.GameInputDevice;
import com.limelight.binding.input.KeyboardTranslator;
import com.limelight.binding.input.capture.InputCaptureManager;
import com.limelight.binding.input.capture.InputCaptureProvider;
import com.limelight.binding.input.touch.AbsoluteTouchContext;
import com.limelight.binding.input.touch.RelativeTouchContext;
import com.limelight.binding.input.touch.TrackpadContext;
import com.limelight.binding.input.driver.UsbDriverService;
import com.limelight.binding.input.driver.GipController;
import com.limelight.binding.input.driver.XboxWiredGipController;
import com.limelight.binding.input.touch.TouchContext;
import com.limelight.binding.video.DisplayModeLimit;
import com.limelight.binding.video.CrashListener;
import com.limelight.binding.video.HdrMetadataMemory;
import com.limelight.binding.video.FramePacingSelector;
import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.binding.video.MediaCodecHelper;
import com.limelight.binding.video.PerfOverlayListener;
import com.limelight.binding.video.SparklinePlot;
import com.limelight.ui.SparklineView;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.NvConnectionListener;
import com.limelight.nvstream.StreamConfiguration;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.GlPreferences;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.ui.GameGestures;
import com.limelight.ui.SoftKeyboardFocus;
import com.limelight.ui.StreamView;
import com.limelight.utils.Dialog;
import com.limelight.utils.HdrSupport;
import com.limelight.utils.ImePreview;
import com.limelight.utils.ImeTextModel;
import com.limelight.utils.ShortcutHelper;
import com.limelight.utils.SpinnerDialog;
import com.limelight.utils.TextKeyPlanner;
import com.limelight.utils.UiHelper;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.View.OnGenericMotionListener;
import android.view.View.OnTouchListener;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Queue;


/**
 * The streaming activity: everything that happens while a stream is running.
 *
 * <p>It owns the connection ({@link NvConnection}), the decoder
 * ({@link MediaCodecDecoderRenderer}), and the input paths that feed them — touch, mouse,
 * keyboard, controllers and the app's own USB controller drivers. The long implements list is the
 * consequence: this class is the single place where Android's callbacks and moonlight-common-c's
 * callbacks meet.
 *
 * <p>Beyond wiring, its own responsibilities are the ones that need the activity's context:
 * <ul>
 *   <li><b>Display setup.</b> Choosing a display mode and refresh rate that matches the stream,
 *       handling cutouts and insets, and keeping the system UI hidden — see
 *       {@link #prepareDisplayForRendering()}.</li>
 *   <li><b>Input grab.</b> Capturing the pointer and the meta keys so they reach the host instead
 *       of Android, and releasing them when the user needs to get out.</li>
 *   <li><b>Lifecycle.</b> Pausing and tearing the connection down in the right order when the
 *       activity goes away. It never survives being stopped: {@code onStop} always finishes.</li>
 *   <li><b>Escape hatches.</b> The gestures and key combinations that open the game menu, toggle
 *       the keyboard, or disconnect, since a fullscreen stream hides every normal affordance.</li>
 * </ul>
 *
 * <p>Connection callbacks arrive on native threads and are posted to the UI thread before touching
 * anything here.
 */
public class Game extends Activity implements SurfaceHolder.Callback,
        OnGenericMotionListener, OnTouchListener, NvConnectionListener,
        GameGestures, StreamView.InputCallbacks,
        PerfOverlayListener, View.OnKeyListener {
    private int lastButtonState = 0;

    // Only 2 touches are supported
    private final TouchContext[] touchContextMap = new TouchContext[2];
    private long threeFingerDownTime = 0;

    private static final int REFERENCE_HORIZ_RES = 1280;
    private static final int REFERENCE_VERT_RES = 720;

    private static final int THREE_FINGER_TAP_THRESHOLD = 300;

    // Every input class handled here; see onAttachedToWindow()
    private static final int UNBUFFERED_INPUT_SOURCES =
            InputDevice.SOURCE_CLASS_BUTTON | // Keyboards
            InputDevice.SOURCE_CLASS_JOYSTICK | // Gamepads
            InputDevice.SOURCE_CLASS_POINTER | // Touchscreens and mice (w/o pointer capture)
            InputDevice.SOURCE_CLASS_POSITION | // Touchpads
            InputDevice.SOURCE_CLASS_TRACKBALL; // Mice (pointer capture)

    // Soft-keyboard input, planned by TextKeyPlanner and drained on a timer. One queue for
    // keystrokes, fallback text and deletions alike, because they have to reach the host in the
    // order the IME produced them - a deletion that overtook the text it was deleting would
    // eat whatever was on the host already.

    // When to send one planned step. TextKeyPlanner decides the spacing; this is the same
    // timeline rebased onto the clock Handler posts against.
    private record ScheduledStep(long uptimeMs, TextKeyPlanner.Step step) {}

    private final Queue<ScheduledStep> imeInputQueue = new ArrayDeque<>();
    private final Handler imeInputHandler = new Handler(Looper.getMainLooper());

    // When the last step already queued lands, so text arriving mid-drain is appended after it
    // rather than on top of it.
    private long imeQueueEndTime;

    // What the keyboard means the host's field to contain, against what it has. Every IME callback
    // updates the intent; the keystrokes to get there are worked out once per turn of the message
    // loop, so a delete-and-retype round trip collapses to what actually changed. Dropped when the
    // keyboard closes, since the next one opens over text this can no longer account for.
    private final ImeTextModel imeTextModel = new ImeTextModel();

    // Whether a reconcile is already posted. Coalescing them is what lets a deletion and the
    // composition that replaces it be seen together rather than sent one after the other.
    private boolean imeReconcileScheduled;

    // Local echo of the word still being composed, so the keyboard covering the bottom of the
    // picture does not also cover what is being typed into it. Never focused - see the layout
    // comment.
    private TextView imePreviewOverlay;

    // The controllers' battery levels, along the bottom edge while the in-game menu is up. Never
    // focused either; the menu's dialog owns focus for as long as this is visible.
    private TextView controllerBatteryOverlay;

    // Bottom margin currently applied to the echo, so the insets listener only re-lays it out when
    // the keyboard actually changes size rather than on every insets change during a stream.
    private int imePreviewInset = -1;

    private final Runnable reconcileImeText = () -> {
        imeReconcileScheduled = false;

        ImeTextModel.Edit edit = imeTextModel.reconcile();
        if (edit == null) {
            return;
        }

        if (edit.backspaces() > 0 || edit.forwardDeletes() > 0) {
            enqueueImeInput(TextKeyPlanner.planDeletion(edit.backspaces(), edit.forwardDeletes()));
        }
        if (!edit.insert().isEmpty()) {
            enqueueImeInput(TextKeyPlanner.planText(edit.insert()));
        }
    };

    // Last soft keyboard visibility seen by the window insets listener, so the buffer above is
    // dropped once per dismissal rather than on every insets change.
    private boolean imeWasVisible;

    private final SoftKeyboardFocus softKeyboardFocus = new SoftKeyboardFocus();

    private final Runnable softKeyboardStep = () -> {
        switch (softKeyboardFocus.next()) {
            case SHOW -> {
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.show(WindowInsets.Type.ime());
                }
                scheduleSoftKeyboardStep(SoftKeyboardFocus.RETRY_MS);
            }
            case LEAVE -> getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            case NOTHING -> {}
        }
    };

    // Whether a drain is already pacing itself through the queue. Enqueuing must not restart it,
    // or a commit arriving mid-keystroke would collapse the dwell above to nothing.
    private boolean imeDrainScheduled;

    private final Runnable drainImeInputQueue = new Runnable() {
        @Override
        public void run() {
            ScheduledStep scheduled = imeInputQueue.poll();
            if (scheduled == null) {
                imeDrainScheduled = false;
                return;
            }

            if (conn != null) {
                switch (scheduled.step()) {
                    case TextKeyPlanner.Key key -> conn.sendKeyboardInput(
                            KeyboardTranslator.toWireKeycode(key.windowsKeyCode()),
                            key.pressed() ? KeyboardPacket.KEY_DOWN : KeyboardPacket.KEY_UP,
                            key.modifiers(), (byte) 0);
                    case TextKeyPlanner.Text text -> conn.sendUtf8Text(text.text());
                }
            }

            ScheduledStep next = imeInputQueue.peek();
            if (next == null) {
                imeDrainScheduled = false;
            }
            else {
                // postAtTime, not postDelayed: the steps overlap, so what matters is when each one
                // lands rather than how long since the last. Both use uptimeMillis().
                imeInputHandler.postAtTime(this, next.uptimeMs());
            }
        }
    };

    private ControllerHandler controllerHandler;
    // The menu that is open, or null. UI thread only.
    private GameMenu gameMenu;
    private KeyboardTranslator keyboardTranslator;

    private PreferenceConfiguration prefConfig;
    private SharedPreferences tombstonePrefs;

    private NvConnection conn;
    private SpinnerDialog spinner;
    private boolean displayedFailureDialog = false;
    private boolean connecting = false;
    private boolean connected = false;
    private boolean surfaceCreated = false;
    private boolean attemptedConnection = false;
    private String pcName;
    private String pcUuid;
    private String appName;
    private NvApp app;
    private float desiredRefreshRate;

    private InputCaptureProvider inputCaptureProvider;
    private int modifierFlags = 0;
    private boolean grabbedInput = true;
    private boolean cursorVisible = false;
    private boolean waitingForAllModifiersUp = false;
    private int specialKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private StreamView streamView;

    private TextView notificationOverlayView;
    private int requestedNotificationOverlayVisibility = View.GONE;
    private TextView performanceOverlayView;
    // Text and plots are shown and hidden together, so visibility is set on the container that
    // holds both rather than on either one.
    private View performanceOverlayContainer;
    private SparklineView performanceSparklines;
    private int requestedPerformanceOverlayVisibility = View.GONE;

    private MediaCodecDecoderRenderer decoderRenderer;
    private boolean reportedCrash;
    // Set once in onCreate(). After that only the thread that delivers HDR announcements uses it.
    private HdrMetadataMemory hdrMetadataMemory;
    // Keyed by the host's UUID
    private static final String HDR_METADATA_PREFS = "HdrMetadata";
    // UI thread only; see endStreamIfDecoderGaveUp()
    private boolean decoderGaveUp;

    private WifiManager.WifiLock highPerfWifiLock;
    private WifiManager.WifiLock lowLatencyWifiLock;

    private boolean connectedToUsbDriverService = false;
    // Retained so the game menu can ask about, and drive, the USB driver's dongles
    private UsbDriverService.UsbDriverBinder usbDriverBinder;

    // Which pads are taking the stream's audio. Shared with the renderer, which reads it per
    // frame, and mutated from the game menu. Empty until the user asks for it, so the audio path
    // is unchanged for anyone who never opens that menu.
    private final PadAudioSink padAudioSink = new PadAudioSink();

    // Whether any pad took audio during this stream, for labelling the end-of-stream summary. Set
    // rather than cleared, because the question is what the stream contained, not how it ended.
    private volatile boolean padAudioUsedThisStream;
    private ServiceConnection usbDriverServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
            UsbDriverService.UsbDriverBinder binder = (UsbDriverService.UsbDriverBinder) iBinder;
            binder.setListener(controllerHandler);
            // Before start(): the service drops a disconnecting pad from the sink, and a pad can
            // go away as soon as the driver is running.
            binder.setPadAudioSink(padAudioSink);
            binder.start();
            usbDriverBinder = binder;
            connectedToUsbDriverService = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            usbDriverBinder = null;
            connectedToUsbDriverService = false;
        }
    };

    public static final String EXTRA_HOST = "Host";
    public static final String EXTRA_PORT = "Port";
    public static final String EXTRA_HTTPS_PORT = "HttpsPort";
    public static final String EXTRA_APP_NAME = "AppName";
    public static final String EXTRA_APP_ID = "AppId";
    public static final String EXTRA_UNIQUEID = "UniqueId";
    public static final String EXTRA_PC_UUID = "UUID";
    public static final String EXTRA_PC_NAME = "PcName";
    public static final String EXTRA_APP_HDR = "HDR";
    public static final String EXTRA_SERVER_CERT = "ServerCert";

    /**
     * Builds the whole streaming session: reads preferences and intent extras, configures the
     * display, creates the decoder and the input plumbing, and starts connecting.
     *
     * <p>Ordering matters here. The decoder is constructed before the stream configuration is
     * built, because what it can decode determines what is negotiated with the host.
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);


        // We don't want a title bar
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        // No FLAG_FULLSCREEN (deprecated since API 30): hideSystemUi below hides the system bars
        // through WindowInsetsController, and on the supported TV boxes there are none to hide.

        // If we're going to use immersive mode, we want to have the entire screen.
        // This replaces SYSTEM_UI_FLAG_LAYOUT_STABLE|LAYOUT_HIDE_NAVIGATION|LAYOUT_FULLSCREEN.
        UiHelper.layOutUnderSystemBars(getWindow());

        // FLAG_ALT_FOCUSABLE_IM keeps stick events from going through the soft keyboard's process
        // on their way here; see SoftKeyboardFocus. toggleKeyboard() clears it.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);

        // Re-hide the system bars whenever they reappear. This replaces the deprecated
        // setOnSystemUiVisibilityChangeListener; BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        // already auto-hides them, but we keep the re-arm so a bar that is shown for any
        // other reason doesn't stay over the stream.
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            if (connected && insets.isVisible(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars())) {
                hideSystemUi(2000);
            }

            // Tell StreamView whether the soft keyboard is up, so it knows whether to keep
            // intercepting keys ahead of the IME. Null-checked because this listener is
            // registered before setContentView() has run.
            if (streamView != null) {
                boolean imeVisible = insets.isVisible(WindowInsets.Type.ime());
                streamView.setImeVisible(imeVisible);

                // Sit the echo directly on top of the keyboard, at whatever height it chose.
                int imeInset = imeVisible ? insets.getInsets(WindowInsets.Type.ime()).bottom : 0;
                if (imeInset != imePreviewInset) {
                    imePreviewInset = imeInset;

                    ViewGroup.MarginLayoutParams params =
                            (ViewGroup.MarginLayoutParams) imePreviewOverlay.getLayoutParams();
                    params.bottomMargin = imeInset;
                    imePreviewOverlay.setLayoutParams(params);
                }

                // Forget what was typed once the keyboard goes away. Acted on at the transition
                // because this listener fires on every insets change during a stream.
                if (imeWasVisible && !imeVisible) {
                    // Including what the host is believed to hold: the next keyboard opens over
                    // text this can no longer account for, so reconciling against it would send
                    // backspaces for characters nobody asked to remove.
                    imeTextModel.reset();
                }
                imeWasVisible = imeVisible;
                if (softKeyboardFocus.onVisibility(imeVisible)) {
                    scheduleSoftKeyboardStep(SoftKeyboardFocus.CLOSE_MS);
                }

                refreshImePreview();
            }

            return v.onApplyWindowInsets(insets);
        });

        // Change volume button behavior
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        // Inflate the content
        setContentView(R.layout.activity_game);

        // Start the spinner
        spinner = SpinnerDialog.displayDialog(this, getResources().getString(R.string.conn_establishing_title),
                getResources().getString(R.string.conn_establishing_msg), true);

        // Read the stream preferences
        prefConfig = PreferenceConfiguration.readPreferences(this);
        tombstonePrefs = Game.this.getSharedPreferences("DecoderTombstone", 0);

        // Enter landscape unless we're on a square screen
        setPreferredOrientationForCurrentDisplay();

        if (prefConfig.scaleMode != PreferenceConfiguration.ScaleMode.FIT ||
                shouldIgnoreInsetsForResolution(prefConfig.width, prefConfig.height)) {
            // Allow the activity to layout under notches if the fill-screen option
            // was turned on by the user or it's a full-screen native resolution
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }

        // Listen for non-touch events on the game surface
        streamView = findViewById(R.id.surfaceView);
        streamView.setOnGenericMotionListener(this);
        streamView.setOnKeyListener(this);
        streamView.setInputCallbacks(this);
        // StreamView is the IME's target, so it has to be focusable and hold focus for the
        // soft keyboard to attach to anything.
        streamView.setFocusableInTouchMode(true);
        streamView.requestFocus();

        // Listen for touch events on the background touch view to enable trackpad mode
        // to work on areas outside of the StreamView itself. We use a separate View
        // for this rather than just handling it at the Activity level, because that
        // allows proper touch splitting, which the OSC relies upon.
        View backgroundTouchView = findViewById(R.id.backgroundTouchView);
        backgroundTouchView.setOnTouchListener(this);

        notificationOverlayView = findViewById(R.id.notificationOverlay);

        performanceOverlayView = findViewById(R.id.performanceOverlay);
        performanceOverlayContainer = findViewById(R.id.performanceOverlayContainer);
        performanceSparklines = findViewById(R.id.performanceSparklines);

        imePreviewOverlay = findViewById(R.id.imePreviewOverlay);
        controllerBatteryOverlay = findViewById(R.id.controllerBatteryOverlay);

        inputCaptureProvider = InputCaptureManager.getInputCaptureProvider(this);

        streamView.setOnCapturedPointerListener(this::handleMotionEvent);

        acquireWifiLocks();

        appName = Game.this.getIntent().getStringExtra(EXTRA_APP_NAME);
        pcName = Game.this.getIntent().getStringExtra(EXTRA_PC_NAME);
        pcUuid = Game.this.getIntent().getStringExtra(EXTRA_PC_UUID);

        String host = Game.this.getIntent().getStringExtra(EXTRA_HOST);
        int port = Game.this.getIntent().getIntExtra(EXTRA_PORT, NvHTTP.DEFAULT_HTTP_PORT);
        int httpsPort = Game.this.getIntent().getIntExtra(EXTRA_HTTPS_PORT, 0); // 0 is treated as unknown
        int appId = Game.this.getIntent().getIntExtra(EXTRA_APP_ID, StreamConfiguration.INVALID_APP_ID);
        String uniqueId = Game.this.getIntent().getStringExtra(EXTRA_UNIQUEID);
        boolean appSupportsHdr = Game.this.getIntent().getBooleanExtra(EXTRA_APP_HDR, false);
        byte[] derCertData = Game.this.getIntent().getByteArrayExtra(EXTRA_SERVER_CERT);

        app = new NvApp(appName != null ? appName : "app", appId, appSupportsHdr);

        X509Certificate serverCert = null;
        try {
            if (derCertData != null) {
                serverCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(derCertData));
            }
        } catch (CertificateException e) {
            e.printStackTrace();
        }

        if (appId == StreamConfiguration.INVALID_APP_ID) {
            finish();
            return;
        }

        // Initialize the MediaCodec helper before creating the decoder
        GlPreferences glPrefs = GlPreferences.readPreferences(this);
        MediaCodecHelper.initialize(this);

        // Check if the user has enabled HDR
        boolean willStreamHdr = false;
        if (prefConfig.enableHdr) {
            // The stream's HDR mode is HDR10, so the display has to take HDR10
            willStreamHdr = HdrSupport.displaySupportsHdr10(getActivityDisplay());

            if (!willStreamHdr) {
                // Nope, no HDR for us :(
                Toast.makeText(this, "Display does not support HDR10", Toast.LENGTH_LONG).show();
            }
        }

        // The preference sets the initial state only. From here it's owned by the game menu,
        // which can toggle the overlay on and off without restarting the stream.
        requestedPerformanceOverlayVisibility = prefConfig.enablePerfOverlay ? View.VISIBLE : View.GONE;
        performanceOverlayContainer.setVisibility(requestedPerformanceOverlayVisibility);

        decoderRenderer = new MediaCodecDecoderRenderer(
                this,
                prefConfig,
                new CrashListener() {
                    // commit() is required here, not apply(): the app is about to crash on
                    // return, so a background write would be lost. Suppressed rather than
                    // "fixed" - see the comment below.
                    @SuppressLint("ApplySharedPref")
                    @Override
                    public void notifyCrash(Exception e) {
                        // The MediaCodec instance is going down due to a crash
                        // let's tell the user something when they open the app again

                        // We must use commit because the app will crash when we return from this function
                        tombstonePrefs.edit().putInt("CrashCount", tombstonePrefs.getInt("CrashCount", 0) + 1).commit();
                        reportedCrash = true;
                    }

                    @Override
                    public void notifyDecoderGaveUp() {
                        runOnUiThread(() -> {
                            decoderGaveUp = true;
                            endStreamIfDecoderGaveUp();
                        });
                    }
                },
                tombstonePrefs.getInt("CrashCount", 0),
                willStreamHdr,
                glPrefs.glRenderer,
                this);

        // Don't stream HDR if the decoder can't support it
        if (willStreamHdr && !decoderRenderer.isHevcMain10Hdr10Supported() && !decoderRenderer.isAv1Main10Supported()) {
            willStreamHdr = false;
            Toast.makeText(this, "Decoder does not support HDR10 profile", Toast.LENGTH_LONG).show();
        }

        // Display a message to the user if HEVC was forced on but we still didn't find a decoder
        if (prefConfig.videoFormat == PreferenceConfiguration.FormatOption.FORCE_HEVC && !decoderRenderer.isHevcSupported()) {
            Toast.makeText(this, "No HEVC decoder found", Toast.LENGTH_LONG).show();
        }

        // Display a message to the user if AV1 was forced on but we still didn't find a decoder
        if (prefConfig.videoFormat == PreferenceConfiguration.FormatOption.FORCE_AV1 && !decoderRenderer.isAv1Supported()) {
            Toast.makeText(this, "No AV1 decoder found", Toast.LENGTH_LONG).show();
        }

        // H.264 is always supported
        int supportedVideoFormats = MoonBridge.VIDEO_FORMAT_H264;
        if (decoderRenderer.isHevcSupported()) {
            supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_H265;
            if (willStreamHdr && decoderRenderer.isHevcMain10Hdr10Supported()) {
                supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_H265_MAIN10;
            }
        }
        if (decoderRenderer.isAv1Supported()) {
            supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_AV1_MAIN8;
            if (willStreamHdr && decoderRenderer.isAv1Main10Supported()) {
                supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_AV1_MAIN10;
            }
        }

        if (willStreamHdr && pcUuid != null) {
            hdrMetadataMemory = new HdrMetadataMemory(
                    getSharedPreferences(HDR_METADATA_PREFS, 0).getString(pcUuid, null));
            decoderRenderer.setExpectedHdrMetadata(hdrMetadataMemory.expected());
        }

        int gamepadMask = ControllerHandler.getAttachedControllerMask(this);
        if (!prefConfig.multiController) {
            // Always set gamepad 1 present for when multi-controller is
            // disabled for games that don't properly support detection
            // of gamepads removed and replugged at runtime.
            gamepadMask = 1;
        }
        // Set to the optimal mode for streaming
        float displayRefreshRate = prepareDisplayForRendering();
        LimeLog.info("Display refresh rate: "+displayRefreshRate);

        // If the user requested frame pacing using a capped FPS, we will need to change our
        // desired FPS setting here in accordance with the active display refresh rate.
        FramePacingSelector pacing = FramePacingSelector.select(displayRefreshRate, prefConfig.fps, prefConfig.framePacing);
        int chosenFrameRate = pacing.frameRate;
        prefConfig.framePacing = pacing.framePacing;

        // Logged here rather than inside the selector so the selector stays free of android.util.Log
        // and can be reached from a JVM test. Once per stream, so the string build costs nothing.
        LimeLog.info(switch (pacing.decision) {
            case AS_REQUESTED -> "Frame pacing: requesting " + chosenFrameRate + " as asked";
            case DROP_ABOVE_REFRESH -> "Using drop mode for FPS > Hz";
            case BOGUS_REFRESH_RATE -> "Bogus refresh rate: " + Math.round(displayRefreshRate);
            case FRACTIONAL_RATE -> "Fractional display rate " + displayRefreshRate
                    + "; requesting " + chosenFrameRate;
            case CAPPED_BELOW_REFRESH -> "Adjusting FPS target for screen to " + chosenFrameRate;
        });

        StreamConfiguration config = new StreamConfiguration.Builder()
                .setResolution(prefConfig.width, prefConfig.height)
                .setLaunchRefreshRate(prefConfig.fps)
                .setRefreshRate(chosenFrameRate)
                .setApp(app)
                .setBitrate(prefConfig.bitrate)
                .setEnableSops(prefConfig.enableSops)
                .enableLocalAudioPlayback(prefConfig.playHostAudio)
                .setContinuousAudio(prefConfig.continuousAudio)
                .setMaxPacketSize(1392)
                .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_AUTO) // NvConnection will perform LAN and VPN detection
                .setSupportedVideoFormats(supportedVideoFormats)
                .setAttachedGamepadMask(gamepadMask)
                // Rounded, not truncated: the host paces against this value, and a cast loses
                // a hundredth of a hertz on the fractional NTSC modes both target boxes use.
                // 59.94f * 100 is 5993.99986 in float, so a cast sends 5993.
                .setClientRefreshRateX100(Math.round(displayRefreshRate * 100))
                .setAudioConfiguration(prefConfig.audioConfiguration)
                .setEncryptionFlags(prefConfig.encryptionFlags)
                .setColorSpace(decoderRenderer.getPreferredColorSpace())
                .setColorRange(decoderRenderer.getPreferredColorRange())
                .build();

        // Initialize the connection
        conn = new NvConnection(getApplicationContext(),
                new ComputerDetails.AddressTuple(host, port),
                httpsPort, uniqueId, config,
                PlatformBinding.getCryptoProvider(this), serverCert);
        controllerHandler = new ControllerHandler(this, conn, this, prefConfig);
        keyboardTranslator = new KeyboardTranslator();

        InputManager inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        inputManager.registerInputDeviceListener(keyboardTranslator, null);

        // Initialize touch contexts
        applyMouseMode();

        if (prefConfig.usbDriver) {
            // Start the USB driver
            bindService(new Intent(this, UsbDriverService.class),
                    usbDriverServiceConnection, Service.BIND_AUTO_CREATE);
        }

        if (!decoderRenderer.isAvcSupported()) {
            if (spinner != null) {
                spinner.dismiss();
                spinner = null;
            }

            // If we can't find an AVC decoder, we can't proceed
            Dialog.displayDialog(this, getResources().getString(R.string.conn_error_title),
                    "This device or ROM doesn't support hardware accelerated H.264 playback.", true);
            return;
        }

        // The connection will be started when the surface gets created
        streamView.getHolder().addCallback(this);
    }

    /**
     * Locks the stream to landscape.
     *
     * <p>There used to be a branch here for squarish displays — foldables and some tablets —
     * that allowed portrait or free rotation when the stream resolution called for it. It went
     * with the rest of the phone-shaped handling; a streaming client on a TV is landscape.
     */
    private void setPreferredOrientationForCurrentDisplay() {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE);
    }

    /** {@inheritDoc} Re-evaluates orientation, insets and the system UI after a config change. */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        // Set requested orientation for possible new screen size
        setPreferredOrientationForCurrentDisplay();
    }


    /**
     * {@inheritDoc}
     *
     * <p>Asks for input events as they happen. Without this, moves of a stick, trigger or mouse are
     * held back and delivered in lock-step with VBlank, which adds up to one display frame of
     * latency. Buttons are never held back.
     *
     * <p>Not in {@code onCreate()}, where these calls used to be. A view passes the request up to
     * the window through its parents, and before the window is attached there is nothing at the top
     * to receive it. Android 14 picks up what was asked for earlier when the window attaches, but
     * Android 11 does not, so on the Shield the request was lost. Asking in both places would not
     * help: a view ignores a request it has already made.
     *
     * <p>Once is enough. The window follows the view that has focus, and Android passes its request
     * up again whenever the focus moves back to it. Check it with
     * {@code dumpsys activity top | grep mUnbufferedInputSource}; see HARDWARE_TESTING.md section 45.
     */
    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();

        streamView.requestUnbufferedDispatch(UNBUFFERED_INPUT_SOURCES);
        // The background view is never focused, so only its pointer events are affected
        findViewById(R.id.backgroundTouchView).requestUnbufferedDispatch(UNBUFFERED_INPUT_SOURCES);
    }

    /** {@inheritDoc} Re-establishes pointer capture and the system UI state on regaining focus. */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        // We can't guarantee the state of modifiers keys which may have
        // lifted while focus was not on us. Clear the modifier state.
        this.modifierFlags = 0;

        // With Android native pointer capture, capture is lost when focus is lost,
        // so it must be requested again when focus is regained.
        inputCaptureProvider.onWindowFocusChanged(hasFocus);
    }

    /** @return true if this refresh rate matches the stream frame rate closely enough to be exact */
    private boolean isRefreshRateEqualMatch(float refreshRate) {
        return refreshRate >= prefConfig.fps &&
                refreshRate <= prefConfig.fps + 3;
    }

    /** @return true if this refresh rate is an integer multiple of the stream rate, so frames pace evenly */
    private boolean isRefreshRateGoodMatch(float refreshRate) {
        return refreshRate >= prefConfig.fps &&
                Math.round(refreshRate) % prefConfig.fps <= 3;
    }

    /**
     * @return true if display cutouts should be ignored for this stream resolution. Honouring the
     *         inset would letterbox a stream that exactly matches the panel, which is worse than
     *         losing a few pixels behind the cutout.
     */
    private boolean shouldIgnoreInsetsForResolution(int width, int height) {
        // Never ignore insets for non-native resolutions
        if (!PreferenceConfiguration.isNativeResolution(width, height)) {
            return false;
        }

        Display display = getActivityDisplay();
        for (Display.Mode candidate : display.getSupportedModes()) {
            // Ignore insets if this is an exact match for the display resolution
            if ((width == candidate.getPhysicalWidth() && height == candidate.getPhysicalHeight()) ||
                    (height == candidate.getPhysicalWidth() && width == candidate.getPhysicalHeight())) {
                return true;
            }
        }

        return false;
    }

    /** @return true if the user allows dropping to a lower refresh rate that matches the stream better */
    private boolean mayReduceRefreshRate() {
        return prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS ||
                prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS ||
                (prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_BALANCED && prefConfig.reduceRefreshRate);
    }

    /**
     * Returns the display this activity is attached to.
     *
     * Replaces the deprecated getWindowManager().getDefaultDisplay(). Activity.getDisplay()
     * can return null when the activity isn't attached to a display, which the old API never
     * did, so fall back to the default display to preserve the previous non-null contract.
     */
    private Display getActivityDisplay() {
        Display display = getDisplay();
        if (display == null) {
            display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        }
        return display;
    }

    /**
     * Chooses the display mode for this stream and applies the window configuration that goes with
     * it: resolution, refresh rate, HDR, cutout handling and system UI visibility.
     *
     * <p>Mode selection prefers an exact refresh rate match, then an integer multiple, and only
     * changes resolution when that gains something — switching modes is visible to the user, so it
     * has to be worth it.
     *
     * @return the refresh rate the display was configured for
     */
    private float prepareDisplayForRendering() {
        Display display = getActivityDisplay();
        WindowManager.LayoutParams windowLayoutParams = getWindow().getAttributes();
        float displayRefreshRate;

        // On M, we can explicitly set the optimal display mode
        Display.Mode bestMode = display.getMode();
        boolean isNativeResolutionStream = PreferenceConfiguration.isNativeResolution(prefConfig.width, prefConfig.height);
        boolean refreshRateIsGood = isRefreshRateGoodMatch(bestMode.getRefreshRate());
        boolean refreshRateIsEqual = isRefreshRateEqualMatch(bestMode.getRefreshRate());

        LimeLog.info("Current display mode: "+bestMode.getPhysicalWidth()+"x"+
                bestMode.getPhysicalHeight()+"x"+bestMode.getRefreshRate());

        int widestMode = DisplayModeLimit.widest(prefConfig.width, bestMode.getPhysicalWidth());

        for (Display.Mode candidate : display.getSupportedModes()) {
            boolean refreshRateReduced = candidate.getRefreshRate() < bestMode.getRefreshRate();
            boolean resolutionReduced = candidate.getPhysicalWidth() < bestMode.getPhysicalWidth() ||
                    candidate.getPhysicalHeight() < bestMode.getPhysicalHeight();
            boolean resolutionFitsStream = candidate.getPhysicalWidth() >= prefConfig.width &&
                    candidate.getPhysicalHeight() >= prefConfig.height;

            LimeLog.info("Examining display mode: "+candidate.getPhysicalWidth()+"x"+
                    candidate.getPhysicalHeight()+"x"+candidate.getRefreshRate());

            if (candidate.getPhysicalWidth() > widestMode) {
                continue;
            }

            // On non-4K streams, we force the resolution to never change unless it's above
            // 60 FPS, which may require a resolution reduction due to HDMI bandwidth limitations,
            // or it's a native resolution stream.
            if (prefConfig.width < 3840 && prefConfig.fps <= 60 && !isNativeResolutionStream) {
                if (display.getMode().getPhysicalWidth() != candidate.getPhysicalWidth() ||
                        display.getMode().getPhysicalHeight() != candidate.getPhysicalHeight()) {
                    continue;
                }
            }

            // Make sure the resolution doesn't regress unless if it's over 60 FPS
            // where we may need to reduce resolution to achieve the desired refresh rate.
            if (resolutionReduced && !(prefConfig.fps > 60 && resolutionFitsStream)) {
                continue;
            }

            if (mayReduceRefreshRate() && refreshRateIsEqual && !isRefreshRateEqualMatch(candidate.getRefreshRate())) {
                // If we had an equal refresh rate and this one is not, skip it. In min latency
                // mode, we want to always prefer the highest frame rate even though it may cause
                // microstuttering.
                continue;
            }
            else if (refreshRateIsGood) {
                // We've already got a good match, so if this one isn't also good, it's not
                // worth considering at all.
                if (!isRefreshRateGoodMatch(candidate.getRefreshRate())) {
                    continue;
                }

                if (mayReduceRefreshRate()) {
                    // User asked for the lowest possible refresh rate, so don't raise it if we
                    // have a good match already
                    if (candidate.getRefreshRate() > bestMode.getRefreshRate()) {
                        continue;
                    }
                }
                else {
                    // User asked for the highest possible refresh rate, so don't reduce it if we
                    // have a good match already
                    if (refreshRateReduced) {
                        continue;
                    }
                }
            }
            else if (!isRefreshRateGoodMatch(candidate.getRefreshRate())) {
                // We didn't have a good match and this match isn't good either, so just don't
                // reduce the refresh rate.
                if (refreshRateReduced) {
                    continue;
                }
            } else {
                // We didn't have a good match and this match is good. Prefer this refresh rate
                // even if it reduces the refresh rate. Lowering the refresh rate can be beneficial
                // when streaming a 60 FPS stream on a 90 Hz device. We want to select 60 Hz to
                // match the frame rate even if the active display mode is 90 Hz.
            }

            bestMode = candidate;
            refreshRateIsGood = isRefreshRateGoodMatch(candidate.getRefreshRate());
            refreshRateIsEqual = isRefreshRateEqualMatch(candidate.getRefreshRate());
        }

        LimeLog.info("Best display mode: "+bestMode.getPhysicalWidth()+"x"+
                bestMode.getPhysicalHeight()+"x"+bestMode.getRefreshRate());

        // Only apply new window layout parameters if we've actually changed the display mode
        if (display.getMode().getModeId() != bestMode.getModeId()) {
            // If we only changed refresh rate and we're on an OS that supports Surface.setFrameRate()
            // use that instead of using preferredDisplayModeId to avoid the possibility of triggering
            // bugs that can cause the system to switch from 4K60 to 4K24 on Chromecast 4K.
            if (prefConfig.enforceDisplayMode ||
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    display.getMode().getPhysicalWidth() != bestMode.getPhysicalWidth() ||
                    display.getMode().getPhysicalHeight() != bestMode.getPhysicalHeight()) {
                // Apply the display mode change
                windowLayoutParams.preferredDisplayModeId = bestMode.getModeId();
                getWindow().setAttributes(windowLayoutParams);
            }
            else {
                LimeLog.info("Using setFrameRate() instead of preferredDisplayModeId due to matching resolution");
            }
        }
        else {
            LimeLog.info("Current display mode is already the best display mode");
        }

        displayRefreshRate = bestMode.getRefreshRate();

        streamView.setFillDisplay(prefConfig.scaleMode == PreferenceConfiguration.ScaleMode.FILL);

        if (prefConfig.scaleMode == PreferenceConfiguration.ScaleMode.STRETCH) {
            // Set the surface to the size of the video
            streamView.getHolder().setFixedSize(prefConfig.width, prefConfig.height);
        }
        else {
            // Set the surface to scale based on the aspect ratio of the stream
            streamView.setDesiredAspectRatio((double)prefConfig.width / (double)prefConfig.height);
        }

        // Set the desired refresh rate that will get passed into setFrameRate() later
        desiredRefreshRate = displayRefreshRate;

        // TVs may take a few moments to switch refresh rates, so trust the mode that was asked
        // for rather than the one the display reports right now. Both supported boxes are TVs;
        // the phone branch, which took the lower of the two because Battery Saver can refuse a
        // mode, went with the deprecated FEATURE_TELEVISION check that chose between them.
        return displayRefreshRate;
    }

    private final Runnable hideSystemUi = () -> {
        WindowInsetsController controller = Game.this.getWindow().getInsetsController();
        if (controller == null) {
            return;
        }

        // Use immersive mode. BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE is the
        // WindowInsetsController equivalent of SYSTEM_UI_FLAG_IMMERSIVE_STICKY.
        UiHelper.layOutUnderSystemBars(Game.this.getWindow());
        controller.setSystemBarsBehavior(
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
    };

    /**
     * Hides the status and navigation bars after a delay.
     *
     * <p>Delayed rather than immediate because Android re-shows them in response to various
     * events; going straight back to hidden can fight the system and flicker.
     */
    private void hideSystemUi(int delay) {
        Handler h = getWindow().getDecorView().getHandler();
        if (h != null) {
            h.removeCallbacks(hideSystemUi);
            h.postDelayed(hideSystemUi, delay);
        }
    }

    /**
     * Keeps Wi-Fi out of power save for the stream. Released in {@link #onDestroy()}.
     *
     * <p>{@code WIFI_MODE_FULL_LOW_LATENCY} (API 29) is the lock that matters while streaming: it
     * holds while the app is in the foreground with the screen on. {@code WIFI_MODE_FULL_HIGH_PERF}
     * is deprecated from API 34, where a request for it gets a low-latency lock instead, so on the
     * Homatics it is a duplicate. On the Shield (API 30) it is still a lock of its own, the one in
     * effect whenever the low-latency lock is not, and whether that Wi-Fi stack honours the
     * low-latency lock alone has not been checked. Dropping it is a latency question for the
     * boxes, not a warning to silence (HARDWARE_TESTING §38).
     *
     * <p>No SecurityException handler: the one here was for Samsung Galaxy S10 phones, which threw
     * despite holding WAKE_LOCK, and neither supported box is one.
     */
    @SuppressWarnings("deprecation")
    private void acquireWifiLocks() {
        WifiManager wifiMgr = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);

        highPerfWifiLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Moonlight High Perf Lock");
        highPerfWifiLock.setReferenceCounted(false);
        highPerfWifiLock.acquire();

        lowLatencyWifiLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Moonlight Low Latency Lock");
        lowLatencyWifiLock.setReferenceCounted(false);
        lowLatencyWifiLock.acquire();
    }

    /** {@inheritDoc} Unbinds services and releases the decoder and input plumbing. */
    @Override
    protected void onDestroy() {
        super.onDestroy();

        if (controllerHandler != null) {
            controllerHandler.destroy();
        }
        if (keyboardTranslator != null) {
            InputManager inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
            inputManager.unregisterInputDeviceListener(keyboardTranslator);
        }

        if (lowLatencyWifiLock != null) {
            lowLatencyWifiLock.release();
        }
        if (highPerfWifiLock != null) {
            highPerfWifiLock.release();
        }

        if (connectedToUsbDriverService) {
            // Unbind from the discovery service
            usbDriverBinder = null;
            unbindService(usbDriverServiceConnection);
        }

        // Destroy the capture provider
        inputCaptureProvider.destroy();
    }

    /** {@inheritDoc} Releases input grab so the user isn't left captured behind another app. */
    @Override
    protected void onPause() {
        if (isFinishing()) {
            // Stop any further input device notifications before we lose focus (and pointer capture)
            if (controllerHandler != null) {
                controllerHandler.stop();
            }

            // Ungrab input to prevent further input device notifications
            setInputGrabState(false);

            // A start that is still under way ends now. onStop() comes only when the next screen is
            // up, and until then it could go on to launch or quit something on the host.
            if (connecting) {
                stopConnection();
            }

            // Withdraw the display mode request now rather than when the window goes. Android
            // ignores it while the window animates out but honours it again from then until the
            // window is hidden, so a TV whose home screen runs in another mode went 59.94 -> 60
            // -> 59.94 on the way out, freezing the screen for about 0.6 s each time (Shield TV).
            WindowManager.LayoutParams windowLayoutParams = getWindow().getAttributes();
            if (windowLayoutParams.preferredDisplayModeId != 0) {
                windowLayoutParams.preferredDisplayModeId = 0;
                getWindow().setAttributes(windowLayoutParams);
            }
        }

        super.onPause();
    }

    /** {@inheritDoc} Always ends the stream and finishes: the activity does not survive being stopped. */
    @Override
    protected void onStop() {
        super.onStop();

        SpinnerDialog.closeDialogs(this);
        Dialog.closeDialogs();

        if (conn != null) {
            int videoFormat = decoderRenderer.getActiveVideoFormat();

            displayedFailureDialog = true;

            /*
             * Before stopConnection(), which tears the renderer down.
             *
             * Labelled from whether a pad took audio at any point, not from whether one is taking
             * it now: disconnecting removes the pad from the sink before this runs, so asking the
             * sink labelled every run "off" - including a run with ninety seconds of pad audio in
             * it.
             */
            decoderRenderer.logStreamSummary(padAudioUsedThisStream ? "pad audio on"
                                                                    : "pad audio off");

            stopConnection();

            if (prefConfig.enableLatencyToast) {
                // Receive-to-enqueue only. The decoder half used to be shown in brackets beside
                // it, but the decoder's time is accumulated only in debug builds, so in a release
                // build that figure was always 0 and the bracket silently never appeared. Showing
                // one honest number beats a compound one whose second half is a coin flip.
                int averageReceiveToEnqueueLat = decoderRenderer.getAverageReceiveToEnqueueLatency();
                String message = null;
                if (averageReceiveToEnqueueLat > 0) {
                    message = getResources().getString(R.string.conn_client_latency)+" "+averageReceiveToEnqueueLat+" ms";
                }

                // Add the video codec to the post-stream toast
                if (message != null) {
                    message += " [";

                    if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                        message += "H.264";
                    }
                    else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
                        message += "HEVC";
                    }
                    else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
                        message += "AV1";
                    }
                    else {
                        message += "UNKNOWN";
                    }

                    if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0) {
                        message += " HDR";
                    }

                    message += "]";
                }

                if (message != null) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                }
            }

            // Clear the tombstone count if we terminated normally
            if (!reportedCrash && tombstonePrefs.getInt("CrashCount", 0) != 0) {
                tombstonePrefs.edit()
                        .putInt("CrashCount", 0)
                        .putInt("LastNotifiedCrashCount", 0)
                        .apply();
            }
        }

        finish();
    }

    /**
     * Grabs or releases local input as a whole: pointer capture, meta keys and the cursor.
     *
     * <p>Ungrabbed, input goes to Android instead of the host, which is how the user reaches the
     * navigation bar and the game menu without disconnecting.
     */
    private void setInputGrabState(boolean grab) {
        // Grab/ungrab the mouse cursor
        if (grab) {
            inputCaptureProvider.enableCapture();

            // Enabling capture may hide the cursor again, so
            // we will need to show it again.
            if (cursorVisible) {
                inputCaptureProvider.showCursor();
            }
        }
        else {
            inputCaptureProvider.disableCapture();
        }

        grabbedInput = grab;
    }

    private final Runnable toggleGrab = () -> setInputGrabState(!grabbedInput);

    // Returns true if the key stroke was consumed
    /**
     * Intercepts the keyboard shortcuts that control the client rather than the host — toggling
     * input grab, the performance overlay, and disconnecting.
     *
     * @return true if the key was consumed and must not be forwarded to the host
     */
    private boolean handleSpecialKeys(int androidKeyCode, boolean down) {
        int modifierMask = 0;
        int nonModifierKeyCode = KeyEvent.KEYCODE_UNKNOWN;

        if (androidKeyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            androidKeyCode == KeyEvent.KEYCODE_CTRL_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_CTRL;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
                 androidKeyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_SHIFT;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_ALT_LEFT ||
                 androidKeyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_ALT;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_META_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_META_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_META;
        }
        else {
            nonModifierKeyCode = androidKeyCode;
        }

        if (down) {
            this.modifierFlags |= modifierMask;
        }
        else {
            this.modifierFlags &= ~modifierMask;
        }

        // Handle the special combos on the key up
        if (waitingForAllModifiersUp || specialKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
            if (specialKeyCode == androidKeyCode) {
                // If this is a key up for the special key itself, eat that because the host never saw the original key down
                return true;
            }
            else if (modifierFlags != 0) {
                // While we're waiting for modifiers to come up, eat all key downs and allow all key ups to pass
                return down;
            }
            else {
                // When all modifiers are up, perform the special action
                switch (specialKeyCode) {
                    // Toggle input grab
                    case KeyEvent.KEYCODE_Z:
                        Handler h = getWindow().getDecorView().getHandler();
                        if (h != null) {
                            h.postDelayed(toggleGrab, 250);
                        }
                        break;

                    // Quit
                    case KeyEvent.KEYCODE_Q:
                        finish();
                        break;

                    // Toggle cursor visibility
                    case KeyEvent.KEYCODE_C:
                        if (!grabbedInput) {
                            inputCaptureProvider.enableCapture();
                            grabbedInput = true;
                        }
                        cursorVisible = !cursorVisible;
                        if (cursorVisible) {
                            inputCaptureProvider.showCursor();
                        } else {
                            inputCaptureProvider.hideCursor();
                        }
                        break;

                    default:
                        break;
                }

                // Reset special key state
                specialKeyCode = KeyEvent.KEYCODE_UNKNOWN;
                waitingForAllModifiersUp = false;
            }
        }
        // Check if Ctrl+Alt+Shift is down when a non-modifier key is pressed
        else if ((modifierFlags & (KeyboardPacket.MODIFIER_CTRL | KeyboardPacket.MODIFIER_ALT | KeyboardPacket.MODIFIER_SHIFT)) ==
                (KeyboardPacket.MODIFIER_CTRL | KeyboardPacket.MODIFIER_ALT | KeyboardPacket.MODIFIER_SHIFT) &&
                (down && nonModifierKeyCode != KeyEvent.KEYCODE_UNKNOWN)) {
            switch (androidKeyCode) {
                case KeyEvent.KEYCODE_Z:
                case KeyEvent.KEYCODE_Q:
                case KeyEvent.KEYCODE_C:
                    // Remember that a special key combo was activated, so we can consume all key
                    // events until the modifiers come up
                    specialKeyCode = androidKeyCode;
                    waitingForAllModifiersUp = true;
                    return true;

                default:
                    // This isn't a special combo that we consume on the client side
                    return false;
            }
        }

        // Not a special combo
        return false;
    }

    // We cannot simply use modifierFlags for all key event processing, because
    // some IMEs will not generate real key events for pressing Shift. Instead
    // they will simply send key events with isShiftPressed() returning true,
    // and we will need to send the modifier flag ourselves.
    /** @return the host modifier bitfield for this event's modifier state */
    private byte getModifierState(KeyEvent event) {
        // Start with the global modifier state to ensure we cover the case
        // detailed in https://github.com/moonlight-stream/moonlight-android/issues/840
        byte modifier = getModifierState();
        if (event.isShiftPressed()) {
            modifier |= KeyboardPacket.MODIFIER_SHIFT;
        }
        if (event.isCtrlPressed()) {
            modifier |= KeyboardPacket.MODIFIER_CTRL;
        }
        if (event.isAltPressed()) {
            modifier |= KeyboardPacket.MODIFIER_ALT;
        }
        if (event.isMetaPressed()) {
            modifier |= KeyboardPacket.MODIFIER_META;
        }
        modifier |= KeyboardTranslator.getImpliedModifiers(event.getKeyCode());
        return modifier;
    }

    /** @return the host modifier bitfield from our own tracked state, for synthesised events */
    private byte getModifierState() {
        return (byte) modifierFlags;
    }

    /** {@inheritDoc} Routed through {@link #handleKeyDown(KeyEvent)}. */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return handleKeyDown(event) || super.onKeyDown(keyCode, event);
    }

    /**
     * Builds the touch contexts for the configured mouse mode. Safe to call again at
     * any point, so the mode can be changed without restarting the stream.
     */
    private void applyMouseMode() {
        for (int i = 0; i < touchContextMap.length; i++) {
            // Cancel whatever the outgoing context was in the middle of. Dropping it while a
            // gesture is live leaves any held mouse button stuck on the host, and a trackpad
            // context mid-flick would carry on posting momentum callbacks after it is gone.
            if (touchContextMap[i] != null) {
                touchContextMap[i].cancelTouch();
            }

            // Exhaustive over the enum with no default, so adding a mouse mode becomes a compile
            // error here rather than silently falling into the relative context.
            touchContextMap[i] = switch (prefConfig.mouseMode) {
                case ABSOLUTE -> new AbsoluteTouchContext(conn, i, streamView, false);
                case ABSOLUTE_SWAPPED -> new AbsoluteTouchContext(conn, i, streamView, true);
                case TRACKPAD -> new TrackpadContext(conn, i);
                case RELATIVE -> new RelativeTouchContext(conn, i,
                        REFERENCE_HORIZ_RES, REFERENCE_VERT_RES,
                        streamView, prefConfig);
            };
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean handleCommitText(CharSequence text) {
        if (conn == null) {
            return false;
        }

        imeTextModel.commit(text);
        onImeTextChanged();
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public boolean handleComposingText(CharSequence text) {
        if (conn == null) {
            return false;
        }

        // Counted like any other text, so the host tracks the keyboard as the word is typed. Safe
        // only because the model compares rather than replays: this names the whole word so far,
        // and what goes out is the character that changed.
        imeTextModel.composing(text);
        onImeTextChanged();
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public boolean handleFinishComposingText() {
        if (conn == null) {
            return false;
        }
        imeTextModel.finishComposing();
        onImeTextChanged();
        return true;
    }

    /**
     * Called whenever the IME has changed the text it intends the host to hold.
     *
     * <p>Two things follow, at different speeds. The echo is redrawn immediately, because it is
     * feedback to someone mid-keystroke. The keystrokes themselves wait, for the reason below.
     */
    private void onImeTextChanged() {
        refreshImePreview();
        scheduleImeReconcile();
    }

    /**
     * Redraws the echo of the line being typed.
     *
     * <p>Shows what the host is being driven to hold, which the model knows rather than guesses:
     * every keystroke is sent by comparing against it, so the strip and the field agree by
     * construction rather than by two paths happening to stay in step. The keyboard covers the
     * bottom of the picture and a game's chat box with it, which is the only reason this is worth
     * drawing at all - the host has the same text, you just cannot see it.
     *
     * <p>Hidden when the line is empty, so the keyboard does not put a blank bar over the picture.
     *
     * <p>Runs on IME callbacks and on the insets listener. Never on a frame path.
     */
    private void refreshImePreview() {
        if (imePreviewOverlay == null) {
            return;
        }

        String preview = imeWasVisible ? ImePreview.build(imeTextModel.text()) : "";
        if (preview.isEmpty()) {
            imePreviewOverlay.setVisibility(View.GONE);
            return;
        }

        imePreviewOverlay.setText(preview);
        imePreviewOverlay.setVisibility(View.VISIBLE);
    }

    /**
     * Works out and sends the keystrokes at the end of this turn of the message loop, once.
     *
     * <p>Posted rather than done here, and that delay is the fix rather than an optimisation: an
     * IME delivers a compound change as several callbacks in a row, and Gboard's backspace over a
     * finished word arrives as a deletion of the whole word followed immediately by a composition
     * that puts most of it back. Acting on the deletion the moment it arrives sends the whole word
     * away and types it again. Waiting until the callbacks stop lets the two cancel out.
     */
    private void scheduleImeReconcile() {
        if (imeReconcileScheduled) {
            return;
        }

        imeReconcileScheduled = true;
        imeInputHandler.post(reconcileImeText);
    }

    /** {@inheritDoc} */
    @Override
    public boolean handleDeleteSurroundingText(int beforeLength, int afterLength) {
        if (conn == null) {
            return false;
        }

        // Recorded, not acted on: whether this costs the host anything depends on what the IME
        // does next, which is not known until the callbacks stop arriving.
        imeTextModel.delete(beforeLength, afterLength);
        onImeTextChanged();
        return true;
    }

    /**
     * Queues planned soft-keyboard events and starts the drain if it is not already running.
     *
     * <p>Deliberately does not restart a drain that is already pacing itself. A commit arriving
     * mid-keystroke is appended after whatever is still going out, not folded into it: overlapping
     * two independent plans could press a key that the earlier one still holds down, which is the
     * one thing {@link TextKeyPlanner#pace(List)} exists to prevent within a plan.
     */
    private void enqueueImeInput(List<TextKeyPlanner.Step> steps) {
        if (steps.isEmpty()) {
            return;
        }

        List<TextKeyPlanner.Timed> timeline = TextKeyPlanner.pace(steps);

        long base = Math.max(SystemClock.uptimeMillis(),
                imeQueueEndTime + TextKeyPlanner.KEY_GAP_MS);
        for (TextKeyPlanner.Timed timed : timeline) {
            imeInputQueue.add(new ScheduledStep(base + timed.offsetMs(), timed.step()));
        }
        imeQueueEndTime = base + timeline.get(timeline.size() - 1).offsetMs();

        if (!imeDrainScheduled) {
            imeDrainScheduled = true;
            imeInputHandler.postAtTime(drainImeInputQueue, base);
        }
    }

    /** {@inheritDoc} Forwards a key press to the host unless it is a client shortcut. */
    @Override
    public boolean handleKeyDown(KeyEvent event) {
        // onCreate() returns early, before conn, controllerHandler and keyboardTranslator exist,
        // when it is handed an invalid app ID - but only after the content view is up and this
        // listener registered, and finish() does not stop input reaching the window in between.
        // A key press in that window dereferenced null below and crashed the app (upstream
        // 28f26d2a guarded the same sites). The three are assigned together, so conn alone stands
        // for all of them. Returning false hands the key to the platform, which is right for a
        // screen that is already finishing. One field read per input event; nothing measurable.
        if (conn == null) {
            return false;
        }

        // Pass-through virtual navigation keys
        if ((event.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) {
            return false;
        }

        // Handle a synthetic back button event that some Android OS versions
        // create as a result of a right-click. This event WILL repeat if
        // the right mouse button is held down, so we ignore those.
        int eventSource = event.getSource();
        if ((eventSource == InputDevice.SOURCE_MOUSE ||
                eventSource == InputDevice.SOURCE_MOUSE_RELATIVE) &&
                event.getKeyCode() == KeyEvent.KEYCODE_BACK) {

            // Send the right mouse button event if mouse back and forward
            // are disabled. If they are enabled, handleMotionEvent() will take
            // care of this.
            if (!prefConfig.mouseNavButtons) {
                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
            }

            // Always return true, otherwise the back press will be propagated
            // up to the parent and finish the activity.
            return true;
        }

        boolean handled = false;

        if (ControllerHandler.isGameControllerDevice(event.getDevice())) {
            // Always try the controller handler first, unless it's an alphanumeric keyboard device.
            // Otherwise, controller handler will eat keyboard d-pad events.
            handled = controllerHandler.handleButtonDown(event);
        }

        // Try the keyboard handler if it wasn't handled as a game controller
        if (!handled) {
            // Let this method take duplicate key down events
            if (handleSpecialKeys(event.getKeyCode(), true)) {
                return true;
            }

            // Pass through keyboard input if we're not grabbing
            if (!grabbedInput) {
                return false;
            }

            // We'll send it as a raw key event if we have a key mapping, otherwise we'll send it
            // as UTF-8 text (if it's a printable character).
            short translated = keyboardTranslator.translate(event.getKeyCode(), event.getDeviceId(), event.getScanCode());
            if (translated == 0) {
                // Make sure it has a valid Unicode representation and it's not a dead character
                // (which we don't support). If those are true, we can send it as UTF-8 text.
                //
                // NB: We need to be sure this happens before the getRepeatCount() check because
                // UTF-8 events don't auto-repeat on the host side.
                int unicodeChar = event.getUnicodeChar();
                if ((unicodeChar & KeyCharacterMap.COMBINING_ACCENT) == 0 && (unicodeChar & KeyCharacterMap.COMBINING_ACCENT_MASK) != 0) {
                    conn.sendUtf8Text(new String(Character.toChars(unicodeChar)));
                    return true;
                }

                return false;
            }

            // Eat repeat down events
            if (event.getRepeatCount() > 0) {
                return true;
            }

            // Some IMEs delete with a key event instead of calling deleteSurroundingText - Gboard
            // does it in certain fields - and that never reaches handleDeleteSurroundingText. The
            // keystroke below carries it to the host on its own, so the model is told the
            // character has gone rather than asked to remove it. A held backspace still drifts,
            // since the host repeats at its own rate and the repeats above are eaten; dismissing
            // the keyboard resets the model either way.
            if (imeWasVisible && event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                imeTextModel.hostDeletedCharacter();
            }

            conn.sendKeyboardInput(translated, KeyboardPacket.KEY_DOWN, getModifierState(event),
                    keyboardTranslator.hasNormalizedMapping(event.getKeyCode(), event.getDeviceId(), event.getScanCode()) ? 0 : MoonBridge.SS_KBE_FLAG_NON_NORMALIZED);
        }

        return true;
    }

    /** {@inheritDoc} Routed through {@link #handleKeyUp(KeyEvent)}. */
    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return handleKeyUp(event) || super.onKeyUp(keyCode, event);
    }

    /**
     * {@inheritDoc}
     *
     * @return true if the key was consumed, either by a client shortcut or by being forwarded to
     *         the host
     */
    @Override
    public boolean handleKeyUp(KeyEvent event) {
        // Input can arrive before onCreate() finished setting up; see handleKeyDown().
        if (conn == null) {
            return false;
        }

        // Pass-through virtual navigation keys
        if ((event.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) {
            return false;
        }

        // Handle a synthetic back button event that some Android OS versions
        // create as a result of a right-click.
        int eventSource = event.getSource();
        if ((eventSource == InputDevice.SOURCE_MOUSE ||
                eventSource == InputDevice.SOURCE_MOUSE_RELATIVE) &&
                event.getKeyCode() == KeyEvent.KEYCODE_BACK) {

            // Send the right mouse button event if mouse back and forward
            // are disabled. If they are enabled, handleMotionEvent() will take
            // care of this.
            if (!prefConfig.mouseNavButtons) {
                conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
            }

            // Always return true, otherwise the back press will be propagated
            // up to the parent and finish the activity.
            return true;
        }

        boolean handled = false;
        if (ControllerHandler.isGameControllerDevice(event.getDevice())) {
            // Always try the controller handler first, unless it's an alphanumeric keyboard device.
            // Otherwise, controller handler will eat keyboard d-pad events.
            handled = controllerHandler.handleButtonUp(event);
        }

        // Try the keyboard handler if it wasn't handled as a game controller
        if (!handled) {
            if (handleSpecialKeys(event.getKeyCode(), false)) {
                return true;
            }

            // Pass through keyboard input if we're not grabbing
            if (!grabbedInput) {
                return false;
            }

            short translated = keyboardTranslator.translate(event.getKeyCode(), event.getDeviceId(), event.getScanCode());
            if (translated == 0) {
                // If we sent this event as UTF-8 on key down, also report that it was handled
                // when we get the key up event for it.
                int unicodeChar = event.getUnicodeChar();
                return (unicodeChar & KeyCharacterMap.COMBINING_ACCENT) == 0 && (unicodeChar & KeyCharacterMap.COMBINING_ACCENT_MASK) != 0;
            }

            conn.sendKeyboardInput(translated, KeyboardPacket.KEY_UP, getModifierState(event),
                    keyboardTranslator.hasNormalizedMapping(event.getKeyCode(), event.getDeviceId(), event.getScanCode()) ? 0 : MoonBridge.SS_KBE_FLAG_NON_NORMALIZED);
        }

        return true;
    }

    /** {@inheritDoc} Handles the batched character events Android sends for keycode-less text. */
    @Override
    public boolean onKeyMultiple(int keyCode, int repeatCount, KeyEvent event) {
        return handleKeyMultiple(event) || super.onKeyMultiple(keyCode, repeatCount, event);
    }

    /**
     * Handles the batched character events Android still sends for text that has no keycode,
     * forwarding them through the same path as text the IME commits.
     *
     * <p>{@code ACTION_MULTIPLE} and {@code getCharacters()} have been deprecated since API 29 with
     * no replacement, because the framework says it no longer sends them. Soft keyboards still do
     * (see below), so the path stays until the Homatics shows otherwise (HARDWARE_TESTING §38).
     */
    @SuppressWarnings("deprecation")
    private boolean handleKeyMultiple(KeyEvent event) {
        // We can receive keys from a software keyboard that don't correspond to any existing
        // KEYCODE value. Android will give those to us as an ACTION_MULTIPLE KeyEvent.
        //
        // Despite the fact that the Android docs say this is unused since API level 29, these
        // events are still sent as of Android 13 for the above case.
        //
        // For other cases of ACTION_MULTIPLE, we will not report those as handled so hopefully
        // they will be passed to us again as regular singular key events.
        if (event.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN || event.getCharacters() == null) {
            return false;
        }

        // Routed through the same path as committed text rather than straight to sendUtf8Text:
        // these are soft keyboard characters, and a game can only see the ones that arrive as
        // keystrokes. It also keeps them in order with anything already queued.
        return handleCommitText(event.getCharacters());
    }

    /** @return the context for this pointer index, or null if we track fewer fingers than that */
    private TouchContext getTouchContext(int actionIndex)
    {
        if (actionIndex < touchContextMap.length) {
            return touchContextMap[actionIndex];
        }
        else {
            return null;
        }
    }

    /** {@inheritDoc} Shows or hides the soft keyboard, reached by the three-finger tap gesture. */
    @Override
    public void toggleKeyboard() {
        LimeLog.info("Toggling keyboard overlay");

        // Not InputMethodManager.toggleSoftInput(): it is deprecated, it declines the request
        // depending on the focus state of the moment, and it flips blind - so it could desync from
        // the keyboard actually on screen. imeWasVisible is the insets listener's own answer, so
        // this asks for the state it wants rather than for a flip.
        if (imeWasVisible) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.ime());
            }
        }
        else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            softKeyboardFocus.open();
            scheduleSoftKeyboardStep(SoftKeyboardFocus.JOIN_MS);
        }
    }

    /** Replaces any step that is still due. */
    private void scheduleSoftKeyboardStep(long delayMs) {
        View decorView = getWindow().getDecorView();
        decorView.removeCallbacks(softKeyboardStep);
        decorView.postDelayed(softKeyboardStep, delayMs);
    }

    /**
     * @return true if the device that produced this event reports joystick axes, whatever the
     *         event's own source says. A DualShock touchpad arrives as a separate source on a
     *         device that is otherwise a gamepad, which is what this distinguishes.
     */
    private static boolean isFromJoystickDevice(MotionEvent event) {
        InputDevice device = event.getDevice();
        return device != null && (device.getSources() & InputDevice.SOURCE_CLASS_JOYSTICK) != 0;
    }

    /**
     * Central dispatcher for every pointer-like event: joystick axes, mouse movement and buttons,
     * stylus, and finger touches routed to the {@link TouchContext} for their pointer index.
     *
     * <p>Also intercepts the three-finger gestures that belong to the client rather than the host.
     *
     * @param view the view the event landed on, or null for events delivered to the activity
     * @return true if the event was consumed
     */
    private boolean handleMotionEvent(View view, MotionEvent event) {
        // Pass through mouse/touch/joystick input if we're not grabbing, or if onCreate() never
        // finished setting up (see handleKeyDown()). grabbedInput starts out true, so without the
        // null check the joystick branch below reached a null controllerHandler - a case
        // upstream's fix for the key handlers did not cover.
        if (conn == null || !grabbedInput) {
            return false;
        }

        int eventSource = event.getSource();
        if ((eventSource & InputDevice.SOURCE_CLASS_JOYSTICK) != 0) {
            if (controllerHandler.handleMotionEvent(event)) {
                return true;
            }
        }
        // MotionEvent.getDevice() is a locked cache lookup in InputManagerGlobal, and this method
        // runs per motion event - at the report rate of whatever produced it, which for a mouse in
        // relative mode is far above the frame rate. It used to be called twice, unconditionally,
        // to compute a value only this branch reads, so on the joystick path above it was resolved
        // and thrown away. Resolve it once, here, where it is actually needed.
        else if (isFromJoystickDevice(event) && controllerHandler.tryHandleTouchpadEvent(event)) {
            return true;
        }
        else if ((eventSource & InputDevice.SOURCE_CLASS_POINTER) != 0 ||
                 (eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0 ||
                 eventSource == InputDevice.SOURCE_MOUSE_RELATIVE)
        {
            // This case is for mice and non-finger touch devices
            if (eventSource == InputDevice.SOURCE_MOUSE ||
                    (eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0 || // SOURCE_TOUCHPAD
                    eventSource == InputDevice.SOURCE_MOUSE_RELATIVE ||
                    (event.getPointerCount() >= 1 &&
                            event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) ||
                    eventSource == 12290) // 12290 = Samsung DeX mode desktop mouse
            {
                int buttonState = event.getButtonState();
                int changedButtons = buttonState ^ lastButtonState;

                // The DeX touchpad on the Fold 4 sends proper right click events using BUTTON_SECONDARY,
                // but doesn't send BUTTON_PRIMARY for a regular click. Instead it sends ACTION_DOWN/UP,
                // so we need to fix that up to look like a sane input event to process it correctly.
                if (eventSource == 12290) {
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        buttonState |= MotionEvent.BUTTON_PRIMARY;
                    }
                    else if (event.getAction() == MotionEvent.ACTION_UP) {
                        buttonState &= ~MotionEvent.BUTTON_PRIMARY;
                    }
                    else {
                        // We may be faking the primary button down from a previous event,
                        // so be sure to add that bit back into the button state.
                        buttonState |= (lastButtonState & MotionEvent.BUTTON_PRIMARY);
                    }

                    changedButtons = buttonState ^ lastButtonState;
                }

                // Ignore mouse input if we're not capturing from our input source
                if (!inputCaptureProvider.isCapturingActive()) {
                    // We return true here because otherwise the events may end up causing
                    // Android to synthesize d-pad events.
                    return true;
                }

                // Always update the position before sending any button events. If we're
                // dealing with a stylus without hover support, our position might be
                // significantly different than before.
                if (inputCaptureProvider.eventHasRelativeMouseAxes(event)) {
                    // Send the deltas straight from the motion event
                    short deltaX = (short)inputCaptureProvider.getRelativeAxisX(event);
                    short deltaY = (short)inputCaptureProvider.getRelativeAxisY(event);

                    if (deltaX != 0 || deltaY != 0) {
                        if (prefConfig.absoluteMouseMode) {
                            // NB: view may be null, but we can unconditionally use streamView because we don't need to adjust
                            // relative axis deltas for the position of the streamView within the parent's coordinate system.
                            conn.sendMouseMoveAsMousePosition(deltaX, deltaY, (short)streamView.getWidth(), (short)streamView.getHeight());
                        }
                        else {
                            conn.sendMouseMove(deltaX, deltaY);
                        }
                    }
                }
                else if ((eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0) {
                    // If this input device is not associated with the view itself (like a trackpad),
                    // we'll convert the device-specific coordinates to use to send the cursor position.
                    // This really isn't ideal but it's probably better than nothing.
                    //
                    // Trackpad on newer versions of Android (Oreo and later) should be caught by the
                    // relative axes case above. If we get here, we're on an older version that doesn't
                    // support pointer capture.
                    InputDevice device = event.getDevice();
                    if (device != null) {
                        InputDevice.MotionRange xRange = device.getMotionRange(MotionEvent.AXIS_X, eventSource);
                        InputDevice.MotionRange yRange = device.getMotionRange(MotionEvent.AXIS_Y, eventSource);

                        // All touchpads coordinate planes should start at (0, 0)
                        if (xRange != null && yRange != null && xRange.getMin() == 0 && yRange.getMin() == 0) {
                            int xMax = (int)xRange.getMax();
                            int yMax = (int)yRange.getMax();

                            // Touchpads must be smaller than (65535, 65535)
                            if (xMax <= Short.MAX_VALUE && yMax <= Short.MAX_VALUE) {
                                conn.sendMousePosition((short)event.getX(), (short)event.getY(),
                                                       (short)xMax, (short)yMax);
                            }
                        }
                    }
                }
                else if (view != null) {
                    // Otherwise send absolute position based on the view for SOURCE_CLASS_POINTER
                    updateMousePosition(view, event);
                }

                if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                    // Send the vertical scroll packet
                    conn.sendMouseHighResScroll((short)(event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120));
                    conn.sendMouseHighResHScroll((short)(event.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120));
                }

                if ((changedButtons & MotionEvent.BUTTON_PRIMARY) != 0) {
                    if ((buttonState & MotionEvent.BUTTON_PRIMARY) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                    }
                }

                // Mouse secondary or stylus primary is right click (stylus down is left click)
                if ((changedButtons & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_STYLUS_PRIMARY)) != 0) {
                    if ((buttonState & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_STYLUS_PRIMARY)) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                    }
                }

                // Mouse tertiary or stylus secondary is middle click
                if ((changedButtons & (MotionEvent.BUTTON_TERTIARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
                    if ((buttonState & (MotionEvent.BUTTON_TERTIARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_MIDDLE);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_MIDDLE);
                    }
                }

                if (prefConfig.mouseNavButtons) {
                    if ((changedButtons & MotionEvent.BUTTON_BACK) != 0) {
                        if ((buttonState & MotionEvent.BUTTON_BACK) != 0) {
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_X1);
                        }
                        else {
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_X1);
                        }
                    }

                    if ((changedButtons & MotionEvent.BUTTON_FORWARD) != 0) {
                        if ((buttonState & MotionEvent.BUTTON_FORWARD) != 0) {
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_X2);
                        }
                        else {
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_X2);
                        }
                    }
                }

                lastButtonState = buttonState;
            }
            // This case is for fingers
            else
            {
                // If this is the parent view, we'll offset our coordinates to appear as if they
                // are relative to the StreamView like our StreamView touch events are.
                float xOffset, yOffset;
                if (view != streamView && !prefConfig.touchscreenTrackpad) {
                    xOffset = -streamView.getX();
                    yOffset = -streamView.getY();
                }
                else {
                    xOffset = 0.f;
                    yOffset = 0.f;
                }

                int actionIndex = event.getActionIndex();

                int eventX = (int)(event.getX(actionIndex) + xOffset);
                int eventY = (int)(event.getY(actionIndex) + yOffset);

                // Special handling for 3 finger gesture
                if (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN &&
                        event.getPointerCount() == 3) {
                    // Three fingers down
                    threeFingerDownTime = event.getEventTime();

                    // Cancel the first and second touches to avoid
                    // erroneous events
                    for (TouchContext aTouchContext : touchContextMap) {
                        aTouchContext.cancelTouch();
                    }

                    return true;
                }

                TouchContext context = getTouchContext(actionIndex);
                if (context == null) {
                    return false;
                }

                switch (event.getActionMasked())
                {
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_DOWN:
                    for (TouchContext touchContext : touchContextMap) {
                        touchContext.setPointerCount(event.getPointerCount());
                    }
                    context.touchDownEvent(eventX, eventY, event.getEventTime(), true);
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_UP:
                    if (event.getPointerCount() == 1 &&
                            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || (event.getFlags() & MotionEvent.FLAG_CANCELED) == 0)) {
                        // All fingers up
                        if (event.getEventTime() - threeFingerDownTime < THREE_FINGER_TAP_THRESHOLD) {
                            // This is a 3 finger tap to bring up the keyboard
                            toggleKeyboard();
                            return true;
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                        context.cancelTouch();
                    }
                    else {
                        context.touchUpEvent(eventX, eventY, event.getEventTime());
                    }

                    for (TouchContext touchContext : touchContextMap) {
                        touchContext.setPointerCount(event.getPointerCount() - 1);
                    }
                    if (actionIndex == 0 && event.getPointerCount() > 1 && !context.isCancelled()) {
                        // The original secondary touch now becomes primary
                        context.touchDownEvent(
                                (int)(event.getX(1) + xOffset),
                                (int)(event.getY(1) + yOffset),
                                event.getEventTime(), false);
                    }
                    break;
                case MotionEvent.ACTION_MOVE:
                    // ACTION_MOVE is special because it always has actionIndex == 0
                    // We'll call the move handlers for all indexes manually

                    // First process the historical events
                    for (int i = 0; i < event.getHistorySize(); i++) {
                        for (TouchContext aTouchContextMap : touchContextMap) {
                            if (aTouchContextMap.getActionIndex() < event.getPointerCount())
                            {
                                aTouchContextMap.touchMoveEvent(
                                        (int)(event.getHistoricalX(aTouchContextMap.getActionIndex(), i) + xOffset),
                                        (int)(event.getHistoricalY(aTouchContextMap.getActionIndex(), i) + yOffset),
                                        event.getHistoricalEventTime(i));
                            }
                        }
                    }

                    // Now process the current values
                    for (TouchContext aTouchContextMap : touchContextMap) {
                        if (aTouchContextMap.getActionIndex() < event.getPointerCount())
                        {
                            aTouchContextMap.touchMoveEvent(
                                    (int)(event.getX(aTouchContextMap.getActionIndex()) + xOffset),
                                    (int)(event.getY(aTouchContextMap.getActionIndex()) + yOffset),
                                    event.getEventTime());
                        }
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    for (TouchContext aTouchContext : touchContextMap) {
                        aTouchContext.cancelTouch();
                        aTouchContext.setPointerCount(0);
                    }
                    break;
                default:
                    return false;
                }
            }

            // Handled a known source
            return true;
        }

        // Unknown class
        return false;
    }

    /** {@inheritDoc} Joystick and mouse events delivered to the activity rather than a view. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        return handleMotionEvent(null, event) || super.onGenericMotionEvent(event);

    }

    /**
     * Sends a mouse position derived from a pointer event, using relative axes where pointer
     * capture provides them and absolute coordinates otherwise.
     */
    private void updateMousePosition(View touchedView, MotionEvent event) {
        // X and Y are already relative to the provided view object
        float eventX, eventY;

        // For our StreamView itself, we can use the coordinates unmodified.
        if (touchedView == streamView) {
            eventX = event.getX(0);
            eventY = event.getY(0);
        }
        else {
            // For the containing background view, we must subtract the origin
            // of the StreamView to get video-relative coordinates.
            eventX = event.getX(0) - streamView.getX();
            eventY = event.getY(0) - streamView.getY();
        }

        // We may get values slightly outside our view region on ACTION_HOVER_ENTER and ACTION_HOVER_EXIT.
        // Normalize these to the view size. We can't just drop them because we won't always get an event
        // right at the boundary of the view, so dropping them would result in our cursor never really
        // reaching the sides of the screen.
        eventX = Math.min(Math.max(eventX, 0), streamView.getWidth());
        eventY = Math.min(Math.max(eventY, 0), streamView.getHeight());

        conn.sendMousePosition((short)eventX, (short)eventY, (short)streamView.getWidth(), (short)streamView.getHeight());
    }

    /** {@inheritDoc} Joystick and mouse events delivered to the stream view. */
    @Override
    public boolean onGenericMotion(View view, MotionEvent event) {
        return handleMotionEvent(view, event);
    }

    /** {@inheritDoc} Touch events on the stream view, dispatched to the touch contexts. */
    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouch(View view, MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            // Tell the OS not to buffer input events for us
            //
            // NB: This is still needed even when we call the newer requestUnbufferedDispatch()!
            view.requestUnbufferedDispatch(event);
        }

        return handleMotionEvent(view, event);
    }

    /** {@inheritDoc} Updates the connection spinner with the stage now in progress. */
    @Override
    public void stageStarting(final String stage) {
        runOnUiThread(() -> {
            if (spinner != null) {
                spinner.setMessage(getResources().getString(R.string.conn_starting) + " " + stage);
            }
        });
    }

    /** {@inheritDoc} */
    @Override
    public void stageComplete(String stage) {
    }

    /**
     * Tears the stream down in dependency order: stop feeding input, stop the decoder's
     * presentation threads, then close the connection. Ends the attempt if it is not up yet.
     */
    private void stopConnection() {
        if (connecting || connected) {
            connecting = connected = false;

            controllerHandler.stop();

            // Drop anything the soft keyboard still had in flight. A plan is paced out over tens
            // of milliseconds per keystroke, so a commit made just before disconnecting would
            // otherwise keep posting key events at a connection that is being torn down.
            imeInputHandler.removeCallbacks(drainImeInputQueue);
            imeInputQueue.clear();
            imeDrainScheduled = false;
            imeQueueEndTime = 0;
            imeInputHandler.removeCallbacks(reconcileImeText);
            imeReconcileScheduled = false;
            imeTextModel.reset();
            refreshImePreview();

            // Update GameManager state to indicate we're no longer in game
            UiHelper.notifyStreamEnded(this);

            // Stop may take a few hundred ms to do some network I/O to tell
            // the server we're going away and clean up. Let it run in a separate
            // thread to keep things smooth for the UI. Inside moonlight-common,
            // we prevent another thread from starting a connection before and
            // during the process of stopping this one.
            new Thread(conn::stop).start();
        }
    }

    /** {@inheritDoc} Tells the user the host is not ready yet, rather than that it failed. */
    @Override
    public void stageRetrying(String stage) {
        runOnUiThread(() -> {
            if (spinner != null) {
                spinner.setMessage(getResources().getString(R.string.conn_starting_retry));
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Always ends with the failure dialog. This used to answer "retry" to any failure without
     * an error code and show nothing, which left the launch stuck on the retry message once
     * NvConnection ran out of attempts, and would have done the same for a native stage that
     * failed with code 0. Retrying is now NvConnection's call, made before this is reached.
     *
     * <p>The exception is a connection that we stopped ourselves, which can fail as a result.
     */
    @Override
    public void stageFailed(final String stage, final int portFlags, final int errorCode) {
        runOnUiThread(() -> {
            if (spinner != null) {
                spinner.dismiss();
                spinner = null;
            }

            if (!connecting) {
                return;
            }

            // The connection has ended by itself. This is for everything around it.
            stopConnection();

            if (!displayedFailureDialog) {
                displayedFailureDialog = true;
                LimeLog.severe(stage + " failed: " + errorCode);

                // If video initialization failed and the surface is still valid, display extra information for the user
                if (stage.contains("video") && streamView.getHolder().getSurface().isValid()) {
                    Toast.makeText(Game.this, getResources().getText(R.string.video_decoder_init_failed), Toast.LENGTH_LONG).show();
                }

                // A launch the host refused without an HTTP error has no code to show; its reason
                // arrives separately, through displayMessage().
                String dialogText = getResources().getString(R.string.conn_error_msg) + " " + stage
                        + (errorCode != 0 ? " (error " + errorCode + ")" : "");

                if (portFlags != 0) {
                    dialogText += "\n\n" + getResources().getString(R.string.check_ports_msg) + "\n" +
                            MoonBridge.stringifyPortFlags(portFlags, "\n");
                }

                Dialog.displayDialog(Game.this, getResources().getString(R.string.conn_error_title), dialogText, true);
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Distinguishes a graceful host-side end from a failure: only the latter gets an error
     * dialog, so quitting a game doesn't look like a crash.
     */
    @Override
    public void connectionTerminated(final int errorCode) {
        // Which ports this failure implicates, so the dialog below can name them.
        final int portFlags = MoonBridge.getPortFlagsFromTerminationErrorCode(errorCode);

        runOnUiThread(() -> {
            releaseDisplayAndInput();

            if (!displayedFailureDialog) {
                displayedFailureDialog = true;
                LimeLog.severe("Connection terminated: " + errorCode);
                stopConnection();

                // Display the error dialog if it was an unexpected termination.
                // Otherwise, just finish the activity immediately.
                if (errorCode != MoonBridge.ML_ERROR_GRACEFUL_TERMINATION) {
                    String message = switch (errorCode) {
                        case MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC ->
                                getResources().getString(R.string.no_video_received_error);

                        case MoonBridge.ML_ERROR_NO_VIDEO_FRAME ->
                                getResources().getString(R.string.no_frame_received_error);

                        case MoonBridge.ML_ERROR_UNEXPECTED_EARLY_TERMINATION,
                             MoonBridge.ML_ERROR_PROTECTED_CONTENT ->
                                getResources().getString(R.string.early_termination_error);

                        case MoonBridge.ML_ERROR_FRAME_CONVERSION ->
                                getResources().getString(R.string.frame_conversion_error);

                        default -> {
                            // We'll assume large errors are hex values
                            String errorCodeString = Math.abs(errorCode) > 1000
                                    ? Integer.toHexString(errorCode)
                                    : Integer.toString(errorCode);
                            yield getResources().getString(R.string.conn_terminated_msg) + "\n\n" +
                                    getResources().getString(R.string.error_code_prefix) + " " + errorCodeString;
                        }
                    };

                    if (portFlags != 0) {
                        message += "\n\n" + getResources().getString(R.string.check_ports_msg) + "\n" +
                                MoonBridge.stringifyPortFlags(portFlags, "\n");
                    }

                    Dialog.displayDialog(Game.this, getResources().getString(R.string.conn_terminated_title),
                            message, true);
                }
                else {
                    finish();
                }
            }
        });
    }

    /** Undoes what {@link #connectionStarted} took for the stream. Runs on the UI thread. */
    private void releaseDisplayAndInput() {
        // Let the display go to sleep now
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Stop processing controller input
        controllerHandler.stop();

        // Ungrab input
        setInputGrabState(false);
    }

    /**
     * Ends the stream with an explanation if the decoder has given up while it was running. Without
     * this the connection stays up and the last picture stays on screen until the user quits.
     *
     * <p>Leaving the stream takes the surface away, and the decoder cannot tell that from a fault.
     * By the time this runs, {@link #surfaceDestroyed} has then ended the stream already and
     * {@code connected} is false, so no dialog appears. It is also false if the decoder gave up
     * before the stream was up, which is why {@link #connectionStarted} calls this too.
     *
     * <p>Runs on the UI thread.
     */
    private void endStreamIfDecoderGaveUp() {
        if (!decoderGaveUp || !connected || displayedFailureDialog) {
            return;
        }

        displayedFailureDialog = true;
        LimeLog.severe("Ending the stream because the decoder gave up");

        releaseDisplayAndInput();
        stopConnection();

        Dialog.displayDialog(this, getResources().getString(R.string.conn_terminated_title),
                getResources().getString(R.string.decoder_gave_up_error), true);
    }

    /** {@inheritDoc} Shows or clears the poor-connection warning overlay. */
    @Override
    public void connectionStatusUpdate(final int connectionStatus) {
        runOnUiThread(() -> {
            if (prefConfig.disableWarnings) {
                return;
            }

            if (connectionStatus == MoonBridge.CONN_STATUS_POOR) {
                if (prefConfig.bitrate > 5000) {
                    notificationOverlayView.setText(getResources().getString(R.string.slow_connection_msg));
                }
                else {
                    notificationOverlayView.setText(getResources().getString(R.string.poor_connection_msg));
                }

                requestedNotificationOverlayVisibility = View.VISIBLE;
            }
            else if (connectionStatus == MoonBridge.CONN_STATUS_OKAY) {
                requestedNotificationOverlayVisibility = View.GONE;
            }

            notificationOverlayView.setVisibility(requestedNotificationOverlayVisibility);
        });
    }

    /** {@inheritDoc} The stream is live: dismiss the spinner and take input. */
    @Override
    public void connectionStarted() {
        runOnUiThread(() -> {
            if (spinner != null) {
                spinner.dismiss();
                spinner = null;
            }

            // The user has left in the meantime, and stopConnection() has seen to the rest
            if (!connecting) {
                return;
            }

            connected = true;
            connecting = false;
            controllerHandler.onConnectionStarted();

            // Grab input (and so hide the mouse cursor) after a short delay. Grabbing before the
            // spinner is dismissed is undone when it goes, and even now can be too early to
            // capture the pointer, so give the dismissal half a second to finish first. The stream
            // can have ended by then, and grabbing again would undo the release that came with it.
            Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(() -> {
                if (connected) {
                    setInputGrabState(true);
                }
            }, 500);

            // Keep the display on
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            // Update GameManager state to indicate we're in game
            UiHelper.notifyStreamConnected(Game.this);

            hideSystemUi(1000);

            endStreamIfDecoderGaveUp();
        });

        // Report this shortcut being used. ShortcutHelper does the IPC on its own background-
        // priority thread, so this costs the connection callback nothing.
        ComputerDetails computer = new ComputerDetails();
        computer.name = pcName;
        computer.uuid = pcUuid;
        ShortcutHelper shortcutHelper = new ShortcutHelper(this);
        shortcutHelper.reportComputerShortcutUsed(computer);
        if (appName != null) {
            // This may be null if launched from the "Resume Session" PC context menu item
            shortcutHelper.reportGameLaunched(computer, app);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Shown as a long toast, not the acknowledged message the interface describes: it does not
     * end the stream or wait for the user. What ends a failed launch is the stage failure that
     * follows it.
     */
    @Override
    public void displayMessage(final String message) {
        runOnUiThread(() -> Toast.makeText(Game.this, message, Toast.LENGTH_LONG).show());
    }

    /** {@inheritDoc} Shows a toast without interrupting the stream. */
    @Override
    public void displayTransientMessage(final String message) {
        if (!prefConfig.disableWarnings) {
            runOnUiThread(() -> Toast.makeText(Game.this, message, Toast.LENGTH_LONG).show());
        }
    }

    /** {@inheritDoc} Forwarded to the controller handler, which routes it to the right pad. */
    @Override
    public void rumble(short controllerNumber, short lowFreqMotor, short highFreqMotor) {
        LimeLog.info(String.format((Locale)null, "Rumble on gamepad %d: %04x %04x", controllerNumber, lowFreqMotor, highFreqMotor));

        controllerHandler.handleRumble(controllerNumber, lowFreqMotor, highFreqMotor);
    }

    /** {@inheritDoc} Forwarded to the controller handler. */
    @Override
    public void rumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger) {
        LimeLog.info(String.format((Locale)null, "Rumble on gamepad triggers %d: %04x %04x", controllerNumber, leftTrigger, rightTrigger));

        controllerHandler.handleRumbleTriggers(controllerNumber, leftTrigger, rightTrigger);
    }

    /** {@inheritDoc} Forwarded to the decoder, which may restart the codec. */
    @Override
    public void setHdrMode(boolean enabled, byte[] hdrMetadata) {
        LimeLog.info("Display HDR mode: " + (enabled ? "enabled" : "disabled"));
        decoderRenderer.setHdrMode(enabled, hdrMetadata);

        // Null for a stream that cannot be HDR. A null value removes the entry.
        if (hdrMetadataMemory != null && hdrMetadataMemory.onAnnouncement(enabled, hdrMetadata)) {
            getSharedPreferences(HDR_METADATA_PREFS, 0).edit()
                    .putString(pcUuid, hdrMetadataMemory.toStore()).apply();
        }
    }

    /** {@inheritDoc} Starts or stops motion reporting for one controller. */
    @Override
    public void setMotionEventState(short controllerNumber, byte motionType, short reportRateHz) {
        controllerHandler.handleSetMotionEventState(controllerNumber, motionType, reportRateHz);
    }

    /** {@inheritDoc} Sets a controller's light bar colour. */
    @Override
    public void setControllerLED(short controllerNumber, byte r, byte g, byte b) {
        controllerHandler.handleSetControllerLED(controllerNumber, r, g, b);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The connection is only started here, on the first surface change, because the decoder
     * needs a sized surface before it can be configured.
     */
    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (!surfaceCreated) {
            throw new IllegalStateException("Surface changed before creation!");
        }

        if (!attemptedConnection) {
            attemptedConnection = true;
            connecting = true;

            // Update GameManager state to indicate we're "loading" while connecting
            UiHelper.notifyStreamConnecting(Game.this);

            decoderRenderer.setRenderTarget(holder);
            conn.start(new LowLatencyAudioRenderer(prefConfig.enableAAudio, padAudioSink),
                    decoderRenderer, Game.this);
        }
    }

    /** {@inheritDoc} The surface exists but has no size yet; work waits for surfaceChanged. */
    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        float desiredFrameRate;

        surfaceCreated = true;

        // Android will pick the lowest matching refresh rate for a given frame rate value, so we want
        // to report the true FPS value if refresh rate reduction is enabled. We also report the true
        // FPS value if there's no suitable matching refresh rate. In that case, Android could try to
        // select a lower refresh rate that avoids uneven pull-down (ex: 30 Hz for a 60 FPS stream on
        // a display that maxes out at 50 Hz).
        if (mayReduceRefreshRate() || desiredRefreshRate < prefConfig.fps) {
            desiredFrameRate = prefConfig.fps;
        }
        else {
            // Otherwise, we will pretend that our frame rate matches the refresh rate we picked in
            // prepareDisplayForRendering(). This will usually be the highest refresh rate that our
            // frame rate evenly divides into, which ensures the lowest possible display latency.
            desiredFrameRate = desiredRefreshRate;
        }

        // Tell the OS about our frame rate to allow it to adapt the display refresh rate appropriately
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // We want to change frame rate even if it's not seamless, since prepareDisplayForRendering()
            // will not set the display mode on S+ if it only differs by the refresh rate. It depends
            // on us to trigger the frame rate switch here.
            holder.getSurface().setFrameRate(desiredFrameRate,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS);
        }
        else {
            holder.getSurface().setFrameRate(desiredFrameRate,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
        }

        // Producer throttling makes the compositor block a producer that is running ahead of the
        // display, which is exactly the wrong trade for a stream: frames arrive when the host sends
        // them, not when we choose to draw, so the back-pressure lands as latency rather than as
        // saved work. Turning it off is worth a frame of queueing on the paths that have it.
        //
        // API 37 (Android 17), so it reaches neither supported box today - the Shield is API 30 and
        // the Homatics API 34. Carried anyway so it starts working the moment either box takes an
        // update or a newer device joins the supported set, rather than needing to be rediscovered.
        // Nothing below API 37 is emulated here: the method simply does not exist before then.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            holder.getSurface().setProducerThrottlingEnabled(false);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The decoder must stop before this returns: rendering into a destroyed surface is a
     * native crash, not a caught exception.
     */
    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (!surfaceCreated) {
            throw new IllegalStateException("Surface destroyed before creation!");
        }

        if (attemptedConnection) {
            // Let the decoder know immediately that the surface is gone
            decoderRenderer.prepareForStop();

            // The connection may not be up yet, and would find no surface when it is
            stopConnection();
        }
    }

    /** {@inheritDoc} Posts the decoder's stats text to the overlay on the UI thread. */
    @Override
    public void onPerfUpdate(final String text) {
        // Appended here rather than in the decoder, which has no business knowing about audio, and
        // on this thread rather than the UI one - the decoder already hopped off the frame path to
        // format, and this is the same hop. Costs nothing when no pad is taking audio.
        final String full = text + padAudioSink.getOverlayText();

        runOnUiThread(() -> performanceOverlayView.setText(full));
    }

    /** {@inheritDoc} Hands the plots to the view, which redraws from them. */
    @Override
    public void onPerfPlots(final java.util.List<SparklinePlot> plots) {
        runOnUiThread(() -> performanceSparklines.setPlots(plots));
    }

    /**
     * {@inheritDoc} Key events from the stream view, before the IME sees them.
     *
     * <p>Deprecation suppressed for {@code ACTION_MULTIPLE}, for the reason given on
     * {@link #handleKeyMultiple}.
     */
    @SuppressWarnings("deprecation")
    @Override
    public boolean onKey(View view, int keyCode, KeyEvent keyEvent) {
        switch (keyEvent.getAction()) {
            case KeyEvent.ACTION_DOWN:
                return handleKeyDown(keyEvent);
            case KeyEvent.ACTION_UP:
                return handleKeyUp(keyEvent);
            case KeyEvent.ACTION_MULTIPLE:
                return handleKeyMultiple(keyEvent);
            default:
                return false;
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean isPerfOverlayVisible() {
        return requestedPerformanceOverlayVisibility == View.VISIBLE;
    }

    /** Shows or hides the performance overlay, from the game menu or a keyboard shortcut. */
    public void togglePerformanceOverlay() {
        requestedPerformanceOverlayVisibility =
                requestedPerformanceOverlayVisibility == View.VISIBLE ? View.GONE : View.VISIBLE;
        performanceOverlayContainer.setVisibility(requestedPerformanceOverlayVisibility);
    }

    /**
     * Opens the in-stream menu. The menu also shows every controller's battery along the bottom
     * of the screen for as long as it is up - see {@link #showControllerBatteryLabel}.
     *
     * @param device the controller that requested it, so the menu can offer that controller's own
     *               options, or null when opened from a keyboard or gesture
     */
    @Override
    public void showGameMenu(GameInputDevice device) {
        // Two USB pads can ask at the same moment
        if (gameMenu != null) {
            return;
        }

        // Close the latency measurement first: showing the menu stalls the decoder, and the
        // frames that queue behind it would otherwise be recorded as the worst samples of the
        // session. No-op in release.
        decoderRenderer.freezeLatencyHistograms();

        new GameMenu(this, conn, device);
    }

    /** {@inheritDoc} */
    @Override
    public void pressGameMenuKey(int keyCode) {
        if (gameMenu != null) {
            gameMenu.pressKey(keyCode);
        }
    }

    /** Called by the menu for each level it shows, before it is on screen. */
    void onGameMenuShown(GameMenu menu) {
        if (gameMenu == null) {
            controllerHandler.onGameMenuOpened();
        }
        gameMenu = menu;
        showControllerBatteryLabel();
    }

    /** Called by the menu when its last level has gone. */
    void onGameMenuClosed() {
        gameMenu = null;
        controllerHandler.onGameMenuClosed();
        hideControllerBatteryLabel();
    }

    /**
     * Fills the battery label from the controllers' last readings and shows it, or hides it when
     * no controller has anything to show. One entry per controller, in player order, so several
     * pads read side by side rather than the last one reported winning.
     *
     * <p>Numbered as the host numbers them - player 1 is controller number 0 - which is also how
     * the pad-audio submenu names pads, so a number here is the same pad there.
     *
     * <p>UI thread only: the menu opens from {@link #onBackPressed} or a controller button on the
     * main thread and calls this before showing each level. The stream keeps decoding behind the
     * menu, so this is not free time, but the text is built here on the UI thread, which the
     * decoder does not use, once per menu level. The label is a view in this activity's window
     * rather than a new window, and the menu's dialog is already a layer over the video for as
     * long as the label is up.
     */
    private void showControllerBatteryLabel() {
        var parts = new ArrayList<String>();
        for (ControllerBatteries.Reading reading : controllerHandler.batterySnapshot()) {
            int player = reading.controllerNumber() + 1;
            switch (reading.display()) {
                case LEVEL -> parts.add(getString(R.string.controller_battery_level,
                        player, reading.percentage()));
                case CHARGING -> parts.add(getString(R.string.controller_battery_charging,
                        player, reading.percentage()));
                case WIRED -> parts.add(getString(R.string.controller_battery_wired, player));
                // Never in a snapshot; listed so the switch stays exhaustive when Display grows
                case HIDDEN -> { }
            }
        }

        if (parts.isEmpty()) {
            controllerBatteryOverlay.setVisibility(View.GONE);
            return;
        }

        controllerBatteryOverlay.setText(
                String.join(getString(R.string.controller_battery_separator), parts));
        controllerBatteryOverlay.setVisibility(View.VISIBLE);
    }

    /** Takes the battery label down. UI thread; the menu calls it when its last dialog closes. */
    private void hideControllerBatteryLabel() {
        controllerBatteryOverlay.setVisibility(View.GONE);
    }

    /**
     * @return true if the USB driver has an Xbox wireless adapter running, which is what decides
     *         whether the game menu offers to pair a controller with it. False when the USB
     *         driver preference is off, since nothing binds the service then.
     */
    public boolean hasXboxWirelessDongle() {
        return usbDriverBinder != null && usbDriverBinder.hasXboxWirelessDongle();
    }

    /**
     * Puts the Xbox wireless adapter into pairing mode, standing in for the adapter's physical
     * pairing button. The driver turns it back off once a controller pairs.
     */
    public void startDonglePairing() {
        if (usbDriverBinder != null) {
            usbDriverBinder.setDonglePairingMode(true);
        }
    }

    /**
     * @return every GIP pad we are driving - adapter or cable - or empty if the driver is not
     *         bound. The game menu lists these so the user can send audio to one.
     */
    public List<GipController> getGipControllers() {
        if (usbDriverBinder == null) {
            return Collections.emptyList();
        }
        return usbDriverBinder.getGipControllers();
    }

    /** @return which pads are currently taking the stream's audio */
    public PadAudioSink getPadAudioSink() {
        return padAudioSink;
    }

    /** @return the multi-controller setting, which decides how the game menu numbers pads */
    public boolean isMultiControllerEnabled() {
        return prefConfig.multiController;
    }

    /**
     * Turns audio to a pad's headphone jack on or off mid-stream, reporting the outcome. A refusal
     * is either the two-pad bandwidth limit or a pad with no audio endpoint at all, and the toast
     * distinguishes them rather than leaving the user to wonder why the menu did nothing.
     */
    public void togglePadAudio(GipController controller) {
        final boolean enabling = !padAudioSink.isEnabled(controller);

        // Off the main thread, for the same reason setDonglePairingMode() is: both ends of this
        // are USB transfers. Disabling also joins the pad's sender thread, which can be inside a
        // bulk write with a one-second timeout, and that is far too long to hold the UI.
        new Thread(() -> {
            final boolean succeeded = enabling
                    ? padAudioSink.enable(controller)
                    : disablePadAudio(controller);

            final int message;

            if (succeeded) {
                if (enabling) {
                    padAudioUsedThisStream = true;
                }

                message = enabling ? R.string.toast_pad_audio_enabled
                                   : R.string.toast_pad_audio_disabled;
            }
            else if (!controller.hasAudioSupport()) {
                // Read after the attempt rather than before it, so the reason reported is the one
                // that actually stopped it rather than a guess made in advance
                message = R.string.toast_pad_audio_unsupported;
            }
            else {
                message = R.string.toast_pad_audio_failed;
            }

            new Handler(Looper.getMainLooper()).post(
                    () -> Toast.makeText(Game.this, message, Toast.LENGTH_SHORT).show());
        }).start();
    }

    /**
     * Sets the headphone volume on every pad taking audio.
     *
     * <p>Runs on the calling thread rather than being posted off it: a volume change is one short
     * GIP command per pad, not the format renegotiation and thread teardown that enabling and
     * disabling involve.
     */
    public void setPadAudioVolume(int percent) {
        padAudioSink.setVolume(percent);
    }

    /** Disabling always succeeds; wrapped so the toggle above can treat both directions alike. */
    private boolean disablePadAudio(GipController controller) {
        padAudioSink.disable(controller);
        return true;
    }

    /** Ends the stream and finishes the activity. */
    public void disconnect() {
        finish();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Used instead of the key handler because that also fires while the soft keyboard is open,
     * where Back should dismiss the keyboard rather than leave the stream.
     *
     * <p>Deprecated from API 33 in favour of {@code OnBackInvokedCallback}, which is API 33 itself.
     * The manifest sets {@code enableOnBackInvokedCallback="false"} for this activity, so one path
     * serves the Shield (API 30) and the Homatics alike, and on both this is what Back calls.
     */
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // Instead of "closing" the game activity, open the game menu. The user has to select
        // "Disconnect" within the game menu to actually disconnect from the remote host.
        //
        // Use onBackPressed() instead of the onKey handler, since onKey also captures events
        // while the on-screen keyboard is open. Going through onBackPressed ensures Android
        // handles the back key normally and we only open the menu when the activity would
        // otherwise be closed.
        showGameMenu(null);
    }
}
