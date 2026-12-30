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

    /** "set/File.kt" to the number of matches on code lines, over every source set that ships. Comment lines do not count. */
    private fun uses(pattern: String): Map<String, Int> {
        val regex = Regex(pattern)
        val files = listOf("main", "oss", "play").flatMap { set ->
            val root = listOf(File("src/$set/kotlin"), File("app/src/$set/kotlin")).first { it.isDirectory }
            root.walkTopDown().filter { it.extension == "kt" }.map { set to it }.toList()
        }
        return files.associate { (set, file) ->
                "$set/${file.name}" to file.readLines().map { it.trim() }.filterNot { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") }
                    .sumOf { regex.findAll(it).count() }
            }.filterValues { it > 0 }
    }

    // A new line in one of these maps is a new way to start a data sync service. It must come from something the user does, never
    // from a receiver, a worker or app start.

    @Test fun `only its own file names the meeting pass service`() {
        assertEquals(mapOf("main/MeetingPassService.kt" to 2), uses("\\bMeetingPassService::class\\b"))
    }

    @Test fun `only its own file names the shared file service`() {
        assertEquals(mapOf("main/ShareImportService.kt" to 3), uses("\\bShareImportService::class\\b"))
    }

    @Test fun `a meeting pass starts only from the meeting view`() {
        assertEquals(mapOf("main/MeetingViewScreen.kt" to 1), uses("\\bMeetingPassRuntime(\\.|::)start\\b"))
    }

    @Test fun `shared files run only from the share screen, their rows and the notice the user taps`() {
        assertEquals(
            mapOf("main/ShareAudioActivity.kt" to 1, "main/ShareJobRows.kt" to 2, "main/ShareImportService.kt" to 1),
            uses("\\bShareImportRuntime(\\.|::)(start|resume|retry)\\b"),
        )
    }

    // The rows resume and retry, so whoever runs a row action can start the service too.
    @Test fun `a shared file row acts only from the Home and Notes screens`() {
        assertEquals(mapOf("main/HomeScreen.kt" to 1, "main/HistoryScreen.kt" to 1), uses("\\bShareJobRows(\\.|::)perform\\b"))
    }
}
