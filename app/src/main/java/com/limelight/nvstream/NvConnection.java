package com.limelight.nvstream;

import android.app.ActivityManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.Semaphore;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import org.xmlpull.v1.XmlPullParserException;

import com.limelight.LimeLog;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.HostNoAnswerException;
import com.limelight.nvstream.http.LimelightCryptoProvider;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * A streaming session: the handshake with the host, and the input channel once it is running.
 *
 * <p>Startup is the involved part. It resolves the host address, works out whether this is a local
 * or remote connection (which changes bitrate and packet size), launches or resumes the app over
 * HTTPS, and only then hands off to moonlight-common-c, which owns the actual streams.
 *
 * <p>Afterwards this is mostly a thin, thread-safe façade over the native input API: the
 * {@code send*} methods below are called from the UI thread as input arrives and simply forward to
 * {@link MoonBridge}.
 *
 * <p>Only one connection may exist at a time, enforced by a static semaphore — the native library
 * holds global state, so a second overlapping connection would corrupt the first.
 */
public class NvConnection {
    // Context parameters
    private LimelightCryptoProvider cryptoProvider;
    private String uniqueId;
    private ConnectionContext context;
    private static final Semaphore connectionAllowed = new Semaphore(1);
    private final ConnectionSlot slot = new ConnectionSlot(connectionAllowed);
    // Whether moonlight-core began a stage. Only the thread that starts the connection uses it.
    private boolean stageStarted;
    private static final PendingLaunch pendingLaunch = new PendingLaunch();

    private final boolean isMonkey;
    private final Context appContext;

    public NvConnection(Context appContext, ComputerDetails.AddressTuple host, int httpsPort, String uniqueId, StreamConfiguration config, LimelightCryptoProvider cryptoProvider, X509Certificate serverCert)
    {
        this.appContext = appContext;
        this.cryptoProvider = cryptoProvider;
        this.uniqueId = uniqueId;

        this.context = new ConnectionContext();
        this.context.serverAddress = host;
        this.context.httpsPort = httpsPort;
        this.context.streamConfig = config;
        this.context.serverCert = serverCert;

        // This is unique per connection
        this.context.riKey = generateRiAesKey();
        this.context.riKeyId = generateRiKeyId();

        this.isMonkey = ActivityManager.isUserAMonkey();
    }
    
