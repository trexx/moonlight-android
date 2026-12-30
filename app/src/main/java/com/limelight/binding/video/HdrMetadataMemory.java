package com.limelight.binding.video;

import java.util.Arrays;

/**
 * Remembers the HDR metadata a host announces, so that the next stream from it can start with it.
 *
 * <p>The metadata describes the host's display. A decoder only takes it when it is configured, but it
 * arrives after the first frames have been decoded, so every HDR stream began by restarting the
 * decoder and losing 4 to 5 frames (HARDWARE_TESTING.md section 28). It hardly ever changes between
 * streams, so configuring the decoder with last time's is nearly always right. When it is wrong, the
 * decoder restarts as it always did.
 *
 * <p>Only the first announcement of a stream counts, because that is the one a remembered value has
 * to match. A host that starts with HDR off, or announces it off and then on, is not remembered:
 * expecting HDR there would cause a restart instead of saving one.
 *
 * <p>One instance per stream. Pure: the caller loads and stores the text, and the thread that
 * delivers announcements is the only one to use this after it is created.
 */
public final class HdrMetadataMemory {

    // What MediaCodecDecoderRenderer reads out of the metadata: twelve 16-bit values
    static final int MIN_LENGTH = 24;
    // Far more than the host's structure has. Stored text longer than this is not ours.
    static final int MAX_LENGTH = 64;

    private static final String HEX = "0123456789abcdef";

    private final byte[] expected;
    private byte[] firstAnnounced;
    private boolean announced;

    /** @param stored what {@link #toStore} returned after an earlier stream, or null */
    public HdrMetadataMemory(String stored) {
        this.expected = decode(stored);
    }

    /** @return the metadata to start the decoder with, or null to start without */
    public byte[] expected() {
        return expected;
    }

    /**
     * Call for every HDR announcement of the stream.
     *
     * @return true if what is stored for this host is out of date and {@link #toStore} must replace it
     */
    public boolean onAnnouncement(boolean enabled, byte[] metadata) {
        if (announced) {
            return false;
        }
        announced = true;

        if (enabled && metadata != null &&
                metadata.length >= MIN_LENGTH && metadata.length <= MAX_LENGTH) {
            firstAnnounced = metadata;
        }
        return !Arrays.equals(expected, firstAnnounced);
    }

    /** @return the text to store for this host, or null to remove what is stored */
    public String toStore() {
        return firstAnnounced == null ? null : encode(firstAnnounced);
    }

    static String encode(byte[] metadata) {
        StringBuilder text = new StringBuilder(metadata.length * 2);
        for (byte b : metadata) {
            text.append(HEX.charAt((b >> 4) & 0xF)).append(HEX.charAt(b & 0xF));
        }
        return text.toString();
    }

    /** @return the bytes, or null if there is no text or it cannot be metadata */
    static byte[] decode(String text) {
        if (text == null || text.length() % 2 != 0 ||
                text.length() < MIN_LENGTH * 2 || text.length() > MAX_LENGTH * 2) {
            return null;
        }

        byte[] metadata = new byte[text.length() / 2];
        for (int i = 0; i < metadata.length; i++) {
            int high = HEX.indexOf(text.charAt(i * 2));
            int low = HEX.indexOf(text.charAt(i * 2 + 1));
            if (high < 0 || low < 0) {
                return null;
            }
            metadata[i] = (byte) (high << 4 | low);
        }
        return metadata;
    }
}
