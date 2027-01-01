package com.limelight.nvstream.http;

import android.os.Build;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.LinkedList;
import java.util.ListIterator;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Stack;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.nvstream.ConnectionContext;
import com.limelight.nvstream.http.PairingManager.PairState;
import com.limelight.nvstream.jni.MoonBridge;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;


/**
 * HTTPS client for the host's control API: server info, app lists, launching, resuming and
 * quitting.
 *
 * <p>Two channels exist. Plain HTTP serves only the unauthenticated server info used before
 * pairing; everything else goes over HTTPS authenticated with this client's certificate, pinned to
 * the host's own certificate learned at pairing time. Pinning rather than trusting the system
 * store is the point — hosts use self-signed certificates, and the pairing exchange is what
 * establishes trust.
 *
 * <p>Responses are XML with the error status inside the body, so every call goes through
 * {@code verifyResponseStatus} rather than relying on HTTP status codes.
 */
public class NvHTTP {
    private String uniqueId;
    private PairingManager pm;

    private static final int DEFAULT_HTTPS_PORT = 47984;
    public static final int DEFAULT_HTTP_PORT = 47989;
    public static final int SHORT_CONNECTION_TIMEOUT = 3000;
    public static final int LONG_CONNECTION_TIMEOUT = 5000;
    public static final int READ_TIMEOUT = 7000;
    /**
     * For launch, resume and quit. The host answers those when it is done, which includes running the
     * user's own commands before or after an app, so this only has to be shorter than forever.
     */
    public static final int ACTION_READ_TIMEOUT = 120_000;

    // Print URL and content to logcat on debug builds
    private static boolean verbose = BuildConfig.DEBUG;

    private HttpUrl baseUrlHttp;

    private int httpsPort;
    
    private OkHttpClient httpClientLongConnectTimeout;
    private OkHttpClient httpClientLongConnectNoReadTimeout;
    private OkHttpClient httpClientAction;
    private OkHttpClient httpClientShortConnectTimeout;

    private X509TrustManager defaultTrustManager;
    private X509TrustManager trustManager;
    private X509KeyManager keyManager;
    private X509Certificate serverCert;

    void setServerCert(X509Certificate serverCert) {
        this.serverCert = serverCert;
    }

