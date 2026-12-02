package dev.sudharsana.babbleflow

/**
 * Times the Argon2id parameter set on a real phone (ADR-008 section 4: 3 s or less, 6 s or less on a low end phone).
 * Not wired to anything in the app. Run it with `scripts/benchmark-google-backup-kdf.sh`, which installs the play debug
 * APK and starts this class with `app_process`.
 */
object GoogleBackupBenchmark {
    @JvmStatic fun main(args: Array<String>) {
        val salt = ByteArray(16)
        BackupPassword.derive("warm up".toCharArray(), salt, BackupPassword.A1)
        val times = (1..5).map {
            val started = System.nanoTime()
            BackupPassword.derive("correct horse battery staple".toCharArray(), salt, BackupPassword.A1)
            (System.nanoTime() - started) / 1_000_000
        }
        println("GDBK_TIMING A1 ms: $times median=${times.sorted()[times.size / 2]}")
    }
}