    /** @return a fresh AES key for the remote input stream, generated per session */
    private static SecretKey generateRiAesKey() {
        try {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");

            // RI keys are 128 bits
            keyGen.init(128);

            return keyGen.generateKey();
        } catch (NoSuchAlgorithmException e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }
    
    /** @return the key ID sent to the host alongside the remote input key */
    private static int generateRiKeyId() {
        return new SecureRandom().nextInt();
    }

    /**
     * Ends the stream, or the attempt to start one. An attempt that moonlight-core was already busy
     * with can still report that a stage failed, which the listener has to expect. Safe to call more
     * than once.
     */
    public void stop() {
        // Under its lock the slot cannot pass to the next connection, which the interrupt would hit
        synchronized (slot) {
            if (!slot.stop()) {
                // Nothing of ours is in moonlight-core. The launch thread sees for itself that it has
                // to stop.
                return;
            }

            // Interrupt any pending connection. This is thread-safe.
            MoonBridge.interruptConnection();
        }

        // Moonlight-core is not thread-safe with respect to connection start and stop, so
        // we must not invoke that functionality in parallel.
        synchronized (MoonBridge.class) {
            // A start that failed has cleaned up already, and the next connection may be in
            if (slot.isHeld()) {
                MoonBridge.stopConnection();
                MoonBridge.cleanupBridge();

                // Now a pending connection can be processed
                slot.release();
            }
        }
    }

    /** @throws IOException if the host's address can't be resolved, which aborts the connection */
    private InetAddress resolveServerAddress() throws IOException {
        // Try to find an address that works for this host
        InetAddress[] addrs = InetAddress.getAllByName(context.serverAddress.address());
        for (InetAddress addr : addrs) {
            try (Socket s = new Socket()) {
                s.setSoLinger(true, 0);
                s.connect(new InetSocketAddress(addr, context.serverAddress.port()), 1000);
                return addr;
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        // If we made it here, we didn't manage to find a working address. If DNS returned any
        // address, we'll use the first available address and hope for the best.
        if (addrs.length > 0) {
            return addrs[0];
        }
        else {
            throw new IOException("No addresses found for "+context.serverAddress);
        }
    }

    /**
     * @return whether this connection should be treated as local or remote, which the host uses to
     *         pick its own defaults. Determined from the resolved address rather than trusted from
     *         configuration, since a host saved by hostname can be either.
     */
    private int detectServerConnectionType() {
        ConnectivityManager connMgr = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network activeNetwork = connMgr.getActiveNetwork();
        if (activeNetwork != null) {
            NetworkCapabilities netCaps = connMgr.getNetworkCapabilities(activeNetwork);
            if (netCaps != null) {
                if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                        !netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    // VPNs are treated as remote connections
                    return StreamConfiguration.STREAM_CFG_REMOTE;
                }
                else if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    // Cellular is always treated as remote to avoid any possible
                    // issues with 464XLAT or similar technologies.
                    return StreamConfiguration.STREAM_CFG_REMOTE;
                }
            }

            // Check if the server address is on-link
            LinkProperties linkProperties = connMgr.getLinkProperties(activeNetwork);
            if (linkProperties != null) {
                InetAddress serverAddress;
                try {
                    serverAddress = resolveServerAddress();
                } catch (IOException e) {
                    e.printStackTrace();

                    // We can't decide without being able to resolve the server address
                    return StreamConfiguration.STREAM_CFG_AUTO;
                }

                // If the address is in the NAT64 prefix, always treat it as remote
                IpPrefix nat64Prefix = linkProperties.getNat64Prefix();
                if (nat64Prefix != null && nat64Prefix.contains(serverAddress)) {
                    return StreamConfiguration.STREAM_CFG_REMOTE;
                }

                for (RouteInfo route : linkProperties.getRoutes()) {
                    // Skip non-unicast routes (which are all we get prior to Android 13)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && route.getType() != RouteInfo.RTN_UNICAST) {
                        continue;
                    }

                    // Find the first route that matches this address
                    if (route.matches(serverAddress)) {
                        // If there's no gateway, this is an on-link destination
                        // We want to use hasGateway() because getGateway() doesn't adhere
                        // to documented behavior of returning null for on-link addresses.
                        if (!route.hasGateway()) {
                            return StreamConfiguration.STREAM_CFG_LOCAL;
                        }

                        // We _should_ stop after the first matching route, but for some reason
                        // Android doesn't always report IPv6 routes in descending order of
                        // specificity and metric. To handle that case, we enumerate all matching
                        // routes, assuming that an on-link route will always be preferred.
                    }
                }
            }
        }

        // If we can't determine the connection type, let moonlight-common-c decide.
        return StreamConfiguration.STREAM_CFG_AUTO;
    }
    
