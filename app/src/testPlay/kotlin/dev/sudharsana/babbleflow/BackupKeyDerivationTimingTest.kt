package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/**
 * Times parameter set A1 on the JVM and prints it. ADR-008: 3 s or less on the owner's phone, 6 s or less on the low end
 * reference phone. The assertion here is only a wide sanity bound; the device number comes from [GoogleBackupBenchmark]
 * (see docs/adr/0008-google-account-backup.md, G2).
 */
class BackupKeyDerivationTimingTest {
    @Test fun `A1 derivation time on the JVM`() {
        val salt = ByteArray(16)
        BackupPassword.derive("warm up".toCharArray(), salt, BackupPassword.A1)
        val times = (1..3).map {
            val started = System.nanoTime()
            BackupPassword.derive("correct horse battery staple".toCharArray(), salt, BackupPassword.A1)
            (System.nanoTime() - started) / 1_000_000
        }
        println("GDBK_TIMING A1 JVM ms: $times")
        assertTrue("A1 took $times ms", times.min() < 30_000)
    }
}
