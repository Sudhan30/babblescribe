package dev.sudharsana.babbleflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkAccessTest {
    @Test fun homeAndOfficeAddressesNeedThePermission() {
        listOf("192.168.1.20", "10.0.0.5", "172.16.4.9", "100.64.1.2", "nas.local", "box.lan", "[fd00::1]").forEach {
            assertTrue("$it should count as local", LocalNetworkAccess.isLocalHost(it))
        }
    }

    @Test fun loopbackVpnNamesAndPublicHostsDoNot() {
        listOf("localhost", "127.0.0.1", "::1", "box.tailnet.ts.net", "api.groq.com", "8.8.8.8", "").forEach {
            assertFalse("$it should not count as local", LocalNetworkAccess.isLocalHost(it))
        }
    }

    @Test fun urlsAreJudgedByTheirHost() {
        assertTrue(LocalNetworkAccess.isLocalUrl("http://192.168.1.20:8000/v1"))
        assertFalse(LocalNetworkAccess.isLocalUrl("https://api.groq.com/openai/v1"))
        assertFalse(LocalNetworkAccess.isLocalUrl("not a url"))
    }
}
