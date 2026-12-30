package com.limelight.nvstream.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;
import java.util.OptionalLong;

class HostXmlNumbersTest {

    @Test
    void wellFormedIntsParse() {
        assertEquals(OptionalInt.of(47984), HostXmlNumbers.parseInt("47984"));
        assertEquals(OptionalInt.of(0), HostXmlNumbers.parseInt("0"));
        assertEquals(OptionalInt.of(-1), HostXmlNumbers.parseInt("-1"));
    }

    @Test
    void malformedIntsAreEmptyRatherThanThrowing() {
        // Each of these threw an unchecked NumberFormatException that no caller handled.
        assertTrue(HostXmlNumbers.parseInt(null).isEmpty());
        assertTrue(HostXmlNumbers.parseInt("").isEmpty());
        assertTrue(HostXmlNumbers.parseInt("abc").isEmpty());
        assertTrue(HostXmlNumbers.parseInt("12abc").isEmpty());
        assertTrue(HostXmlNumbers.parseInt("2147483648").isEmpty(), "out of int range");
    }

    @Test
    void whitespaceIsNotTrimmed() {
        // Integer.parseInt() never accepted it, and well-formed host replies have none.
        assertTrue(HostXmlNumbers.parseInt(" 1").isEmpty());
    }

    @Test
    void onlyRealPortsParse() {
        assertEquals(OptionalInt.of(1), HostXmlNumbers.parsePort("1"));
        assertEquals(OptionalInt.of(47984), HostXmlNumbers.parsePort("47984"));
        assertEquals(OptionalInt.of(65535), HostXmlNumbers.parsePort("65535"));
        // OkHttp throws an unchecked IllegalArgumentException for these
        assertTrue(HostXmlNumbers.parsePort("0").isEmpty());
        assertTrue(HostXmlNumbers.parsePort("-1").isEmpty());
        assertTrue(HostXmlNumbers.parsePort("65536").isEmpty());
        assertTrue(HostXmlNumbers.parsePort("70000").isEmpty());
        assertTrue(HostXmlNumbers.parsePort(null).isEmpty());
        assertTrue(HostXmlNumbers.parsePort("port").isEmpty());
    }

    @Test
    void wellFormedLongsParse() {
        assertEquals(OptionalLong.of(0x30F0FL), HostXmlNumbers.parseLong("200463"));
        assertEquals(OptionalLong.of(4294967295L), HostXmlNumbers.parseLong("4294967295"));
    }

    @Test
    void malformedLongsAreEmptyRatherThanThrowing() {
        assertTrue(HostXmlNumbers.parseLong(null).isEmpty());
        assertTrue(HostXmlNumbers.parseLong("0x3").isEmpty());
        assertTrue(HostXmlNumbers.parseLong("9223372036854775808").isEmpty(), "out of long range");
    }

    @Test
    void statusCodeParsesAsAnInt() {
        assertEquals(OptionalInt.of(200), HostXmlNumbers.parseStatusCode("200"));
        assertEquals(OptionalInt.of(401), HostXmlNumbers.parseStatusCode("401"));
    }

    @Test
    void geForceExperiencesUnsignedErrorCodeBecomesMinusOne() {
        // GFE can send 0xFFFFFFFF as 4294967295, past Integer.MAX_VALUE. NvHTTP treats -1 with the
        // message "Invalid" as a specific error, so the narrowing is load-bearing.
        assertEquals(OptionalInt.of(-1), HostXmlNumbers.parseStatusCode("4294967295"));
    }

    @Test
    void aMissingStatusCodeIsEmptyRatherThanThrowing() {
        // A <root> with no status_code attribute gave Long.parseLong(null) and crashed the poller.
        assertTrue(HostXmlNumbers.parseStatusCode(null).isEmpty());
        assertTrue(HostXmlNumbers.parseStatusCode("OK").isEmpty());
    }
}
