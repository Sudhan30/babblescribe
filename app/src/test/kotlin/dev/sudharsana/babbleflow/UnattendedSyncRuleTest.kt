package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which addresses the recording sync may send to with nobody acting. */
class UnattendedSyncRuleTest {
    @Test fun `only https, or this phone itself`() {
        val table = mapOf(
            "https://dictation.example.com/v1" to true,
            "https://192.168.1.5:8000" to true,
            "HTTPS://Dictation.Example.com" to true,
            "https:/192.168.1.5:8000" to true,
            "http://192.168.1.5:8000" to false,
            "http:/192.168.1.5:8000" to false,
            "HTTP://192.168.1.5:8000" to false,
            "http://10.0.0.2" to false,
            "http://gpu.local:8000" to false,
            "http://gpu.lan" to false,
            "http://gpu.tail1234.ts.net" to false,
            "http://100.64.0.7:8000" to false,
            "http://dictation.example.com" to false,
            "http://[fd00::5]:8000" to false,
            "http://localhost:8000/v1" to true,
            "http://127.0.0.1" to true,
            "http://127.8.9.10:9" to true,
            "http://[::1]:8000" to true,
            "http://localhost.example.com" to false,
            "http://127.0.0.1.example.com" to false,
            "192.168.1.5:8000" to false,
            "ftp://192.168.1.5" to false,
            "https://" to false,
            "" to false,
        )
        table.forEach { (address, allowed) -> assertEquals(address, allowed, UnattendedSync.allows(address)) }
    }
}