    /**
     * Launches or resumes the requested app on the host and negotiates the session.
     *
     * <p>Resume and launch are distinct host operations: if the requested app is already running
     * it is resumed, a different running app has to be quit first, and only then can a new one be
     * launched.
     *
     * <p>Each failure is classed for {@link LaunchRetry}: definitive where the host gave a
     * specific reason, retryable where it only said no, which a host still starting up can do.
     *
     * @return null if the app is running and the stream may begin, else why not
     */
    private LaunchRetry.Failure startApp() throws XmlPullParserException, IOException
    {
        // First, so that what the host runs by then decides between launch and resume
        waitForPendingLaunch();
        if (slot.isStopped()) {
            return LaunchRetry.Failure.definitive(null);
        }

        NvHTTP h = new NvHTTP(context.serverAddress, context.httpsPort, uniqueId, context.serverCert, cryptoProvider);

        // The connection type probe resolves the host and opens a throwaway TCP connection to each
        // address it gets, with a one-second timeout apiece, so it can cost a second or more per dead
        // address on a host saved by name. Nothing it needs comes from the host's answers, so it runs
        // during the HTTPS round trip below and is joined where its result is first used. If this
        // attempt ends before that, the probe just finishes on its own.
        Thread connectionTypeProbe = null;
        final int[] probedConnectionType = new int[1];
        if (context.streamConfig.getRemote() == StreamConfiguration.STREAM_CFG_AUTO) {
            connectionTypeProbe = new Thread(() -> probedConnectionType[0] = detectServerConnectionType(),
                    "ConnectionTypeProbe");
            connectionTypeProbe.start();
        }

        String serverInfo = h.getServerInfo(true);
        
        context.serverAppVersion = h.getServerVersion(serverInfo);
        if (context.serverAppVersion == null) {
            return LaunchRetry.Failure.definitive("Server version malformed");
        }

        // May be missing on some hosts
        context.serverGfeVersion = h.getGfeVersion(serverInfo);
                
        if (h.getPairState(serverInfo) != PairingManager.PairState.PAIRED) {
            return LaunchRetry.Failure.definitive("Device not paired with computer");
        }

        context.serverCodecModeSupport = (int)h.getServerCodecModeSupport(serverInfo);

        context.negotiatedHdr = (context.streamConfig.getSupportedVideoFormats() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0;
        if ((context.serverCodecModeSupport & 0x20200) == 0 && context.negotiatedHdr) {
            context.connListener.displayTransientMessage("Your PC GPU does not support streaming HDR. The stream will be SDR.");
            context.negotiatedHdr = false;
        }
        
        //
        // Decide on negotiated stream parameters now
        //
        
        // Check for a supported stream resolution
        if ((context.streamConfig.getWidth() > 4096 || context.streamConfig.getHeight() > 4096) &&
                (context.streamConfig.getSupportedVideoFormats() & ~MoonBridge.VIDEO_FORMAT_MASK_H264) == 0) {
            return LaunchRetry.Failure.definitive("Your streaming device must support HEVC or AV1 to stream at resolutions above 4K.");
        }
        else {
            // Take what the client wanted
            context.negotiatedWidth = context.streamConfig.getWidth();
            context.negotiatedHeight = context.streamConfig.getHeight();
        }

        // We will perform some connection type detection if the caller asked for it
        if (connectionTypeProbe != null) {
            try {
                connectionTypeProbe.join();
            } catch (InterruptedException e) {
                // Nobody interrupts this thread
                throw new InterruptedIOException();
            }
            context.negotiatedRemoteStreaming = probedConnectionType[0];
            context.negotiatedPacketSize =
                    context.negotiatedRemoteStreaming == StreamConfiguration.STREAM_CFG_REMOTE ?
                            1024 : context.streamConfig.getMaxPacketSize();
        }
        else {
            context.negotiatedRemoteStreaming = context.streamConfig.getRemote();
            context.negotiatedPacketSize = context.streamConfig.getMaxPacketSize();
        }
        
        //
        // Video stream format will be decided during the RTSP handshake
        //
        
        NvApp app = context.streamConfig.getApp();
        
        // If the client did not provide an exact app ID, do a lookup with the applist
        if (!context.streamConfig.getApp().isInitialized()) {
            LimeLog.info("Using deprecated app lookup method - Please specify an app ID in your StreamConfiguration instead");
            app = h.getAppByName(context.streamConfig.getApp().getAppName());
            if (app == null) {
                return LaunchRetry.Failure.definitive("The app " + context.streamConfig.getApp().getAppName() + " is not in the host's app list");
            }
        }
        
        // If there's a game running, resume it
        if (h.getCurrentGame(serverInfo) != 0) {
            try {
                if (h.getCurrentGame(serverInfo) == app.getAppId()) {
                    if (!launchApp(h, "resume", app.getAppId())) {
                        return LaunchRetry.Failure.retryable("Failed to resume existing session");
                    }
                } else {
                    return quitAndLaunch(h, context);
                }
            } catch (HostHttpResponseException e) {
                if (e.getErrorCode() == 470) {
                    // This is the error you get when you try to resume a session that's not yours.
                    // Because this is fairly common, we'll display a more detailed message.
                    return LaunchRetry.Failure.definitive("This session wasn't started by this device," +
                            " so it cannot be resumed. End streaming on the original " +
                            "device or the PC itself and try again. (Error code: "+e.getErrorCode()+")");
                }
                else if (e.getErrorCode() == 525) {
                    return LaunchRetry.Failure.definitive("The application is minimized. Resume it on the PC manually or " +
                            "quit the session and start streaming again.");
                } else {
                    throw e;
                }
            }
            
            LimeLog.info("Resumed existing game session");
            return null;
        }
        else {
            return launchNotRunningApp(h, context);
        }
    }

    /** Waits until the host is ready for a launch. See {@link PendingLaunch}. */
    private void waitForPendingLaunch() throws InterruptedIOException {
        long wait = pendingLaunch.remainingMs(context.serverCert, SystemClock.elapsedRealtime());
        if (wait == 0) {
            return;
        }

        LimeLog.info("Waiting " + wait + " ms for the host to drop the launch before this one");
        context.connListener.stageRetrying(context.streamConfig.getApp().getAppName());
        try {
            slot.sleep(wait);
        } catch (InterruptedException e) {
            // Nobody interrupts this thread
            throw new InterruptedIOException();
        }
    }

    /** Quits whatever the host is running, then launches the requested app in its place. */
    private LaunchRetry.Failure quitAndLaunch(NvHTTP h, ConnectionContext context) throws IOException,
            XmlPullParserException {
        // Of all requests, not this one once the user has left: it would close a game for nothing
        if (slot.isStopped()) {
            return LaunchRetry.Failure.definitive(null);
        }

        try {
            if (!h.quitApp()) {
                return LaunchRetry.Failure.retryable("Failed to quit previous session! You must quit it manually");
            } 
        } catch (HostHttpResponseException e) {
            if (e.getErrorCode() == 599) {
                return LaunchRetry.Failure.definitive("This session wasn't started by this device," +
                        " so it cannot be quit. End streaming on the original " +
                        "device or the PC itself. (Error code: "+e.getErrorCode()+")");
            }
            else {
                throw e;
            }
        }

        return launchNotRunningApp(h, context);
    }
    
    /**
     * Sends the launch or resume, unless we have been stopped.
     *
     * @return true if the host accepted it
     */
    private boolean launchApp(NvHTTP h, String verb, int appId) throws IOException, XmlPullParserException {
        if (slot.isStopped() || !h.launchApp(context, verb, appId, context.negotiatedHdr)) {
            return false;
        }

        pendingLaunch.onAccepted(context.serverCert, SystemClock.elapsedRealtime());
        return true;
    }

    /** Launches an app on a host that currently has nothing running. */
    private LaunchRetry.Failure launchNotRunningApp(NvHTTP h, ConnectionContext context)
            throws IOException, XmlPullParserException {
        // Launch the app since it's not running
        if (!launchApp(h, "launch", context.streamConfig.getApp().getAppId())) {
            return LaunchRetry.Failure.retryable("Failed to launch application");
        }
        
        LimeLog.info("Launched new game session");
        
        return null;
    }

    /**
     * One launch attempt for {@link LaunchRetry}, with the exceptions classed as failures.
     *
     * <p>An HTTP error carries the host's own code and is not retried, as before. Any other IO or
     * parse error is: it is what a host that is reachable but not yet serving looks like, and it
     * implicates the HTTP ports, which the failure dialog then names. The exception is a request to
     * launch or quit that got no answer. The host may still be working on it, and another one would
     * come on top of that.
     */
    private LaunchRetry.Failure attemptLaunch() {
        try {
            return startApp();
        } catch (HostHttpResponseException e) {
            e.printStackTrace();
            return new LaunchRetry.Failure(e.getMessage(), 0, e.getErrorCode(), false);
        } catch (HostNoAnswerException e) {
            return LaunchRetry.Failure.definitive(e.getMessage());
        } catch (XmlPullParserException | IOException e) {
            e.printStackTrace();
            return new LaunchRetry.Failure(e.getMessage(),
                    MoonBridge.ML_PORT_FLAG_TCP_47984 | MoonBridge.ML_PORT_FLAG_TCP_47989, 0, true);
        }
    }

    /**
     * Starts the connection on a background thread, reporting progress through the listener.
     *
     * <p>Returns immediately; success or failure arrives as
     * {@link NvConnectionListener#connectionStarted()} or a stage failure.
     */
    public void start(AudioRenderer audioRenderer, VideoDecoderRenderer videoDecoderRenderer, NvConnectionListener connectionListener)
    {
        new Thread(() -> {
            context.connListener = connectionListener;
            context.videoCapabilities = videoDecoderRenderer.getCapabilities();

            if (launch()) {
                connect(audioRenderer, videoDecoderRenderer);
            }
        }).start();
    }

    /** @return true if the app is running. If false, the listener knows, unless we were stopped. */
    private boolean launch() {
        String appName = context.streamConfig.getApp().getAppName();

        context.connListener.stageStarting(appName);

        // Retried while the host may still be starting; see LaunchRetry. Every way out
        // of the loop but success and teardown ends in exactly one stageFailed().
        boolean launched = LaunchRetry.run(this::attemptLaunch,
                new LaunchRetry.Reporter() {
                    @Override
                    public void retrying(LaunchRetry.Failure failure, int attempt) {
                        LimeLog.warning("Launch attempt " + attempt + " of " + LaunchRetry.ATTEMPTS
                                + " failed, retrying: " + failure.message());
                        context.connListener.stageRetrying(appName);
                    }

                    @Override
                    public void failed(LaunchRetry.Failure failure, int attempt) {
                        LimeLog.severe("Launch failed on attempt " + attempt + " of " + LaunchRetry.ATTEMPTS
                                + (failure.retryable() ? "" : " (not retryable)") + ": " + failure.message());
                        if (failure.message() != null) {
                            context.connListener.displayMessage(failure.message());
                        }
                        context.connListener.stageFailed(appName, failure.portFlags(), failure.errorCode());
                    }
                },
                slot::sleep, slot::isStopped);
        if (launched) {
            context.connListener.stageComplete(appName);
        }
        else if (slot.isStopped()) {
            LimeLog.info("Stopped while launching");
        }
        return launched;
    }

    /** Has moonlight-core connect to the app that {@link #launch} started. */
    private void connect(AudioRenderer audioRenderer, VideoDecoderRenderer videoDecoderRenderer) {
        // moonlight-common-c starts all its threads from LiStartConnection() on this one: VideoRecv,
        // VideoDec without direct submit, AudioRecv, AudioDec, the control receiver and the input
        // sender. A new pthread inherits its creator's nice value, and PltCreateThread() sets none, so
        // this one call gives all of them their priority. At the default they ran eight levels below
        // the renderer thread that presents what they deliver (THREAD_PRIORITY_URGENT_DISPLAY), so a
        // busy frame could hold up the thread receiving the next one. Java threads are not affected:
        // ART sets their nice value itself.
        //
        // DISPLAY (-4) and not URGENT_DISPLAY (-8): with direct submit the receive thread also
        // decrypts, runs FEC and queues into the codec, and at -8 it could starve the codec's own
        // threads on a four-core box. HARDWARE_TESTING.md section 46 has the checks.
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);

        // Only one connection can be going at once
        try {
            if (!slot.acquire()) {
                LimeLog.info("Stopped before connecting");
                return;
            }
        } catch (InterruptedException e) {
            // Nobody interrupts this thread
            context.connListener.stageFailed(context.streamConfig.getApp().getAppName(), 0, 0);
            return;
        }

        ByteBuffer ib = ByteBuffer.allocate(16);
        ib.putInt(context.riKeyId);

        // Moonlight-core is not thread-safe with respect to connection start and stop, so
        // we must not invoke that functionality in parallel.
        synchronized (MoonBridge.class) {
            if (slot.isStopped()) {
                // stop() saw that we hold the slot, so it gives it back
                return;
            }

            MoonBridge.setupBridge(videoDecoderRenderer, audioRenderer, context.connListener, this::onStageStarting);
            int ret = MoonBridge.startConnection(context.serverAddress.address(),
                    context.serverAppVersion, context.serverGfeVersion, context.rtspSessionUrl,
                    context.serverCodecModeSupport,
                    context.negotiatedWidth, context.negotiatedHeight,
                    context.streamConfig.getRefreshRate(), context.streamConfig.getBitrate(),
                    context.negotiatedPacketSize, context.negotiatedRemoteStreaming,
                    context.streamConfig.getAudioConfiguration().toInt(),
                    context.streamConfig.getSupportedVideoFormats(),
                    context.streamConfig.getClientRefreshRateX100(),
                    context.riKey.getEncoded(), ib.array(),
                    context.videoCapabilities,
                    context.streamConfig.getColorSpace(),
                    context.streamConfig.getColorRange(),
                    context.streamConfig.getEncryptionFlags());
            if (ret != 0) {
                // LiStartConnection() failed and has undone what it did, so there is nothing left
                // for stop() to do
                MoonBridge.cleanupBridge();
                slot.release();

                // It reports the stage that failed, but not a refusal to begin with the first, such as
                // for a host version it does not support
                if (!stageStarted) {
                    context.connListener.stageFailed(context.streamConfig.getApp().getAppName(), 0, ret);
                }
            }
        }
    }

