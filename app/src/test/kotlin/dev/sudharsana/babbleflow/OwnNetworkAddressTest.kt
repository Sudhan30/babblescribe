package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

/** "Phone and my server only" address rules. They hold in every flavor; the engine tests that need an http server are in src/testOss. */
class OwnNetworkAddressTest {
    private fun ip(host:String,vararg b:Int)=InetAddress.getByAddress(host,ByteArray(b.size) {b[it].toByte()})
    private val publicIp=ip("x",93,184,216,34)

    @Test fun `own network addresses are loopback RFC1918 link local and ULA`() {
        listOf(ip("h",127,0,0,1),ip("h",10,1,2,3),ip("h",172,16,0,1),ip("h",172,31,255,255),ip("h",192,168,1,9),ip("h",169,254,3,4),
            InetAddress.getByName("::1"),InetAddress.getByName("fd7a:115c:a1e0::1"),InetAddress.getByName("fc00::2"),InetAddress.getByName("fe80::1"),
            InetAddress.getByName("::ffff:192.168.1.5")).forEach {assertTrue("$it",PrivateNetwork.isOwnNetworkAddress(it,"nas.local"))}
    }

    @Test fun `public and nearby public addresses are not own network`() {
        listOf(publicIp,ip("h",172,32,0,1),ip("h",172,15,0,1),ip("h",192,169,0,1),ip("h",11,0,0,1),ip("h",0,0,0,0),
            InetAddress.getByName("2001:db8::1"),InetAddress.getByName("2606:4700::1"),InetAddress.getByName("::ffff:8.8.8.8"))
            .forEach {assertFalse("$it",PrivateNetwork.isOwnNetworkAddress(it,"nas.local"))}
    }

    @Test fun `100 64 slash 10 counts only for ts net names`() {
        val cgnat=ip("h",100,101,2,3)
        assertTrue(PrivateNetwork.isOwnNetworkAddress(cgnat,"box.tail1234.ts.net"))
        assertTrue(PrivateNetwork.isOwnNetworkAddress(cgnat,"BOX.TS.NET."))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(cgnat,"nas.local"))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(cgnat,"nas.lan"))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(cgnat,"ts.net.evil.com"))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(cgnat,"ts.net"))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(ip("h",100,63,0,1),"box.ts.net"))
        assertFalse(PrivateNetwork.isOwnNetworkAddress(ip("h",100,128,0,1),"box.ts.net"))
    }

    // The engine: refused names never see audio.
}
