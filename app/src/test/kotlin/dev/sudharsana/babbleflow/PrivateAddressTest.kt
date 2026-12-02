package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The address rules themselves. They hold in every flavor; the HTTP opt in tests are in src/testOss. */
class PrivateAddressTest {
    private fun assertPrivate(vararg hosts: String) = hosts.forEach { assertTrue("$it should be private", PrivateNetwork.isPrivateHost(it)) }
    private fun assertPublic(vararg hosts: String) = hosts.forEach { assertFalse("$it should be public", PrivateNetwork.isPrivateHost(it)) }

    @Test fun `loopback is private`() {
        assertPrivate("127.0.0.1", "127.8.9.10", "localhost", "::1", "[::1]", "app.localhost")
    }

    @Test fun `RFC1918 ranges are private at their edges`() {
        assertPrivate("10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254", "192.168.0.1", "192.168.255.255")
        assertPublic("172.15.255.255", "172.32.0.1", "192.167.1.1", "192.169.1.1", "11.0.0.1", "9.255.255.255")
    }

    @Test fun `CGNAT and Tailscale range is private only inside 100 64 slash 10`() {
        assertPrivate("100.64.0.1", "100.100.100.100", "100.127.255.254")
        assertPublic("100.63.255.255", "100.128.0.1")
    }

    @Test fun `IPv6 unique local and link local are private`() {
        assertPrivate("fc00::1", "fd12:3456:789a::1", "fdff:ffff::1", "fe80::1", "febf::1", "fe80::1%wlan0", "[fd00::5]")
        assertPublic("fe00::1", "fec0::1", "2001:db8::1", "2606:4700:4700::1111", "::", "ff02::1")
    }

    @Test fun `IPv4 mapped IPv6 follows the embedded address`() {
        assertPrivate("::ffff:192.168.1.5", "::ffff:10.0.0.1")
        assertPublic("::ffff:8.8.8.8")
    }

    @Test fun `local network names are private`() {
        assertPrivate("nas.local", "gpu.lan", "box.home.arpa", "my-pc.tail1234.ts.net", "A.B.LOCAL")
    }

    @Test fun `bare suffixes and lookalike names are public`() {
        assertPublic("local", "lan", ".local", "home.arpa", "ts.net", "evil.com", "locallan.com", "mylocal", "nas.local.evil.com",
            "example.ts.net.evil.com", "notlocalhost.com")
    }

    @Test fun `private looking prefixes on a public domain are public`() {
        assertPublic("192.168.1.5.evil.com", "10.0.0.1.evil.com", "127.0.0.1.nip.io", "localhost.evil.com")
    }

    @Test fun `userinfo and other non host text is rejected`() {
        assertPublic("10.0.0.1@evil.com", "evil.com@10.0.0.1", "192.168.1.5/", "192.168.1.5:80", "", " ", "a b.local", "nas.local/x")
    }

    @Test fun `case and a trailing dot are normalised`() {
        assertPrivate("NAS.LOCAL", "Gpu.Lan.", "LOCALHOST", "FD00::1", "10.0.0.1  ")
        assertPublic("EVIL.COM.", "8.8.8.8.")
    }

    @Test fun `malformed or ambiguous IPv4 is rejected`() {
        assertPublic("256.1.1.1", "10.0.0", "10.0.0.1.1", "010.0.0.1", "10.0.0.01", "0x7f.0.0.1", "2130706433", "1.2.3.4")
    }

    @Test fun `public IPv4 addresses are public`() {
        assertPublic("8.8.8.8", "1.1.1.1", "169.254.1.1", "0.0.0.0", "203.0.113.5")
    }

    @Test fun `resolved addresses are checked, so a private looking name cannot reach a public address`() {
        fun ip(v: String) = java.net.InetAddress.getByName(v)
        for (a in listOf("127.0.0.1", "10.1.2.3", "172.16.0.9", "192.168.1.5", "100.100.1.1", "::1", "fd00::1", "fe80::1", "::ffff:192.168.1.5"))
            assertTrue(a, PrivateNetwork.isPrivateAddress(ip(a)))
        for (a in listOf("8.8.8.8", "1.1.1.1", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "::ffff:8.8.8.8"))
            assertFalse(a, PrivateNetwork.isPrivateAddress(ip(a)))
    }
}
