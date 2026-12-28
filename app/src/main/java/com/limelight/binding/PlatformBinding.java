package com.limelight.binding;

import android.content.Context;

import com.limelight.binding.crypto.AndroidCryptoProvider;
import com.limelight.nvstream.http.LimelightCryptoProvider;

/** Supplies the Android implementations of the platform abstractions the streaming code needs. */
public class PlatformBinding {
    private static LimelightCryptoProvider cryptoProvider;

    /**
     * @return the crypto provider backed by this app's stored certificate and key. One instance is
     *         shared by the whole process, because each new one reads and parses both files again
     *         on first use, and every {@code NvHTTP} uses it on construction: that is one per
     *         address per poll, and one per box art image. The identity never changes while the
     *         app is running, and the provider does its own locking.
     */
    public static synchronized LimelightCryptoProvider getCryptoProvider(Context c) {
        if (cryptoProvider == null) {
            // Keeps only the file paths, not the context
            cryptoProvider = new AndroidCryptoProvider(c);
        }
        return cryptoProvider;
    }
}