    private static X509TrustManager getDefaultTrustManager() {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);

            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    return x509;
                }
            }
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        } catch (KeyStoreException e) {
            throw new RuntimeException(e);
        }

        throw new IllegalStateException("No X509 trust manager found");
    }

    private void initializeHttpState(final LimelightCryptoProvider cryptoProvider) {
        keyManager = new X509KeyManager() {
            public String chooseClientAlias(String[] keyTypes,
                    Principal[] issuers, Socket socket) { return "Limelight-RSA"; }
            public String chooseServerAlias(String keyType, Principal[] issuers,
                    Socket socket) { return null; }
            public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[] {cryptoProvider.getClientCertificate()};
            }
            public String[] getClientAliases(String keyType, Principal[] issuers) { return null; }
            public PrivateKey getPrivateKey(String alias) {
                return cryptoProvider.getClientPrivateKey();
            }
            public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
        };

        defaultTrustManager = getDefaultTrustManager();
        trustManager = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
            public void checkClientTrusted(X509Certificate[] certs, String authType) {
                throw new IllegalStateException("Should never be called");
            }
            public void checkServerTrusted(X509Certificate[] certs, String authType) throws CertificateException {
                try {
                    // Try the default trust manager first to allow pairing with certificates
                    // that chain up to a trusted root CA. This will raise CertificateException
                    // if the certificate is not trusted (expected for GFE's self-signed certs).
                    defaultTrustManager.checkServerTrusted(certs, authType);
                } catch (CertificateException e) {
                    // Check the server certificate if we've paired to this host
                    if (certs.length == 1 && NvHTTP.this.serverCert != null) {
                        if (!certs[0].equals(NvHTTP.this.serverCert)) {
                            throw new CertificateException("Certificate mismatch");
                        }
                    }
                    else {
                        // The cert chain doesn't look like a self-signed cert or we don't have
                        // a certificate pinned, so re-throw the original validation error.
                        throw e;
                    }
                }
            }
        };

        HostnameVerifier hv = new HostnameVerifier() {
            public boolean verify(String hostname, SSLSession session) {
                try {
                    Certificate[] certificates = session.getPeerCertificates();
                    if (certificates.length == 1 && certificates[0].equals(NvHTTP.this.serverCert)) {
                        // Allow any hostname if it's our pinned cert
                        return true;
                    }
                } catch (SSLPeerUnverifiedException e) {
                    e.printStackTrace();
                }

                // Fall back to default HostnameVerifier for validating CA-issued certs
                return HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session);
            }
        };

        httpClientLongConnectTimeout = new OkHttpClient.Builder()
                // No connection is kept for the next request. OkHttp quietly repeats a request that
                // fails on a kept one, and a launch must not be sent twice. Polling would gain nothing
                // from it either, since every poll makes a new NvHTTP.
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .hostnameVerifier(hv)
                .readTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
                .connectTimeout(LONG_CONNECTION_TIMEOUT, TimeUnit.MILLISECONDS)
                .proxy(Proxy.NO_PROXY)
                // Hosts never redirect. Over plain HTTP, anyone on the network could answer with
                // one and point this client at another server.
                .followRedirects(false)
                .build();

        httpClientShortConnectTimeout = httpClientLongConnectTimeout.newBuilder()
                .connectTimeout(SHORT_CONNECTION_TIMEOUT, TimeUnit.MILLISECONDS)
                .build();

        httpClientLongConnectNoReadTimeout = httpClientLongConnectTimeout.newBuilder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build();

        httpClientAction = httpClientLongConnectTimeout.newBuilder()
                .readTimeout(ACTION_READ_TIMEOUT, TimeUnit.MILLISECONDS)
                .build();
    }

    /**
     * @param likelyOnline the host is expected to respond, which selects longer timeouts. Polling a
     *                     host that is probably offline uses short ones instead, so the grid isn't
     *                     held up waiting on machines that are switched off.
     */
    public HttpUrl getHttpsUrl(boolean likelyOnline) throws IOException {
        if (httpsPort == 0) {
            // Fetch the HTTPS port if we don't have it already
            httpsPort = getHttpsPort(openHttpConnectionToString(likelyOnline ? httpClientLongConnectTimeout : httpClientShortConnectTimeout,
                    baseUrlHttp, "serverinfo"));
        }

        return new HttpUrl.Builder().scheme("https").host(baseUrlHttp.host()).port(httpsPort).build();
    }
    
    /**
     * @param serverCert     the host's certificate learned at pairing, pinned for this connection,
     *                       or null for a host we have not paired with yet
     * @param cryptoProvider supplies this client's own certificate and key
     */
    public NvHTTP(ComputerDetails.AddressTuple address, int httpsPort, String uniqueId, X509Certificate serverCert, LimelightCryptoProvider cryptoProvider) throws IOException {
        // Whether this is a per-install ID or the value shared by all Moonlight clients is
        // IdentityManager's decision, not ours - see the preference it reads. This class used to
        // overwrite the parameter with the shared value unconditionally, which made the argument
        // a lie and left the caller no way to choose.
        this.uniqueId = uniqueId;

        this.serverCert = serverCert;

        initializeHttpState(cryptoProvider);

        this.httpsPort = httpsPort;

        try {
            // If this is an IPv4-mapped IPv6 address, OkHTTP will choke on it if it's
            // in IPv6 form, because InetAddress.getByName() will return an Inet4Address
            // for what OkHTTP thinks is an IPv6 address. Normalize it into IPv4 form
            // to avoid triggering this bug.
            String addressString = address.address();
            if (addressString.contains(":") && addressString.contains(".")) {
                InetAddress addr = InetAddress.getByName(addressString);
                if (addr instanceof Inet4Address v4) {
                    addressString = v4.getHostAddress();
                }
            }

            this.baseUrlHttp = new HttpUrl.Builder()
                    .scheme("http")
                    .host(addressString)
                    .port(address.port())
                    .build();
        } catch (IllegalArgumentException e) {
            // Encapsulate IllegalArgumentException into IOException for callers to handle more easily
            throw new IOException(e);
        }

        try {
            this.pm = new PairingManager(this, cryptoProvider);
        } catch (UncheckedIOException e) {
            // Our own certificate cannot be read. Every request needs it, so none can work now.
            throw e.getCause();
        }
    }

    /**
     * Pulls one tag's text out of an XML response.
     *
     * @param throwIfMissing fail rather than return null when the tag is absent, for fields whose
     *                       absence means the response is unusable
     */
    static String getXmlString(Reader r, String tagname, boolean throwIfMissing) throws XmlPullParserException, IOException {
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XmlPullParser xpp = factory.newPullParser();

        xpp.setInput(r);
        int eventType = xpp.getEventType();
        Stack<String> currentTag = new Stack<String>();
        
        while (eventType != XmlPullParser.END_DOCUMENT) {
            switch (eventType) {
            case (XmlPullParser.START_TAG):
                if (xpp.getName().equals("root")) {
                    verifyResponseStatus(xpp);
                }
                currentTag.push(xpp.getName());
                break;
            case (XmlPullParser.END_TAG):
                currentTag.pop();
                break;
            case (XmlPullParser.TEXT):
                // Text before the first tag has no tag to belong to; peek() on the empty stack
                // would throw EmptyStackException, which no caller handles. Same hazard, and the
                // same guard, as the app list parser below.
                if (!currentTag.isEmpty() && currentTag.peek().equals(tagname)) {
                    return xpp.getText();
                }
                break;
            }
            eventType = xpp.next();
        }

        if (throwIfMissing) {
            // We throw an XmlPullParserException here for ease of handling in all the various callers.
            // We could also throw an IOException, but some callers expect those in cases where the
            // host may not be reachable. We want to distinguish unreachable hosts vs. hosts that
            // are returning garbage XML to us, so we use XmlPullParserException instead.
            throw new XmlPullParserException("Missing mandatory field in host response: "+tagname);
        }

        return null;
    }

    static String getXmlString(String str, String tagname, boolean throwIfMissing) throws XmlPullParserException, IOException {
        return getXmlString(new StringReader(str), tagname, throwIfMissing);
    }

    /**
     * Reads a mandatory numeric host field, failing as a malformed response does.
     *
     * <p>A bare NumberFormatException is unchecked and escapes the XmlPullParserException handling
     * every caller already has for garbage XML, so a non-numeric field crashed instead of failing
     * the poll. HostXmlNumbers parses without throwing, and the exception is raised here.
     */
    private static int getXmlInt(String str, String tagname) throws XmlPullParserException, IOException {
        String value = getXmlString(str, tagname, true);
        OptionalInt parsed = HostXmlNumbers.parseInt(value);
        if (parsed.isEmpty()) {
            throw new XmlPullParserException("Malformed "+tagname+" in host response: "+value);
        }
        return parsed.getAsInt();
    }
    
    /**
     * @throws HostHttpResponseException if the response body carries a host-side error status
     * @throws XmlPullParserException if the status code is missing or not a number
     */
    private static void verifyResponseStatus(XmlPullParser xpp) throws HostHttpResponseException, XmlPullParserException {
        // HostXmlNumbers maps GFE's 0xFFFFFFFF to -1. A <root> with no status_code used to give
        // parseLong(null), whose unchecked exception went past every IOException and
        // XmlPullParserException handler and crashed the poller, so anything on the LAN answering
        // on the host's port could take the app down.
        String statusCodeStr = xpp.getAttributeValue(XmlPullParser.NO_NAMESPACE, "status_code");
        OptionalInt parsedStatusCode = HostXmlNumbers.parseStatusCode(statusCodeStr);
        if (parsedStatusCode.isEmpty()) {
            throw new XmlPullParserException("Malformed status_code in host response: "+statusCodeStr);
        }
        int statusCode = parsedStatusCode.getAsInt();
        if (statusCode != 200) {
            String statusMsg = xpp.getAttributeValue(XmlPullParser.NO_NAMESPACE, "status_message");
            if (statusCode == -1 && "Invalid".equals(statusMsg)) {
                // Special case handling an audio capture error which GFE doesn't
                // provide any useful status message for.
                statusCode = 418;
                statusMsg = "Missing audio capture device. Reinstall GeForce Experience.";
            }
            throw new HostHttpResponseException(statusCode, statusMsg);
        }
    }
    
    /**
     * Fetches the host's server info, the response every other operation depends on: version,
     * pairing state, current app, and supported display modes.
     *
     * <p>Tried over HTTPS first and falls back to HTTP, since an unpaired host will reject the
     * client certificate but still answer the unauthenticated query.
     */
    public String getServerInfo(boolean likelyOnline) throws IOException, XmlPullParserException {
        String resp;

        // If we believe the PC is online, give it a little extra time to respond
        OkHttpClient client = likelyOnline ? httpClientLongConnectTimeout : httpClientShortConnectTimeout;
        
        //
        // TODO: Shield Hub uses HTTP for this and is able to get an accurate PairStatus with HTTP.
        // For some reason, we always see PairStatus is 0 over HTTP and only 1 over HTTPS. It looks
        // like there are extra request headers required to make this stuff work over HTTP.
        //

        // When we have a pinned cert, use HTTPS to fetch serverinfo and fall back on cert mismatch
        if (serverCert != null) {
            try {
                try {
                    resp = openHttpConnectionToString(client, getHttpsUrl(likelyOnline), "serverinfo");
                } catch (SSLHandshakeException e) {
                    // Detect if we failed due to a server cert mismatch
                    if (e.getCause() instanceof CertificateException) {
                        // Jump to the GfeHttpResponseException exception handler to retry
                        // over HTTP which will allow us to pair again to update the cert
                        throw new HostHttpResponseException(401, "Server certificate mismatch");
                    }
                    else {
                        throw e;
                    }
                }

                // This will throw an exception if the request came back with a failure status.
                // We want this because it will throw us into the HTTP case if the client is unpaired.
                getServerVersion(resp);
            }
            catch (HostHttpResponseException e) {
                if (e.getErrorCode() == 401) {
                    // Cert validation error - fall back to HTTP
                    return openHttpConnectionToString(client, baseUrlHttp, "serverinfo");
                }

                // If it's not a cert validation error, throw it
                throw e;
            }

            return resp;
        }
        else {
            // No pinned cert, so use HTTP
            return openHttpConnectionToString(client, baseUrlHttp, "serverinfo");
        }
    }

    private static ComputerDetails.AddressTuple makeTuple(String address, int port) {
        if (address == null) {
            return null;
        }

        return new ComputerDetails.AddressTuple(address, port);
    }

    /** Parses a server info response into a {@link ComputerDetails}. */
    public ComputerDetails getComputerDetails(String serverInfo) throws IOException, XmlPullParserException {
        ComputerDetails details = new ComputerDetails();

        details.name = getXmlString(serverInfo, "hostname", false);
        if (details.name == null || details.name.isEmpty()) {
            details.name = "UNKNOWN";
        }

        // UUID is mandatory to determine which machine is responding
        details.uuid = getXmlString(serverInfo, "uniqueid", true);

        details.httpsPort = getHttpsPort(serverInfo);

        // FIXME: Do we want to use the current port?
        details.localAddress = makeTuple(getXmlString(serverInfo, "LocalIP", false), baseUrlHttp.port());

        details.pairState = getPairState(serverInfo);
        details.runningGameId = getCurrentGame(serverInfo);

        // We could reach it so it's online
        details.state = ComputerDetails.State.ONLINE;

        return details;
    }
    
    /** Fetches and parses the host's details in one call. */
    public ComputerDetails getComputerDetails(boolean likelyOnline) throws IOException, XmlPullParserException {
        return getComputerDetails(getServerInfo(likelyOnline));
    }

    /**
     * Installs a trust manager that accepts the host's pinned self-signed certificate, which
     * Android's default one will not.
     *
     * <p>In a new TLS context for every request, and that must stay. A context remembers its sessions
     * and offers to resume them, and Sunshine cannot: it asks for a client certificate without setting
     * a session ID context, and OpenSSL then fails the handshake ("session id context uninitialized").
     * With a shared context the server info request would work and the launch after it would not.
     */
    private OkHttpClient performAndroidTlsHack(OkHttpClient client) {
        try {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(new KeyManager[] { keyManager }, new TrustManager[] { trustManager }, new SecureRandom());
            return client.newBuilder().sslSocketFactory(sc.getSocketFactory(), trustManager).build();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new RuntimeException(e);
        }
    }

    private HttpUrl getCompleteUrl(HttpUrl baseUrl, String path, String query) {
        return baseUrl.newBuilder()
                .addPathSegment(path)
                .query(query)
                .addQueryParameter("uniqueid", uniqueId)
                .addQueryParameter("uuid", UUID.randomUUID().toString())
                .build();
    }

    private ResponseBody openHttpConnection(OkHttpClient client, HttpUrl baseUrl, String path) throws IOException {
        return openHttpConnection(client, baseUrl, path, null);
    }

    // The normal read timeout is for queries the host can answer by itself. Launch, resume and quit
    // wait for programs on the host and get ACTION_READ_TIMEOUT. Only the first pairing query has none,
    // because it waits for the user to enter a PIN.
    private ResponseBody openHttpConnection(OkHttpClient client, HttpUrl baseUrl, String path, String query) throws IOException {
        HttpUrl completeUrl = getCompleteUrl(baseUrl, path, query);
        Request request = new Request.Builder().url(completeUrl).get().build();

        Response response;
        try {
            response = performAndroidTlsHack(client).newCall(request).execute();
        } catch (Exception e) {
            // OkHttp lets a bare InterruptedException escape its throws IOException contract, which
            // no caller here is able to catch. See HttpInterrupts for the mechanism. Catching
            // Exception is the only way to intercept it: javac rejects catch (InterruptedException)
            // where nothing in the try block declares throwing one.
            InterruptedIOException interrupted = HttpInterrupts.translate(e);
            if (interrupted != null) {
                // Once translated this is indistinguishable from an ordinary connect failure -
                // tryPollIp swallows it and reports the host offline - so without a line here the
                // interrupt leaves no trace at all. The thread name identifies the host ("Polling
                // thread for <name>", "Parallel Poll - <address> - <name>"), which is what separates
                // a routine stop-polling interrupt from one that fired where it should not have.
                //
                // Logged here rather than inside translate() so that method stays free of Android
                // types and can be tested. Being inside this branch also means it cannot fire for
                // the far more common IO failure, so a host that is simply offline does not spam
                // the log - a property the old placement had to assert in a test.
                LimeLog.info("Connect interrupted on \"" + Thread.currentThread().getName()
                        + "\"; reporting it as an IO failure");
                throw interrupted;
            }

            // Precise rethrow: as far as javac is concerned this block throws only IOException and
            // unchecked exceptions, so this stays within our throws clause.
            throw e;
        }

        ResponseBody body = response.body();
        
        if (response.isSuccessful()) {
            return body;
        }
        
        // Unsuccessful, so close the response body
        if (body != null) {
            body.close();
        }
        
        if (response.code() == 404) {
            throw new FileNotFoundException(completeUrl.toString());
        }
        else {
            throw new HostHttpResponseException(response.code(), response.message());
        }
    }

    private String openHttpConnectionToString(OkHttpClient client, HttpUrl baseUrl, String path) throws IOException {
        return openHttpConnectionToString(client, baseUrl, path, null);
    }

    private String openHttpConnectionToString(OkHttpClient client, HttpUrl baseUrl, String path, String query) throws IOException {
        try {
            ResponseBody resp = openHttpConnection(client, baseUrl, path, query);
            String respString = resp.string();
            resp.close();

            if (verbose && !path.equals("serverinfo")) {
                LimeLog.info(getCompleteUrl(baseUrl, path, query)+" -> "+respString);
            }

            return respString;
        } catch (IOException e) {
            if (verbose && !path.equals("serverinfo")) {
                LimeLog.warning(getCompleteUrl(baseUrl, path, query)+" -> "+e.getMessage());
                e.printStackTrace();
            }
            
            throw e;
        }
    }

    /**
     * Asks the host to launch, resume or quit.
     *
     * @throws HostNoAnswerException if it got the request and did not answer. OkHttp reports a
     *                               connection that never came up with the same exception as that, so
     *                               this has to watch how far the request gets.
     */
    private String requestAction(String path, String query) throws IOException {
        boolean[] sent = {false};
        OkHttpClient client = httpClientAction.newBuilder().eventListener(new EventListener() {
            @Override
            public void requestHeadersEnd(Call call, Request request) {
                sent[0] = true;
            }
        }).build();

        try {
            return openHttpConnectionToString(client, getHttpsUrl(true), path, query);
        } catch (SocketTimeoutException e) {
            throw sent[0] ? new HostNoAnswerException(e) : e;
        }
    }

    /** @return the host software's version string */
    public String getServerVersion(String serverInfo) throws XmlPullParserException, IOException {
        // appversion is present in all supported GFE versions
        return getXmlString(serverInfo, "appversion", true);
    }

    /** @return whether this client is paired with the host, which costs a server info round trip */
    public PairingManager.PairState getPairState() throws IOException, XmlPullParserException {
        return getPairState(getServerInfo(true));
    }

    /** @return whether this client is paired, from an already-fetched server info response */
    public PairingManager.PairState getPairState(String serverInfo) throws IOException, XmlPullParserException {
        // appversion is present in all supported GFE versions
        return NvHTTP.getXmlString(serverInfo, "PairStatus", true).equals("1") ?
                PairState.PAIRED : PairState.NOT_PAIRED;
    }
    
    
    // Possible meaning of bits
    // Bit 0: H.264 Baseline
    // Bit 1: H.264 High
    // ----
    // Bit 8: HEVC Main
    // Bit 9: HEVC Main10
    // Bit 10: HEVC Main10 4:4:4
    // Bit 11: ???
    /** @return bitmask of the codecs the host can encode, which constrains format negotiation */
    public long getServerCodecModeSupport(String serverInfo) throws XmlPullParserException, IOException {
        // ServerCodecModeSupport wasn't present on old GFE versions
        String str = getXmlString(serverInfo, "ServerCodecModeSupport", false);
        if (str == null) {
            return 0;
        }
        // A non-numeric value fails as bad XML would; see getXmlInt()
        OptionalLong parsed = HostXmlNumbers.parseLong(str);
        if (parsed.isEmpty()) {
            throw new XmlPullParserException("Malformed ServerCodecModeSupport in host response: "+str);
        }
        return parsed.getAsLong();
    }
    
    /** @return the GeForce Experience version, or empty on hosts that are not GFE */
    public String getGfeVersion(String serverInfo) throws XmlPullParserException, IOException {
        // ServerCodecModeSupport wasn't present on old GFE versions
        return getXmlString(serverInfo, "GfeVersion", false);
    }
    
    /** @return the app ID currently running on the host, or 0 if it is idle */
    public int getCurrentGame(String serverInfo) throws IOException, XmlPullParserException {
        // GFE 2.8 started keeping currentgame set to the last game played. As a result, it no longer
        // has the semantics that its name would indicate. To contain the effects of this change as much
        // as possible, we'll force the current game to zero if the server isn't in a streaming session.
        if (getXmlString(serverInfo, "state", true).endsWith("_SERVER_BUSY")) {
            return getXmlInt(serverInfo, "currentgame");
        }
        else {
            return 0;
        }
    }

    /** @return the HTTPS port the host advertises, or the default if it advertises none that is valid */
    public int getHttpsPort(String serverInfo) {
        try {
            String value = getXmlString(serverInfo, "HttpsPort", true);
            OptionalInt port = HostXmlNumbers.parsePort(value);
            if (port.isPresent()) {
                return port.getAsInt();
            }
            LimeLog.warning("Ignoring invalid HttpsPort in host response: "+value);
        } catch (XmlPullParserException | IOException e) {
            e.printStackTrace();
        }
        return DEFAULT_HTTPS_PORT;
    }


    /**
     * Get an app by ID
     * @param appId The ID of the app
     * @see #getAppByName(String) for alternative.
     * @return app details, or null if no app with that ID exists
     */
    public NvApp getAppById(int appId) throws IOException, XmlPullParserException {
        LinkedList<NvApp> appList = getAppList();
        for (NvApp appFromList : appList) {
            if (appFromList.getAppId() == appId) {
                return appFromList;
            }
        }
        return null;
    }

    /**
     * Get an app by name
     * NOTE: It is perfectly valid for multiple apps to have the same name,
     * this function will only return the first one it finds.
     * Consider using getAppById instead.
     * @param appName The name of the app
     * @see #getAppById(int) for alternative.
     * @return app details, or null if no app with that name exists
     */
    public NvApp getAppByName(String appName) throws IOException, XmlPullParserException {
        LinkedList<NvApp> appList = getAppList();
        for (NvApp appFromList : appList) {
            if (appFromList.getAppName().equalsIgnoreCase(appName)) {
                return appFromList;
            }
        }
        return null;
    }

    /** @return the pairing manager bound to this connection */
    public PairingManager getPairingManager() {
        return pm;
    }
    
    /** @return the apps parsed from an app list response */
    public static LinkedList<NvApp> getAppListByReader(Reader r) throws XmlPullParserException, IOException {
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XmlPullParser xpp = factory.newPullParser();

        xpp.setInput(r);
        int eventType = xpp.getEventType();
        LinkedList<NvApp> appList = new LinkedList<NvApp>();
        Stack<String> currentTag = new Stack<String>();
        boolean rootTerminated = false;

        while (eventType != XmlPullParser.END_DOCUMENT) {
            switch (eventType) {
            case (XmlPullParser.START_TAG):
                if (xpp.getName().equals("root")) {
                    verifyResponseStatus(xpp);
                }
                currentTag.push(xpp.getName());
                if (xpp.getName().equals("App")) {
                    appList.addLast(new NvApp());
                }
                break;
            case (XmlPullParser.END_TAG):
                currentTag.pop();
                if (xpp.getName().equals("root")) {
                    rootTerminated = true;
                }
                break;
            case (XmlPullParser.TEXT):
                // Text can legitimately appear outside any <App> - most obviously the whitespace
                // between elements in an indented document, which the parser reports as TEXT just
                // like real content. Skip it rather than assuming an app is already open:
                // getLast() on the empty list throws NoSuchElementException, which is neither of
                // the exceptions callers of this method handle, so it would reach them as a crash.
                //
                // This is not hypothetical for cached data either. AppView and ShortcutTrampoline
                // both re-parse rawAppList from disk, so one badly formatted response would keep
                // crashing on that host until the cache was cleared.
                if (appList.isEmpty() || currentTag.isEmpty()) {
                    break;
                }

                NvApp app = appList.getLast();
                if (currentTag.peek().equals("AppTitle")) {
                    app.setAppName(xpp.getText());
                } else if (currentTag.peek().equals("ID")) {
                    app.setAppId(xpp.getText());
                } else if (currentTag.peek().equals("IsHdrSupported")) {
                    app.setHdrSupported(xpp.getText().equals("1"));
                }
                break;
            }
            eventType = xpp.next();
        }
        
        // Throw a malformed XML exception if we've not seen the root tag ended
        if (!rootTerminated) {
            throw new XmlPullParserException("Malformed XML: Root tag was not terminated");
        }
        
        // Ensure that all apps in the list are initialized
        ListIterator<NvApp> i = appList.listIterator();
        while (i.hasNext()) {
            NvApp app = i.next();
            
            // Remove uninitialized apps
            if (!app.isInitialized()) {
                LimeLog.warning("GFE returned incomplete app: "+app.getAppId()+" "+app.getAppName());
                i.remove();
            }
        }
        
        return appList;
    }
    
    /** @return the raw app list XML, kept so it can be cached to disk verbatim */
    public String getAppListRaw() throws IOException {
        return openHttpConnectionToString(httpClientLongConnectTimeout, getHttpsUrl(true), "applist");
    }
    
    /** @return the host's app list. Slow enough that callers cache it and refresh in the background. */
    public LinkedList<NvApp> getAppList() throws HostHttpResponseException, IOException, XmlPullParserException {
        if (verbose) {
            // Use the raw function so the app list is printed
            return getAppListByReader(new StringReader(getAppListRaw()));
        }
        else {
            try (final ResponseBody resp = openHttpConnection(httpClientLongConnectTimeout, getHttpsUrl(true), "applist")) {
                return getAppListByReader(new InputStreamReader(resp.byteStream()));
            }
        }
    }

    // Resolved on the first pairing request rather than at construction: NvHTTP is built for every
    // poll of every host, and only a pairing ever needs the name. A pairing uses one instance for
    // all of its steps, so the log line below appears once per pairing attempt.
    private String pairingDeviceName;

    private String getPairingDeviceName() {
        if (pairingDeviceName == null) {
            pairingDeviceName = PairingDeviceName.from(Build.MODEL);
            LimeLog.info("Pairing as device name: " + pairingDeviceName);
        }
        return pairingDeviceName;
    }

    String executePairingCommand(String additionalArguments, boolean enableReadTimeout) throws HostHttpResponseException, IOException {
        return openHttpConnectionToString(enableReadTimeout ? httpClientLongConnectTimeout : httpClientLongConnectNoReadTimeout,
                baseUrlHttp, "pair", "devicename=" + getPairingDeviceName() + "&updateState=1&" + additionalArguments);
    }

    String executePairingChallenge() throws HostHttpResponseException, IOException {
        return openHttpConnectionToString(httpClientLongConnectTimeout, getHttpsUrl(true),
                "pair", "devicename=" + getPairingDeviceName() + "&updateState=1&phrase=pairchallenge");
    }

    /** Asks the host to forget this client. */
    public void unpair() throws IOException {
        openHttpConnectionToString(httpClientLongConnectTimeout, baseUrlHttp, "unpair");
    }
    
    /** @return a stream of the app's box art; the caller owns and must close it */
    public InputStream getBoxArt(NvApp app) throws IOException {
        ResponseBody resp = openHttpConnection(httpClientLongConnectTimeout, getHttpsUrl(true), "appasset", "appid=" + app.getAppId() + "&AssetType=2&AssetIdx=0");
        return resp.byteStream();
    }
    
    /** @return the host's major version, which gates protocol features */
    public int getServerMajorVersion(String serverInfo) throws XmlPullParserException, IOException {
        return getServerAppVersionQuad(serverInfo)[0];
    }
    
    /** @return the host's four-part version, for comparisons finer than the major version */
    public int[] getServerAppVersionQuad(String serverInfo) throws XmlPullParserException, IOException {
        String serverVersion = getServerVersion(serverInfo);
        int[] quad = HostReplies.parseVersion(serverVersion);
        if (quad == null) {
            throw new XmlPullParserException("Malformed appversion in host response: "+serverVersion);
        }
        return quad;
    }

    final private static char[] hexArray = "0123456789ABCDEF".toCharArray();
    private static String bytesToHex(byte[] bytes) {
        char[] hexChars = new char[bytes.length * 2];
        for ( int j = 0; j < bytes.length; j++ ) {
            int v = bytes[j] & 0xFF;
            hexChars[j * 2] = hexArray[v >>> 4];
            hexChars[j * 2 + 1] = hexArray[v & 0x0F];
        }
        return new String(hexChars);
    }
    
    /**
     * Launches or resumes an app.
     *
     * <p>Only parameters Sunshine actually parses are sent. GFE read a wider set — the HDR
     * capability descriptor, {@code additionalStates}, {@code remoteControllersBitmap} and
     * {@code gcpersist} among them — and Sunshine has no parser for any of it, so sending it
     * only made the request harder to read against {@code src/nvhttp.cpp}.
     *
     * @param verb "launch" for a new session or "resume" for one already running
     * @return true if the host started it
     */
    public boolean launchApp(ConnectionContext context, String verb, int appId, boolean enableHdr) throws IOException, XmlPullParserException {
        int fps = context.streamConfig.getLaunchRefreshRate();
        boolean enableSops = context.streamConfig.getSops();

        String xmlStr = requestAction(verb,
            "appid=" + appId +
            "&mode=" + context.negotiatedWidth + "x" + context.negotiatedHeight + "x" + fps +
            "&sops=" + (enableSops ? 1 : 0) +
            "&rikey="+bytesToHex(context.riKey.getEncoded()) +
            "&rikeyid="+context.riKeyId +
            (!enableHdr ? "" : "&hdrMode=1") +
            "&localAudioPlayMode=" + (context.streamConfig.getPlayLocalAudio() ? 1 : 0) +
            "&surroundAudioInfo=" + context.streamConfig.getAudioConfiguration().getSurroundAudioInfo() +
            // Ask the host to keep encoding silence rather than stalling the audio stream when
            // nothing is playing. Without it an idle host simply stops sending, which is
            // indistinguishable from a broken stream and makes every renderer underrun counter
            // ambiguous. Sunshine implements this on WASAPI only; other backends ignore it.
            "&continuousAudio=" + (context.streamConfig.getContinuousAudio() ? 1 : 0) +
            "&gcmap=" + context.streamConfig.getAttachedGamepadMask() +
            MoonBridge.getLaunchUrlQueryParameters());
        if ((verb.equals("launch") && !getXmlString(xmlStr, "gamesession", true).equals("0") ||
                (verb.equals("resume") && !getXmlString(xmlStr, "resume", true).equals("0")))) {
            // sessionUrl0 will be missing for older GFE versions
            context.rtspSessionUrl = getXmlString(xmlStr, "sessionUrl0", false);
            return true;
        }
        else {
            return false;
        }
    }
    
    /** Asks the host to quit whatever is running. @return true if it did */
    public boolean quitApp() throws IOException, XmlPullParserException {
        String xmlStr = requestAction("cancel", null);
        if (getXmlString(xmlStr, "cancel", true).equals("0")) {
            return false;
        }

        // Newer GFE versions will just return success even if quitting fails
        // if we're not the original requestor.
        if (getCurrentGame(getServerInfo(true)) != 0) {
            // Generate a synthetic GfeResponseException letting the caller know
            // that they can't kill someone else's stream.
            throw new HostHttpResponseException(599, "");
        }

        return true;
    }
}
