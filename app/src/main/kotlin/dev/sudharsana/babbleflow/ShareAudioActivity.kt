package dev.sudharsana.babbleflow

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.appearanceIsDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * The Share menu target for audio (design share-audio-in, section 1). It is declared once and reached only through the `ShareAudioEntry` alias, which
 * holds the intent filters and is switched on per build (`bool/share_audio_enabled`); the activity itself is not exported.
 *
 * Any app on the phone can send this screen an intent, so everything in it is untrusted. Before any file is read it refuses a link that is not
 * `content://`, a link that names BabbleScribe's own provider, a share while Save notes in history is off, and a full queue. It reads nothing about a
 * file before the user taps Start (only the size and length the sending app reports). After Start each file is copied, encrypted, into import staging
 * while the read permission is still valid, then added to [ShareJobs]; the service decodes and transcribes in the background.
 *
 * No file name, link or text is ever logged or stored here: the messages are fixed sentences.
 */
class ShareAudioActivity : ComponentActivity() {
    private sealed interface Screen {
        object Loading : Screen
        class Sheet(val uris: List<Uri>, val sizes: List<Long>, val notFitting: Int, val totalMs: Long?) : Screen
        /** A fixed sentence, with an optional button. [openNote] is the note to open, [openSettings] the history setting. */
        class Notice(@StringRes val message: Int, val openNote: String? = null, val openSettings: Boolean = false, @StringRes val title: Int = R.string.share_refused_title) : Screen
    }

    private var screen by mutableStateOf<Screen>(Screen.Loading)
    private var working by mutableStateOf(false)
    /** True from the moment the system notification dialog is launched until the user answers it. */
    private var permissionPending = false
    /** The share is done and the screen wants to close, but the system dialog is still open. */
    private var finishWhenAnswered = false
    /** The staging goes on while the dialog is open; only the closing of this screen waits for the answer, so the dialog is never torn down. */
    private val notificationPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { onNotificationAnswered() }

    /** The permission dialog was answered (granted or refused): close now if the share was already waiting for it. */
    @androidx.annotation.VisibleForTesting internal fun onNotificationAnswered() {
        permissionPending = false
        if (finishWhenAnswered) { finishWhenAnswered = false; finish() }
    }

    /** Closes the screen, or waits for the permission answer first when the system dialog is open. */
    private fun finishAfterPermission() {
        if (permissionPending) finishWhenAnswered = true else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawBehindSystemBars()
        // Another app's window drawn over this one must not receive the user's taps for it: Start sends audio.
        window.decorView.filterTouchesWhenObscured = true
        setContent {
            val dark = appearanceIsDark(AppearanceMode.read(this))
            // This activity is not recreated when the phone switches between light and dark, so the bar icons are set again here.
            SideEffect { drawBehindSystemBars() }
            BabbleFlowTheme(dark) {
                when (val s = screen) {
                    Screen.Loading -> Unit
                    is Screen.Sheet -> ShareSheet(this, s.uris.size, s.notFitting, s.totalMs, working, ::start, ::finish, factsFactory?.invoke(this) ?: remember { RealShareFacts(this) })
                    is Screen.Notice -> NoticeDialog(s)
                }
            }
        }
        val checked = ShareEntry.check(ShareEntry.streams(intent), packageName, historyOn(), ShareJobs.get(this).openCount(), callerReader())
        when (checked) {
            is ShareEntry.Checked.Refused -> {
                runCatching { ShareTrouble.record(this, checked.reason.code) }
                screen = Screen.Notice(checked.reason.message, openSettings = checked.reason == ShareRefusal.HISTORY_OFF)
            }
            is ShareEntry.Checked.Ok -> lifecycleScope.launch {
                // Only what the sending app reports (size, length); no file is opened here.
                // A provider that never answers must not keep the sheet from showing: after 3 seconds the size and length are simply unknown.
                val signal = android.os.CancellationSignal()
                val asked = async(Dispatchers.IO) { checked.accepted.map { ContentMeta.read(contentResolver, it, signal) } }
                val metas = withTimeoutOrNull(META_TIMEOUT_MS) { asked.await() } ?: run {
                    // The queries are told to stop, so a silent provider is not left holding a binder thread.
                    signal.cancel(); asked.cancel()
                    checked.accepted.map { ShareMeta(-1L, null) }
                }
                val lengths = metas.map { it.durationMs }
                screen = Screen.Sheet(checked.accepted, metas.map { it.sizeBytes }, checked.notFitting, if (lengths.all { it != null }) lengths.sumOf { it!! } else null)
            }
        }
    }

