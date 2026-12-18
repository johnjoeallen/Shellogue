package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Only ordinary public addresses may be fetched from, however an internal one is written. */
class PublicAddressTests {

    private static InetAddress ip(String literal) throws UnknownHostException { return InetAddress.getByName(literal); }

    @ParameterizedTest
    @ValueSource(strings = {
            "127.0.0.1", "127.8.8.8", "0.0.0.0", "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.1.1",
            "169.254.169.254", "169.254.0.1", "100.64.0.1", "100.127.255.255", "224.0.0.1", "239.255.255.255", "240.0.0.1",
            "255.255.255.255", "198.18.0.1", "192.0.2.1", "198.51.100.1", "203.0.113.1", "192.0.0.1",
            "::1", "::", "fe80::1", "fc00::1", "fd00::1", "fd00:ec2::254", "ff02::1", "2001:db8::1",
            "::ffff:127.0.0.1", "::ffff:10.1.2.3", "::ffff:169.254.169.254", "::ffff:192.168.0.1", "64:ff9b::7f00:1", "2002:7f00:1::1", "::127.0.0.1"})
    void internalAndReservedAddressesAreRefused(String literal) throws Exception {
        assertThat(PublicAddress.refusal(ip(literal))).as(literal).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"93.184.216.34", "8.8.8.8", "1.1.1.1", "151.101.1.1", "172.15.0.1", "172.32.0.1", "100.63.255.255", "100.128.0.1",
            "198.17.0.1", "198.20.0.1", "2606:4700:4700::1111", "2a00:1450:4009:81f::200e", "::ffff:8.8.8.8"})
    void ordinaryPublicAddressesAreAllowed(String literal) throws Exception {
        assertThat(PublicAddress.refusal(ip(literal))).as(literal).isNull();
    }
}
