package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The tab row directly above the note text: Original and the languages the user keeps ("English ✦").
 * A language tab shows a polished version of the note written in that language. Tapping a tab that has no saved version only opens a panel
 * that says where the note would go and which connection and model would write it; the panel's button is what runs it, with the user's
 * writing connection ([RewriteRun], so every rewrite gate holds: Private session and Phone and my server only refuse cloud, usage is logged,
 * no text is logged). The result is kept as a `rewrite` version filed under [PolishedIn.styleId], so later taps just switch to it. Switching versions is
 * [TranscriptRepository.useVersion], with the same "Switch version?" question as the Versions list when the editor has unsaved changes.
 * The row never changes a version other than by those calls, and Original is always the version the language version was made from.
 *
 * The row is drawn only for a person who uses it: while a language tab is kept or the note shows a language version. A note of someone who never
 * picked a language has no row at all (this composable then draws nothing, so nothing under the title takes room). The way in is the Tools sheet's
 * "Polish and write in a language you choose" row: it opens [LanguageSheet] on the note page and hands the pick here as [picked]. A pick only saves
 * the tab and opens the "no version yet" panel; the panel's button is the one thing that sends, as before.
 * Whether the row is drawn is known on the first frame: a note that shows a language version is read as one row from the repository ([TranscriptRepository.activeVersionNow]) before the page's own
 * load lands, so opening a note never makes the row appear later and push the text down, and the page saves no tab for it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PolishedInTabs(
    c: Context, history: TranscriptRepository, noteId: String, editorText: String,
    /** The note page's text as last saved. It moves with every save and switch of the page, before [history] is read again here. */
    savedText: String,
    busy: Boolean, onBusy: (Boolean) -> Unit, onShown: (String) -> Unit, onMessage: (String) -> Unit, privateSession: Boolean = false,
    /** The note's source. On a `shared_local` note a send to a cloud connection asks first (design share-audio-in, Q5). */
    source: String = "studio",
    /** The language chosen in the Tools sheet's language list, handed over once; [onPickHandled] clears it. */
    picked: String? = null, onPickHandled: () -> Unit = {},
    /** The note's active version id when known from the page's initial entry, so a note with no active version skips the read. */
    activeVersionId: String? = null,
) {
    val confirm = rememberSendConfirm(noteId)
    val scope = rememberCoroutineScope()
    var tabs by remember { mutableStateOf(PolishedIn.tabs(c.appPrefs())) }
    var running by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    // True while the status is the "Stopped" line that follows a cancelled run (a flag, so the check never depends on the language's wording).
    var stopped by remember { mutableStateOf(false) }
    // A save or a switch while the Send line waits changes what was asked about, so the question is dropped and the person taps again.
    LaunchedEffect(savedText) { confirm.pending = null }
    // The language whose "no version yet" panel is open: opening it sends nothing.
    var offered by remember(noteId) { mutableStateOf<String?>(null) }
    var changing by remember { mutableStateOf(false) }
    // Bumped when the writing connection changes, so the plans (and the panel's connection and model) are read again.
    var routeVersion by remember { mutableStateOf(0) }
    // The connection that wrote a version made in this session; a saved version keeps its model but not the connection's name.
    val madeWith = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    var asking by remember { mutableStateOf<(() -> Unit)?>(null) }
    // One change at a time: set before anything is launched, so two taps in one frame send once.
    val guard = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    // What is saved is read from the repository together with the versions, so both always describe the same moment.
    val revision by history.changes.collectAsState()
    var saved by remember(noteId) { mutableStateOf<TranscriptEntry?>(null) }
    var versions by remember(noteId) { mutableStateOf<List<NoteVersion>>(emptyList()) }
    // The history revision [saved] and [versions] were read at. While it is behind, they describe the note as it was, so the tabs take no tap.
    var readAt by remember(noteId) { mutableStateOf(-1L) }
    // One load at a time, so a later one always reads later state and an older read never lands over a newer one.
    val loading = remember(noteId) { Mutex() }
    suspend fun load() = loading.withLock {
        val at = history.changes.value
        // A failed read keeps what was there and still moves [readAt] on, so it cannot leave the tabs off; the next change reads again.
        val now = runCatching { history.entry(noteId) }.getOrElse { if (it is CancellationException) throw it else saved }
        val list = runCatching { history.versionsOf(noteId) }.getOrElse { if (it is CancellationException) throw it else emptyList() }
        saved = now; versions = list; readAt = at
    }
    LaunchedEffect(noteId, revision) { load() }
    // A switch or a run of this row reads what it wrote before it unlocks the row: the read above lands later, and until then the tabs would
    // act on the note as it was. Not cancellable, so a cancelled run reads it too. A failed read never keeps the lock.
    suspend fun loadBeforeUnlock() { withContext(NonCancellable) { runCatching { load() } } }
    val byId = remember(versions) { versions.associateBy { it.id } }
    val active = byId[saved?.activeVersionId]
    fun codeOf(v: NoteVersion?) = v?.takeIf { it.kind == VersionKind.REWRITE }?.let { PolishedIn.codeOf(it.style) }
    // Before the first load, the language of the shown version is read directly (one row, no history or version store lock), so the row is there on the first frame
    // when it belongs there and a note that is merely opened never moves its text. Skipped when no tab is saved and activeVersionId is null.
    val firstCode = remember(noteId, activeVersionId) {
        if (tabs.isEmpty() && activeVersionId != null) codeOf(runCatching { history.activeVersionNow(noteId, activeVersionId) }.getOrNull())
        else null
    }
    val activeCode = if (saved == null) firstCode else codeOf(active)
    /** The version a language version was made from: its parent chain up to the first version that is not a language version. */
    fun originOf(v: NoteVersion?): NoteVersion? {
        var now = v
        var steps = 0
        while (now != null && codeOf(now) != null && steps++ < 20) now = now.parent?.let { byId[it] }
        return now
    }
    val original = originOf(active) ?: versions.firstOrNull { codeOf(it) == null }
    fun cached(code: String): NoteVersion? =
        if (original == null) null
        else versions.filter { codeOf(it) == code && originOf(it)?.id == original.id }.maxByOrNull { it.createdAt }
    val shownTabs = if (activeCode != null && activeCode !in tabs) tabs + activeCode else tabs
    val locked = busy || running != null
    val tabsReady = !locked && readAt == revision
    // Read through state, so a question kept for later (the Send line) sees the editor as it is when it is answered.
    val editorNow by rememberUpdatedState(editorText)
    val savedNow by rememberUpdatedState(savedText)
    // Drawn only while a language tab is kept or the note shows a language version.
    val rowShown = shownTabs.isNotEmpty()
    // The panel shows only while the language still has no saved version.
    val viewing = offered?.takeIf { it != activeCode && cached(it) == null }
    // A language chosen in the Tools sheet: the tab is saved and, with no version yet, the panel opens. Nothing is sent here; the panel's button sends.
    LaunchedEffect(picked) {
        val code = picked ?: return@LaunchedEffect
        tabs = PolishedIn.picked(tabs, code).also { PolishedIn.saveTabs(c.appPrefs(), it) }
        if (code != activeCode && cached(code) == null) offered = code
        onPickHandled()
    }
    // Where the note would go, read before any tap (off the main thread), for every tab, and again at send time.
    val plans by produceState<Map<String, RewritePlan>?>(null, revision, privateSession, shownTabs, routeVersion) {
        value = null
        value = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { shownTabs.associateWith { RewriteRun.plan(c, PolishedIn.FORMAT, privateSession, it) } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { shownTabs.associateWith { RewritePlan.Refused(RewriteRun.PLAN_FAILED) } }
    }
    fun lineOf(code: String?): String? = when (val plan = plans?.get(code ?: return null)) {
        is RewritePlan.Ready -> plan.line
        is RewritePlan.Refused -> userText(c, plan.reason)
        null -> null
    }

    fun doSwitch(target: NoteVersion) {
        if (!guard.compareAndSet(false, true)) return
        scope.launch {
            onBusy(true)
            runCatching { history.useVersion(noteId, target.id) }
                .onSuccess { next ->
                    if (next != null) { onShown(next.text); status = ""; onMessage(c.getString(R.string.lo_pit_now_using, versionKindLabel(c, target, versions).lowercase())) }
                    else onMessage(c.getString(R.string.lo_pit_version_gone))
                }
                .onFailure { onMessage(if (it is VersionKeepException) userText(c, VersionKeepException.MESSAGE) else c.getString(R.string.lo_pit_switch_failed)) }
            loadBeforeUnlock()
            onBusy(false); guard.set(false)
        }
    }

    fun launchGenerate(code: String, language: PolishedIn.Language, plan: RewritePlan.Ready, shown: String) {
        if (!guard.compareAndSet(false, true)) return
        job = scope.launch {
            running = code; onBusy(true); stopped = false; status = c.getString(R.string.lo_pit_running, language.native, shown)
            try {
                if (!c.appPrefs().getBoolean("save_history", true)) { status = c.getString(R.string.lo_pit_history_off); return@launch }
                // The run reads the original words and changes nothing until it has an answer, so Cancel leaves the note exactly as it was.
                val from = if (activeCode != null) (original ?: run { status = c.getString(R.string.lo_pit_version_gone); return@launch }) else null
                val sent = from?.text ?: history.entry(noteId)?.text ?: return@launch
                val result = RewriteRun.run(c, PolishedIn.FORMAT, sent, privateSession, shown, code)
                val after = result.after
                if (result.keepable && after != null) {
                    // A note that shows another language version goes back to its original now, so the new version is made from it.
                    // Every exit from here on leaves the editor showing the saved note, so a Save never stores a stale language text as an edit.
                    if (from != null) history.useVersion(noteId, from.id)?.let { onShown(it.text) }
                    val base = history.entry(noteId)?.let { DraftBase(it.text, it.original, history.policy().epoch) } ?: return@launch
                    if (base.text.trim() != result.before) { status = c.getString(R.string.lo_pit_note_changed); return@launch }
                    val kept = history.keepRewrite(noteId, after, result.style, result.model, NoteLabels.hash(base.text), NoteLabels.hash(base.raw), base.epoch)
                    if (kept != null) {
                        onShown(kept.text); status = ""; offered = null
                        kept.activeVersionId?.let { id -> if (plan.connection.isNotBlank()) madeWith[id] = plan.connection }
                        tabs = PolishedIn.picked(tabs, code).also { PolishedIn.saveTabs(c.appPrefs(), it) }
                    } else status = c.getString(R.string.lo_pit_note_changed)
                } else status = userText(c, result.line)
            } catch (e: CancellationException) {
                status = c.getString(R.string.lo_pit_stopped); stopped = true; throw e
            } catch (e: VersionKeepException) { status = userText(c, VersionKeepException.MESSAGE) }
            catch (e: Exception) { status = c.getString(R.string.recordings_action_failed) }
            finally { loadBeforeUnlock(); running = null; job = null; onBusy(false); guard.set(false) }
        }
    }

    fun generate(code: String) {
        val language = PolishedIn.language(code) ?: return
        // The line the user saw before the tap; a route that has moved since sends nothing (the run checks it again).
        val plan = plans?.get(code) ?: return
        if (plan is RewritePlan.Refused) { stopped = false; status = userText(c, plan.reason); return }
        val shown = (plan as RewritePlan.Ready).line
        // Text typed while the Send line waits was not part of what the tap agreed to replace, so it is asked about at Send.
        val agreed = editorText
        confirm.gate(source, plan.cloud) {
            val run = { launchGenerate(code, language, plan, shown) }
            if (editorNow != agreed && editorNow != savedNow) asking = run else run()
        }
    }

    /** Whether the row may act now. It reads the live revision, not the composed one: a write may have landed since this frame. */
    fun fresh() = !locked && readAt == history.changes.value

    /** A change of what the editor shows asks first when the editor holds text that was not saved. */
    fun guarded(action: () -> Unit) { if (editorText != savedText) asking = action else action() }

    fun select(code: String?) {
        if (!fresh()) return
        if (running == null) { status = ""; stopped = false }
        if (code == null) {
            offered = null
            if (activeCode == null) return
            val target = original ?: return
            guarded { doSwitch(target) }
        } else {
            val hit = cached(code)
            if (code == activeCode) { offered = null; return }
            // Viewing a language that has no version only opens the panel; the panel's button is what sends.
            if (hit == null) offered = code else { offered = null; guarded { doSwitch(hit) } }
        }
    }

    if (rowShown) Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        FlowRow(
            Modifier.fillMaxWidth().testTag("polish-tabs").selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s4),
        ) {
            PolishTab(originalTabLabel(c, original, versions), activeCode == null && viewing == null, tabsReady, "tab-original", onClick = { select(null) })
            shownTabs.forEach { code ->
                val language = PolishedIn.language(code) ?: return@forEach
                PolishTab(
                    language.native + " ✦", if (viewing != null) viewing == code else activeCode == code, tabsReady, "tab-lang-$code",
                    description = stringResource(R.string.polish_tab_description, language.native), onClick = { select(code) },
                    onLongClick = {
                        if (!locked && code != activeCode) {
                            if (offered == code) offered = null
                            tabs = tabs.filter { it != code }.also { PolishedIn.saveTabs(c.appPrefs(), it) }
                        }
                    },
                )
            }
        }
        if (running != null) {
            AppProgress(Modifier.fillMaxWidth().testTag("polish-progress"))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f).testTag("polish-status"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextAction({ job?.cancel() }, Modifier.testTag("polish-cancel")) { Text(stringResource(R.string.cancel)) }
            }
        } else {
            if (status.isNotBlank() && !(activeCode != null && stopped)) {
                Text(status, Modifier.testTag("polish-status"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (activeCode != null && viewing == null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        resultLine(c, PolishedIn.language(activeCode)?.native.orEmpty(), active?.polish?.model.orEmpty(), active?.id?.let { madeWith[it] }.orEmpty()),
                        Modifier.weight(1f).testTag("polish-status"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextAction({ if (fresh()) guarded { generate(activeCode) } }, Modifier.testTag("polish-again"), enabled = tabsReady && plans?.get(activeCode) is RewritePlan.Ready) { Text(stringResource(R.string.polish_again)) }
                }
            }
            viewing?.let { code ->
                PolishedIn.language(code)?.let { language ->
                    OfferPanel(
                        language.native, plans?.get(code), !tabsReady,
                        onChange = { if (!locked) changing = true },
                        onRun = { if (fresh()) guarded { generate(code) } },
                    )
                }
            }
            // Where Polish again sends the note, before that tap. A tab with no version has its own panel instead.
            if (viewing == null) activeCode?.let { next ->
                lineOf(next)?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        if (plans?.get(next) is RewritePlan.Ready) stringResource(R.string.polish_tab_route_line, it) else it, Modifier.testTag("polish-line"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    SendConfirmLine(confirm)

    if (changing) {
        val choice = remember { WritingChoices.load(c) }
        WritingConnectionChooser(
            c, choice?.target.orEmpty(), choice?.model.orEmpty(),
            onSave = { picked ->
                runCatching { WritingChoices.save(c, picked) }.onFailure { onMessage(writingSaveProblem(c, it)) }
                routeVersion++
            },
            onDismiss = { changing = false },
        )
    }
    asking?.let { action ->
        AdaptiveAlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.polish_switch_title)) },
            text = { Text(stringResource(R.string.polish_switch_body)) },
            confirmButton = { TextButton({ asking = null; action() }, Modifier.testTag("polish-switch-confirm")) { Text(stringResource(R.string.note_switch_use)) } },
            dismissButton = { TextButton({ asking = null }, Modifier.testTag("polish-switch-keep")) { Text(stringResource(R.string.note_unsaved_keep)) } }, protectTaps = true
        )
    }
}

/** One tab: plain words, the chosen one inked with an accent underline, as in the other choice rows. A long press is the remove gesture. */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun PolishTab(
    label: String, chosen: Boolean, enabled: Boolean, tag: String, description: String? = null, onClick: () -> Unit, onLongClick: (() -> Unit)? = null,
) {
    val accent = MaterialTheme.colorScheme.primary
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).testTag(tag)
            .semantics(mergeDescendants = true) {
                role = Role.Tab; selected = chosen
                description?.let { contentDescription = it }
            }
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            Modifier.drawBehind {
                if (chosen) {
                    val y = size.height - 1.dp.toPx()
                    drawLine(accent, Offset(0f, y), Offset(size.width, y), 2.dp.toPx())
                }
            }.padding(vertical = Spacing.s8),
            style = MaterialTheme.typography.labelLarge,
            color = if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * What a failed save of the writing choice says. [WritingChoices.save] throws the app's own English sentences, and only "Choose a model" has a
 * resource in the phone's language, so that one goes through [userText] and every other failure shows the fixed "Check your settings", never an exception's own text.
 */
internal fun writingSaveProblem(c: Context, failure: Throwable): String =
    if (failure is IllegalArgumentException && failure.message == WritingChoice.CHOOSE_MODEL) userText(c, WritingChoice.CHOOSE_MODEL)
    else c.getString(R.string.settings_writing_check)

/**
 * The label of the tab that shows the note without a language version. It says "Original" only while the note still holds the words as first saved;
 * once the user edited them, or they were polished or made concise, the tab names that version ("Your edit", "Polished") so it never calls changed text original.
 */
internal fun originalTabLabel(c: Context, origin: NoteVersion?, versions: List<NoteVersion>): String =
    if (origin == null || origin.baseline) c.getString(R.string.polish_tab_original) else versionKindLabel(c, origin, versions)

/** The language list: a search field and every language in its own name. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable internal fun LanguageSheet(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = PolishedIn.LANGUAGES.filter { PolishedIn.matches(it, query) }
    // The list scrolls itself (a lazy list with a bounded height), so the sheet does not scroll its body as well.
    AppSheet(onDismiss, Modifier.testTag("polish-sheet"), title = stringResource(R.string.polish_add_language), scrollBody = false, protectTaps = true) {
        FormField(stringResource(R.string.polish_search_languages), query, { query = it }, Modifier.fillMaxWidth().testTag("polish-search"))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
            items(shown, key = { it.code }) { language ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("polish-lang-${language.code}")
                        .combinedClickable(onClick = { onPick(language.code) }).padding(vertical = Spacing.s8),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s12),
                ) {
                    Text(language.native, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    if (language.english != language.native) {
                        Text(language.english, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** "Polished in English by gpt-x · Name" (the language in its own name); a saved version has its model but not the connection's name, so that part can be missing. */
internal fun resultLine(c: Context, language: String, model: String, connection: String): String {
    val by = listOf(model.trim(), connection.trim()).filter { it.isNotEmpty() }.joinToString(" · ")
    return if (by.isEmpty()) c.getString(R.string.polish_result_line, language) else c.getString(R.string.polish_result_line_by, language, by)
}

/**
 * What a language tab with no saved version shows instead of running: what is missing, where the note would go, which connection and model
 * would write it, and one button. A refusal shows its reason and no button.
 */
@Composable private fun OfferPanel(language: String, plan: RewritePlan?, locked: Boolean, onChange: () -> Unit, onRun: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = Spacing.s8).testTag("polish-offer"), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        Text(stringResource(R.string.polish_offer_title, language), Modifier.testTag("polish-offer-title"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        when (plan) {
            null -> Text(stringResource(R.string.polish_offer_checking), Modifier.testTag("polish-offer-checking"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            is RewritePlan.Refused -> {
                Text(userText(LocalContext.current, plan.reason), Modifier.testTag("polish-offer-refused"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextAction(onChange, Modifier.testTag("polish-offer-change")) { Text(stringResource(R.string.tt_change)) }
            }
            is RewritePlan.Ready -> {
                Text(plan.line, Modifier.testTag("polish-line"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (plan.useServer) stringResource(R.string.polish_offer_server) else stringResource(R.string.polish_offer_connection, listOf(plan.connection, plan.model).filter { it.isNotBlank() }.joinToString(" · ")),
                        Modifier.weight(1f).testTag("polish-offer-uses"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextAction(onChange, Modifier.testTag("polish-offer-change")) { Text(stringResource(R.string.tt_change)) }
                }
                PrimaryButton(stringResource(R.string.polish_offer_run, language), onRun, Modifier.testTag("polish-offer-run"), enabled = !locked)
            }
        }
    }
}
