package com.limelight.preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Tests for the subnet comparison behind the "that address doesn't look right" dialog. */
class AddComputerManuallyTest {

    /**
     * The /22, /20 and /25 rows are the ones that matter: a prefix that ends inside a byte is where
     * counting its bits from the wrong end gives the wrong answer.
     */
    @ParameterizedTest(name = "{0} and {1} share a /{2}: {3}")
    @CsvSource({
            "192.168.0.10, 192.168.1.5,   22, true",
            "192.168.0.10, 192.168.4.5,   22, false",
            "172.16.1.1,   172.16.14.1,   20, true",
            "172.16.1.1,   172.16.17.1,   20, false",
            "192.168.1.1,  192.168.1.126, 25, true",
            "192.168.1.1,  192.168.1.129, 25, false",
            "192.168.1.1,  192.168.1.254, 24, true",
            "192.168.1.1,  192.168.2.1,   24, false",
            "10.0.0.1,     10.255.0.1,    8,  true",
            "10.0.0.1,     10.0.0.1,      32, true",
            "10.0.0.1,     10.0.0.2,      32, false",
    })
    @DisplayName("addresses match when their leading bits do")
    void comparesLeadingBits(String a, String b, int prefixLength, boolean expected)
            throws UnknownHostException {
        assertEquals(expected, AddComputerManually.samePrefix(InetAddress.getByName(a).getAddress(),
                InetAddress.getByName(b).getAddress(), prefixLength));
    }
}