    /** Runs before each of moonlight-core's stages, inside {@code startConnection()}. */
    private void onStageStarting(int stage) {
        stageStarted = true;

        if (stage == MoonBridge.STAGE_VIDEO_STREAM_START) {
            // The stage before this one brought the control connection up
            pendingLaunch.onConnected();
        }

        // LiStartConnection() clears the interrupt when it begins. One from a stop() just before that
        // is lost, and the user would wait for the whole start to end.
        if (slot.isStopped()) {
            MoonBridge.interruptConnection();
        }
    }
    
    /** Sends relative mouse movement in host pixels. */
    public void sendMouseMove(final short deltaX, final short deltaY)
    {
        if (!isMonkey) {
            MoonBridge.sendMouseMove(deltaX, deltaY);
        }
    }

    /**
     * Sends an absolute cursor position.
     *
     * @param referenceWidth  width of the coordinate space x is expressed in, so the host can
     *                        rescale to its own resolution
     * @param referenceHeight height of that coordinate space
     */
    public void sendMousePosition(short x, short y, short referenceWidth, short referenceHeight)
    {
        if (!isMonkey) {
            MoonBridge.sendMousePosition(x, y, referenceWidth, referenceHeight);
        }
    }

    /** Sends relative movement as an absolute position, for hosts that handle relative input poorly. */
    public void sendMouseMoveAsMousePosition(short deltaX, short deltaY, short referenceWidth, short referenceHeight)
    {
        if (!isMonkey) {
            MoonBridge.sendMouseMoveAsMousePosition(deltaX, deltaY, referenceWidth, referenceHeight);
        }
    }

