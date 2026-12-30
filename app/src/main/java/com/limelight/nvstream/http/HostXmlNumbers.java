package com.limelight.nvstream.http;

import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Parses the numeric fields of a host's XML replies, reporting a bad value as an empty result
 * rather than an exception.
 *
 * <p>{@code Integer.parseInt()} and {@code Long.parseLong()} throw {@link NumberFormatException},
 * which is unchecked. It went past every {@code IOException}/{@code XmlPullParserException}
 * handler that {@link NvHTTP}'s callers have for a malformed reply and crashed the poller. The
 * poller talks to anything answering on a host's port on the LAN, not only Sunshine, so a missing
 * {@code status_code} or a non-numeric {@code currentgame}, {@code HttpsPort} or
 * {@code ServerCodecModeSupport} was enough to take the app down. {@code NvHTTP} now turns an empty
 * result into an {@code XmlPullParserException}, which those handlers expect. For the HTTPS port it uses
 * the default instead.
 *
 * <p>Split out so the parsing can be tested on a JVM. {@code NvHTTP} reads the values through
 * {@code XmlPullParser}, which is a throwing stub in the android.jar the tests compile against, and
 * so is {@code XmlPullParserException}'s constructor. That is why this class returns an empty
 * result and leaves the throwing to the caller.
 *
 * <p>Latency: none. Host polling, pairing and launch only, all off the streaming path.
 */
final class HostXmlNumbers {

    private HostXmlNumbers() {
    }

    /** @return {@code value} as an int, or empty if it is missing, not a number, or out of range */
    static OptionalInt parseInt(String value) {
        if (value == null) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(value));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    /**
     * @return {@code value} as a TCP port, or empty if it is not one. Port 0 is not: {@code NvHTTP} has
     *         it for a port it does not know, and an HTTPS URL cannot be built with it.
     */
    static OptionalInt parsePort(String value) {
        OptionalInt parsed = parseInt(value);
        return parsed.isPresent() && parsed.getAsInt() >= 1 && parsed.getAsInt() <= 65535
                ? parsed : OptionalInt.empty();
    }

    /** @return {@code value} as a long, or empty if it is missing, not a number, or out of range */
    static OptionalLong parseLong(String value) {
        if (value == null) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(value));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    /**
     * Parses a reply's {@code status_code} attribute.
     *
     * <p>Parsed as a long and then narrowed, because GeForce Experience can send 0xFFFFFFFF as
     * {@code 4294967295}, which is out of range for {@code Integer.parseInt()}. Narrowing gives -1,
     * the error code that value means.
     *
     * @return the status code, or empty if the attribute is missing or not a number
     */
    static OptionalInt parseStatusCode(String value) {
        OptionalLong parsed = parseLong(value);
        return parsed.isPresent() ? OptionalInt.of((int) parsed.getAsLong()) : OptionalInt.empty();
    }
}