    private fun historyOn() = appPrefs().getBoolean("save_history", true)

    /**
     * Android 15 and later say who sent the share. A link the sender cannot read itself is refused ([ShareEntry.check]). Where the sender is not known
     * (older Android, or Android does not say) every link passes this test and the other refusals still apply.
     */
    private fun callerReader(): (Uri) -> Boolean {
        if (android.os.Build.VERSION.SDK_INT < 35) return { true }
        val caller = runCatching { initialCaller }.getOrNull() ?: return { true }
        return { uri -> runCatching { caller.checkContentUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED }.getOrDefault(false) }
    }

    @androidx.compose.runtime.Composable private fun NoticeDialog(s: Screen.Notice) {
        EditorialDialog(
            title = getString(s.title), onDismiss = ::finish,
            confirmText = getString(if (s.openSettings) R.string.share_refused_settings else if (s.openNote != null) R.string.share_duplicate_open else R.string.phone_dialog_close),
            onConfirm = {
                when {
                    s.openSettings -> openApp(Routes.MORE, null)
                    s.openNote != null -> openApp(Routes.HISTORY, s.openNote)
                }
                finish()
            },
            dismissText = if (s.openSettings || s.openNote != null) getString(R.string.phone_dialog_close) else null,
        ) { DialogText(getString(s.message)) }
    }

