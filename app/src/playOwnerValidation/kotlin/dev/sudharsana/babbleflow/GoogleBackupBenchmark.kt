package dev.sudharsana.babbleflow

/**
 * Times the Argon2id parameter set on a real phone (ADR-008 section 4: 3 s or less, 6 s or less on a low end phone).
 * Not wired to anything in the app. This entry point exists only for owner validation. Run it with `scripts/benchmark-google-backup-validation.py` after installing the verified owner validation
 * APK. That script checks the installed artifact and starts this class with `app_process` without installing anything.
 */
object GoogleBackupBenchmark {
    @JvmStatic fun main(args: Array<String>) {
        check(!BuildConfig.DEBUG && BuildConfig.OWNER_BACKUP_VALIDATION && GoogleBackupAvailability.offered)
        println("GDBK_VALIDATION build=${BuildConfig.BUILD_TYPE} debuggable=${BuildConfig.DEBUG} backup=${GoogleBackupAvailability.offered}")
        if (args.contentEquals(arrayOf("--capabilities-only"))) return
        val salt = ByteArray(16)
        BackupPassword.derive("warm up".toCharArray(), salt, BackupPassword.A1).fill(0)
        val times = (1..5).map {
            val started = System.nanoTime()
            BackupPassword.derive("correct horse battery staple".toCharArray(), salt, BackupPassword.A1).fill(0)
            (System.nanoTime() - started) / 1_000_000
        }
        println("GDBK_TIMING A1 ms: $times median=${times.sorted()[times.size / 2]}")
    }
}
