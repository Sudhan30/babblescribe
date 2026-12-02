package dev.sudharsana.babbleflow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import java.util.UUID

/**
 * Debug only: feeds the bundled fixture (`share-import-fixture.ogg`, a short Opus in Ogg file) through [ShareJobs] and the import service, so the runner can
 * be exercised on the phone before the share entry exists (share audio PR 4). It does what the share screen will do after Start: stage the bytes encrypted,
 * add one job, ask the service to run.
 *
 *     adb shell am broadcast -n <package>/dev.sudharsana.babbleflow.ShareImportDebugReceiver --es destination no_cloud --es language en
 *
 * `destination` is `no_cloud` (the default) or `flow`; `language` is a language code (the default is `en`). Keep BabbleScribe open on the screen while
 * you send it: Android refuses to start a foreground service from the background. The result goes to logcat (tag `ShareImportDebug`) and nothing else is
 * read or written: the fixture comes from the app's own assets, never from a path in the intent. The manifest entry exists only in the debug source set
 * (src/debug is never in a release APK), is guarded by the DUMP permission (the adb shell holds it; ordinary apps cannot get it), and the receiver also
 * checks [ApplicationInfo.FLAG_DEBUGGABLE].
 */
class ShareImportDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val destination = ShareDestination.parse(intent.getStringExtra("destination") ?: ShareDestination.NO_CLOUD.wire)
            ?: run { Log.i(TAG, "refused: destination must be no_cloud or flow"); return }
        val language = (intent.getStringExtra("language") ?: "en").takeIf { Regex("[a-z]{2,3}(-[A-Za-z]{2,4})?").matches(it) }
            ?: run { Log.i(TAG, "refused: language must be a language code"); return }
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                val id = UUID.randomUUID().toString()
                val staged = app.assets.open(FIXTURE).use { ImportStaging.android(app).write(id, it) }
                if (staged !is StageResult.Staged) { Log.i(TAG, "refused: could not stage the fixture ($staged)"); return@Thread }
                val added = ShareJobs.get(app).add(ShareJob(id, destination, language, System.currentTimeMillis(), historyEpoch = TranscriptRepository.get(app).policy().epoch))
                if (!added) { runCatching { ImportStaging.android(app).delete(id) }; Log.i(TAG, "refused: the queue is full"); return@Thread }
                val refused = ShareImportRuntime.start(app)
                Log.i(TAG, if (refused == null) "queued job, destination=${destination.wire}, language=$language" else "queued job but the service did not start: $refused")
            } catch (e: Exception) {
                Log.i(TAG, "failed: ${e.javaClass.simpleName}")
            } finally { pending.finish() }
        }.start()
    }

    private companion object {
        const val TAG = "ShareImportDebug"
        const val FIXTURE = "share-import-fixture.ogg"
    }
}