    /** Opens the app. A note id never rides in an intent (MainActivity is exported); it goes through the in process hand off Notes reads. */
    private fun openApp(screenName: String, noteId: String?) {
        runCatching {
            noteId?.let { OpenNote.request(it) }
            try {
                startActivity(Intent(this, MainActivity::class.java).putExtra("screen", screenName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (e: Exception) { OpenNote.take(); throw e }
        }
    }

    /** Start: copy each file into staging, add its job, start the service. Cancelling (the screen closing) keeps the jobs already added and still starts the service for them. */
    private fun start(destination: ShareDestination, language: String) {
        val sheet = screen as? Screen.Sheet ?: return
        if (working) return
        working = true
        ShareChoices.save(appPrefs(), destination, language)
        // Progress, ready and failure notices need this, and a share never needed the microphone. Asked once; a denial is respected.
        if (NotificationAsk.consume(this)) {
            permissionPending = runCatching { notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }.isSuccess
        }
        lifecycleScope.launch {
            val app = applicationContext
            val added = mutableListOf<String>()
            val failures = mutableListOf<IntakeResult>()
            try {
                // The checks run again: Save notes in history, or the queue, may have changed while the sheet was open.
                val again = ShareEntry.check(sheet.uris, packageName, historyOn(), ShareJobs.get(app).openCount(), callerReader())
                if (again is ShareEntry.Checked.Refused) { runCatching { ShareTrouble.record(app, again.reason.code) }; working = false; screen = Screen.Notice(again.reason.message, openSettings = again.reason == ShareRefusal.HISTORY_OFF); return@launch }
                // The privacy switches too: a destination that a switch has since blocked is never sent, whatever the sheet showed a moment ago.
                if (!destinationAllowed(app, destination, language)) { working = false; screen = Screen.Notice(R.string.share_refused_changed); return@launch }
                val intake = (intakeFactory ?: ::realIntake)(app)
                for ((index, uri) in sheet.uris.withIndex()) {
                    ensureActive()
                    when (val result = intake.stage(uri, sheet.sizes.getOrElse(index) { -1L }, destination, language)) {
                        is IntakeResult.Added -> added += result.id
                        else -> { failures += result; if (result is IntakeResult.QueueFull) break }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // One failure shows a fixed message; it never takes the screen down.
                failures += IntakeResult.Failed
            } finally {
                if (added.isNotEmpty()) withContext(NonCancellable) { launchService(app, added) }
            }
            report(added.size, sheet.uris.size + sheet.notFitting, failures)
        }
    }

    private fun destinationAllowed(app: Context, destination: ShareDestination, language: String): Boolean {
        val facts = (factsFactory ?: ::RealShareFacts)(app)
        val options = shareOptions(ShareSheetState(facts.phoneOnly(), facts.phoneAndServerOnly(), facts.hasPairedServer(), facts.phoneCovers(language), destination, null, facts.flowRunnable(language)))
        return if (destination == ShareDestination.NO_CLOUD) options.noCloud.enabled else options.flow.enabled
    }

    private fun launchService(app: Context, ids: List<String>) {
        if (ShareImportRuntime.start(app) == null) return
        // Android refused to start the service: the jobs wait for the user's tap instead of sitting STAGED with nobody to run them.
        val jobs = ShareJobs.get(app)
        ids.forEach { id -> jobs.update(id) { it.copy(state = ShareState.PAUSED_ASK) } }
        runCatching { ShareImportService.postContinueNotice(app) }
        Toast.makeText(app, R.string.share_start_refused, Toast.LENGTH_LONG).show()
    }

    private fun report(added: Int, total: Int, failures: List<IntakeResult>) {
        if (added > 0) {
            Toast.makeText(this, if (added == total) getString(R.string.share_confirm) else getString(R.string.share_confirm_some, added, total), Toast.LENGTH_LONG).show()
            finishAfterPermission()
            return
        }
        working = false
        failures.firstOrNull()?.let { runCatching { ShareTrouble.record(applicationContext, it.troubleCode()) } }
        screen = when (val first = failures.firstOrNull()) {
            is IntakeResult.Duplicate -> Screen.Notice(R.string.share_duplicate_text, openNote = first.noteId, title = R.string.share_duplicate_title)
            IntakeResult.TooLarge -> Screen.Notice(R.string.share_refused_too_large)
            IntakeResult.NoSpace -> Screen.Notice(R.string.share_refused_no_space)
            IntakeResult.Video -> Screen.Notice(R.string.share_refused_video)
            IntakeResult.QueueFull -> Screen.Notice(ShareRefusal.QUEUE_FULL.message)
            else -> Screen.Notice(R.string.share_import_failed_decode)
        }
    }

    companion object {
        private const val META_TIMEOUT_MS = 3_000L
        /** Test seam: builds the intake instead of the real encrypted staging. */
        @Volatile @androidx.annotation.VisibleForTesting internal var intakeFactory: ((Context) -> ShareIntake)? = null
        /** Test seam: the facts the Start re-check reads, instead of the phone's settings. */
        @Volatile @androidx.annotation.VisibleForTesting internal var factsFactory: ((Context) -> ShareFacts)? = null

        private fun realIntake(app: Context): ShareIntake {
            val repo = TranscriptRepository.get(app)
            return ShareIntake(
                staging = ImportStaging.android(app), jobs = ShareJobs.get(app),
                duplicates = ImportDuplicates(File(app.noBackupFilesDir, "import-duplicates.json")),
                open = { uri -> app.contentResolver.openInputStream(uri) },
                typeOf = { uri -> app.contentResolver.getType(uri) },
                noteExists = { id -> repo.entry(id) != null },
                epoch = { repo.policy().epoch },
            )
        }
    }
}
