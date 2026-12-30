package com.limelight.nvstream.http;

/**
 * Parses the values of a host's replies that are not single numbers. See {@link HostXmlNumbers} for
 * those, and for why a bad value gives an empty result, here null, instead of an exception.
 *
 * <p>Latency: none. Pairing only.
 */
final class HostReplies {

    private HostReplies() {
    }

    /**
     * @param minBytes how many bytes there have to be at least
     * @return the bytes, or null if {@code value} is missing, too short or not hexadecimal
     */
    static byte[] parseHex(String value, int minBytes) {
        if (value == null || value.length() % 2 != 0 || value.length() / 2 < minBytes) {
            return null;
        }

        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = Character.digit(value.charAt(2 * i), 16);
            int low = Character.digit(value.charAt(2 * i + 1), 16);
            if (high < 0 || low < 0) {
                return null;
            }
            bytes[i] = (byte) (high << 4 | low);
        }
        return bytes;
    }

    /** @return the four parts of a host version such as 7.1.431.-1, or null if it is malformed */
    static int[] parseVersion(String value) {
        if (value == null) {
            return null;
        }

        String[] parts = value.split("\\.");
        if (parts.length != 4) {
            return null;
        }

        int[] version = new int[parts.length];
        for (int i = 0; i < version.length; i++) {
            var part = HostXmlNumbers.parseInt(parts[i]);
            if (part.isEmpty()) {
                return null;
            }
            version[i] = part.getAsInt();
        }
        return version;
    }
}