    /** @param mouseButton a {@code MouseButtonPacket.BUTTON_*} constant */
    public void sendMouseButtonDown(final byte mouseButton)
    {
        if (!isMonkey) {
            MoonBridge.sendMouseButton(MouseButtonPacket.PRESS_EVENT, mouseButton);
        }
    }
    
    /** @param mouseButton a {@code MouseButtonPacket.BUTTON_*} constant */
    public void sendMouseButtonUp(final byte mouseButton)
    {
        if (!isMonkey) {
            MoonBridge.sendMouseButton(MouseButtonPacket.RELEASE_EVENT, mouseButton);
        }
    }
    
    /** Sends one controller's complete state. State is absolute, not incremental. */
    public void sendControllerInput(final short controllerNumber,
            final short activeGamepadMask, final int buttonFlags,
            final byte leftTrigger, final byte rightTrigger,
            final short leftStickX, final short leftStickY,
            final short rightStickX, final short rightStickY)
    {
        if (!isMonkey) {
            MoonBridge.sendMultiControllerInput(controllerNumber, activeGamepadMask, buttonFlags,
                    leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY);
        }
    }

    /**
     * @param keyMap       wire keycode from {@code KeyboardTranslator}, prefix already applied
     * @param keyDirection {@code KeyboardPacket.KEY_DOWN} or {@code KEY_UP}
     * @param modifier     modifier bitfield in effect for this keystroke
     */
    public void sendKeyboardInput(final short keyMap, final byte keyDirection, final byte modifier, final byte flags) {
        if (!isMonkey) {
            MoonBridge.sendKeyboardInput(keyMap, keyDirection, modifier, flags);
        }
    }
    
