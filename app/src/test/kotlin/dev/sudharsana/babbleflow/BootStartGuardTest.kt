package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Play warns when an app with data sync foreground services listens for a boot broadcast. Nothing of ours may run at boot, and the
 * meeting pass and shared file services start only from what the user does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootStartGuardTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun `only WorkManager listens for a boot broadcast`() {
        val boot = listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON")
        // The merged manifest, so a receiver a library brings in shows too. WorkManager ships its receiver disabled and turns it on itself.
        val receivers = boot.flatMap { action ->
            app.packageManager.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), PackageManager.MATCH_DISABLED_COMPONENTS)
        }.map { it.activityInfo.name }.toSet()
        assertEquals(setOf("androidx.work.impl.background.systemalarm.RescheduleReceiver"), receivers)
    }

    /** File name to the number of code lines that match, over every source set that ships. Comment lines do not count. */
    private fun uses(pattern: String): Map<String, Int> {
        val regex = Regex(pattern)
        val roots = listOf("main", "oss", "play").map { set -> listOf(File("src/$set/kotlin"), File("app/src/$set/kotlin")).first { it.isDirectory } }
        return roots.flatMap { it.walkTopDown().filter { file -> file.extension == "kt" }.toList() }
            .associate { file ->
                file.name to file.readLines().map { it.trim() }.filterNot { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") }
                    .sumOf { regex.findAll(it).count() }
            }.filterValues { it > 0 }
    }

    // A new line in one of these maps is a new way to start a data sync service. It must come from something the user does, never
    // from a receiver, a worker or app start.

    @Test fun `only its own file names the meeting pass service`() {
        assertEquals(mapOf("MeetingPassService.kt" to 2), uses("\\bMeetingPassService::class\\b"))
    }

    @Test fun `only its own file names the shared file service`() {
        assertEquals(mapOf("ShareImportService.kt" to 3), uses("\\bShareImportService::class\\b"))
    }

    @Test fun `a meeting pass starts only from the meeting view`() {
        assertEquals(mapOf("MeetingViewScreen.kt" to 1), uses("\\bMeetingPassRuntime(\\.|::)start\\b"))
    }

    @Test fun `shared files run only from the share screen, their rows and the notice the user taps`() {
        assertEquals(
            mapOf("ShareAudioActivity.kt" to 1, "ShareJobRows.kt" to 2, "ShareImportService.kt" to 1),
            uses("\\bShareImportRuntime(\\.|::)(start|resume|retry)\\b"),
        )
    }
}
