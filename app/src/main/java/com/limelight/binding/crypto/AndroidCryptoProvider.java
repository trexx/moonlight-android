package com.limelight.binding.crypto;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import android.annotation.SuppressLint;
import android.content.Context;
import android.util.Base64;

import com.limelight.LimeLog;
import com.limelight.nvstream.http.LimelightCryptoProvider;

/**
 * This client's certificate and private key, generated once and stored in the app's data
 * directory.
 *
 * <p>They are the client's identity: hosts pair against this certificate, so losing or
 * regenerating it unpairs the client from every host. That is why generation happens exactly once
 * and the files are read back on every subsequent launch.
 *
 * <p>If the files are there but cannot be read, the getters throw {@link UncheckedIOException} and the
 * next call tries again. {@code NvHTTP} turns it into a failed request.
 */
public class AndroidCryptoProvider implements LimelightCryptoProvider {

    private final IdentityFiles files;

    private X509Certificate cert;
    private PrivateKey key;
    private byte[] pemCertBytes;

    private static final Object globalCryptoLock = new Object();

    private static final Provider bcProvider = new BouncyCastleProvider();

    /** Resolves the certificate and key paths; nothing is generated until they are first read. */
    public AndroidCryptoProvider(Context c) {
        files = new IdentityFiles(c.getFilesDir().toPath());
    }

    /** @return true if there is a stored identity, and it is loaded now */
    private boolean loadCertKeyPair() {
        IdentityFiles.Contents contents;
        try {
            contents = files.load();
        } catch (IOException e) {
            LimeLog.severe("Can't read the client's cert and key: " + e);
            throw new UncheckedIOException(e);
        }

        // If either file was missing, we definitely can't succeed
        if (contents == null) {
            LimeLog.info("Missing cert or key; need to generate a new one");
            return false;
        }

        try {
            CertificateFactory certFactory = CertificateFactory.getInstance("X.509", bcProvider);
            X509Certificate loadedCert = (X509Certificate) certFactory.generateCertificate(new ByteArrayInputStream(contents.cert()));
            if (loadedCert == null) {
                // What BouncyCastle returns for a file without a certificate in it
                throw new CertificateException("No certificate");
            }
            KeyFactory keyFactory = KeyFactory.getInstance("RSA", bcProvider);
            key = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(contents.key()));
            cert = loadedCert;
            pemCertBytes = contents.cert();
        } catch (CertificateException e) {
            // May happen if the cert is corrupt
            LimeLog.warning("Corrupted certificate");
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        } catch (InvalidKeySpecException e) {
            // May happen if the key is corrupt
            LimeLog.warning("Corrupted key");
            return false;
        }

        return true;
    }

    @SuppressLint("TrulyRandom")
    private void generateCertKeyPair() {
        byte[] snBytes = new byte[8];
        new SecureRandom().nextBytes(snBytes);

        KeyPair keyPair;
        try {
            KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA", bcProvider);
            keyPairGenerator.initialize(2048);
            keyPair = keyPairGenerator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }

        Date now = new Date();

        // Expires in 20 years
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(now);
        calendar.add(Calendar.YEAR, 20);
        Date expirationDate = calendar.getTime();

        BigInteger serial = new BigInteger(snBytes).abs();

        X500NameBuilder nameBuilder = new X500NameBuilder(BCStyle.INSTANCE);
        nameBuilder.addRDN(BCStyle.CN, "NVIDIA GameStream Client");
        X500Name name = nameBuilder.build();

        X509v3CertificateBuilder certBuilder = new X509v3CertificateBuilder(name, serial, now, expirationDate, Locale.ENGLISH, name,
            SubjectPublicKeyInfo.getInstance(keyPair.getPublic().getEncoded()));

        try {
            ContentSigner sigGen = new JcaContentSignerBuilder("SHA256withRSA").setProvider(bcProvider).build(keyPair.getPrivate());
            cert = new JcaX509CertificateConverter().setProvider(bcProvider).getCertificate(certBuilder.build(sigGen));
            key = keyPair.getPrivate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        LimeLog.info("Generated a new key pair");

        StringWriter strWriter = new StringWriter();
        try (final JcaPEMWriter pemWriter = new JcaPEMWriter(strWriter)) {
            pemWriter.writeObject(cert);
        } catch (IOException e) {
            // Nothing here does any IO
            throw new UncheckedIOException(e);
        }
        // Line endings MUST be UNIX for the PC to accept the cert properly
        pemCertBytes = strWriter.toString().replace("\r", "").getBytes(StandardCharsets.US_ASCII);

        try {
            files.save(new IdentityFiles.Contents(pemCertBytes, key.getEncoded()));
            LimeLog.info("Saved generated key pair to disk");
        } catch (IOException e) {
            // This isn't good because it means we'll have
            // to re-pair next time
            e.printStackTrace();
        }
    }

    /** Has the identity in memory afterwards, loaded or new. The caller holds the lock. */
    private void ensureCertKeyPair() {
        if (cert == null && !loadCertKeyPair()) {
            generateCertKeyPair();
        }
    }

    /** {@inheritDoc} Generates the identity on first use, then returns the stored certificate. */
    public X509Certificate getClientCertificate() {
        // Use a lock here to ensure only one guy will be generating or loading
        // the certificate and key at a time
        synchronized (globalCryptoLock) {
            ensureCertKeyPair();
            return cert;
        }
    }

    /** {@inheritDoc} */
    public PrivateKey getClientPrivateKey() {
        synchronized (globalCryptoLock) {
            ensureCertKeyPair();
            return key;
        }
    }

    /** {@inheritDoc} @return the certificate in PEM form, as the host's API expects it */
    public byte[] getPemEncodedClientCertificate() {
        synchronized (globalCryptoLock) {
            ensureCertKeyPair();
            return pemCertBytes;
        }
    }

    /** {@inheritDoc} */
    @Override
    public String encodeBase64String(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }
}