    /** Sends vertical scrolling in whole wheel clicks. */
    public void sendMouseScroll(final byte scrollClicks) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResScroll((short)(scrollClicks * 120)); // WHEEL_DELTA
        }
    }

    /** Sends horizontal scrolling in whole wheel clicks. */
    public void sendMouseHScroll(final byte scrollClicks) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResHScroll((short)(scrollClicks * 120)); // WHEEL_DELTA
        }
    }

    /** Sends vertical scrolling at sub-click resolution, for smooth touch scrolling. */
    public void sendMouseHighResScroll(final short scrollAmount) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResScroll(scrollAmount);
        }
    }

    /** Sends horizontal scrolling at sub-click resolution. */
    public void sendMouseHighResHScroll(final short scrollAmount) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResHScroll(scrollAmount);
        }
    }

    public int sendControllerArrivalEvent(byte controllerNumber, short activeGamepadMask, byte type,
                                          int supportedButtonFlags, short capabilities) {
        return MoonBridge.sendControllerArrivalEvent(controllerNumber, activeGamepadMask, type, supportedButtonFlags, capabilities);
    }

    public int sendControllerTouchEvent(byte controllerNumber, byte eventType, int pointerId,
                                        float x, float y, float pressure) {
        if (!isMonkey) {
            return MoonBridge.sendControllerTouchEvent(controllerNumber, eventType, pointerId, x, y, pressure);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendControllerMotionEvent(byte controllerNumber, byte motionType,
                                         float x, float y, float z) {
        if (!isMonkey) {
            return MoonBridge.sendControllerMotionEvent(controllerNumber, motionType, x, y, z);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    /** Reports a controller's battery state, so the host can display it. */
    public void sendControllerBatteryEvent(byte controllerNumber, byte batteryState, byte batteryPercentage) {
        MoonBridge.sendControllerBatteryEvent(controllerNumber, batteryState, batteryPercentage);
    }

    /**
     * Sends text directly, bypassing keycodes entirely.
     *
     * <p>The fallback for soft keyboard characters that have no key on a US QWERTY layout - CJK,
     * emoji, anything needing a dead key. Everything else goes out as keystrokes instead, because
     * the host injects this as Unicode character input and a game reading DirectInput or Raw Input
     * never sees it. See {@link com.limelight.utils.TextKeyPlanner}.
     */
    public void sendUtf8Text(final String text) {
        if (!isMonkey) {
            MoonBridge.sendUtf8Text(text.getBytes(StandardCharsets.UTF_8));
        }
    }

}
