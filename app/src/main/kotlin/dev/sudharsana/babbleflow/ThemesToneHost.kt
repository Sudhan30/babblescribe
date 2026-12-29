package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import dev.sudharsana.babbleflow.ui.components.NavRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/** What the card needs from saved labels for the notes on screen, worked out off the main thread. */
internal data class ThemesData(val model:ThemesToneModel?,val pending:Int,val failedRows:Int)

internal fun themesData(c:Context,candidates:List<TranscriptEntry>,rows:List<NoteLabel>,zone:ZoneId):ThemesData {
    val byId=rows.filter {it.promptVersion==LabelSets.PROMPT_VERSION}.associateBy {it.noteId}
    val labelled=candidates.mapNotNull {e->byId[e.id]?.takeIf {it.ok}?.let {LabelledNote(e.id,e.createdAt,e.words,it)}}
    val tooShort=candidates.count {!LabelPacking.eligible(it)}
    val model=if(labelled.isEmpty())null else ThemesToneModel(
        ThemeMerge.merge(labelled),ToneSummary.build(labelled,zone),labelProvenance(c,labelled.map {it.label},candidates.size-tooShort,zone),tooShort,null,
    )
    return ThemesData(model,LabelPacking.pending(candidates,byId).size,candidates.count {byId[it.id]?.ok==false})
}

/**
 * Whether to even ask the paired server about labels: only when it is a server this app already talks to, meaning it is an active step in the
 * speech flow or the chosen route for text cleanup. A server that is merely paired is not contacted from Insights.
 */
internal fun labelsEligible(c:Context):Boolean {
    // Under "Phone and my server only" a server on the internet is not asked, as in every other path.
    if(PhoneOnly.isOn(c) || LabelRoute.capture(c)==null)return false
    val inFlow=runCatching {SpeechFlows.load(c).steps.any {it.target==PAIRED_SERVER_ID && it.active}}.getOrDefault(false)
    val cleanup=runCatching {PolishFlows.load(c).let {it.enabled && it.steps.firstOrNull {step -> step.enabled}?.target==PAIRED_SERVER_ID}}.getOrDefault(false)
    return inFlow || cleanup
}

/**
 * The real Themes and tone card. It appears only when the paired server advertises the labels capability; nothing is read until the
 * owner taps. Topics are drawn as plain text only.
 */
@Composable internal fun ThemesToneHost(c:Context,entries:List<TranscriptEntry>,s:InsightStats,zone:ZoneId,navigate:(String)->Unit={}) {
    val repo=remember(c) {TranscriptRepository.get(c)}
    val scope=rememberCoroutineScope()
    var advertised by remember {mutableStateOf(false)}
    LaunchedEffect(Unit) {
        advertised=withContext(Dispatchers.IO) {
            if(!labelsEligible(c))return@withContext false
            val route=LabelRoute.capture(c) ?: return@withContext false
            // An http server is not asked by itself: the card is offered, and the run the person starts finds out.
            UnattendedSync.pairedNeedsTap(c) || LabelsClient(route).advertised()
        }
    }
    if(!advertised)return
    val run by LabelRunController.state.collectAsState()
    val candidates=remember(entries,s) {
        entries.filter {e->TranscriptSource.isOwnVoice(e.source) && s.filter.matches(e) && Instant.ofEpochMilli(e.createdAt).atZone(zone).toLocalDate().let {it>=s.start && it<=s.end}}
    }
    var data by remember {mutableStateOf(ThemesData(null,0,0))}
    LaunchedEffect(candidates,run.done,run.failed,run.phase) {
        data=withContext(Dispatchers.Default) {themesData(c,candidates,repo.sweepLabels(),zone)}
    }
    var openIds by remember {mutableStateOf<List<String>?>(null)}
    ThemesToneCard(
        data.model,onOpenNotes={openIds=it},
        onForget={scope.launch {LabelRunController.forget(repo);data=ThemesData(null,LabelPacking.pending(candidates,emptyMap()).size,0)}},
        run=RunPanel(run,data.pending,data.failedRows,{LabelRunController.start(c,candidates)},{LabelRunController.start(c,candidates)},
            {LabelRunController.cancel()},{scope.launch {repo.clearFailedLabels();LabelRunController.start(c,candidates)}}),
    )
    openIds?.let {ids->
        ThemeNotesDialog(ids,entries.associateBy {e->e.id},{openIds=null}) {e->OpenNote.request(e.id);openIds=null;navigate("history")}
    }
}

/** The notes behind one theme. Each row opens its note (the caller hands the id to History); at most 30 are listed. */
@Composable internal fun ThemeNotesDialog(ids:List<String>,byId:Map<String,TranscriptEntry>,onDone:()->Unit,onOpen:(TranscriptEntry)->Unit) {
    QuietDialog(stringResource(R.string.l10n_set_themes_notes_behind),onDone,stringResource(R.string.l10n_set_themes_done),onDone,dismissLabel=null) {
        Column { ids.take(30).mapNotNull {byId[it]}.forEach {e->NavRow(e.displayTitle.ifBlank {stringResource(R.string.untitled_dictation)},null,{onOpen(e)})} }
        if(ids.size>30)Text(stringResource(R.string.l10n_set_themes_and_more, ids.size-30))
    }
}
