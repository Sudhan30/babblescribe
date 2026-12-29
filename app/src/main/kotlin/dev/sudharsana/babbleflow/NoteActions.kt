package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import dev.sudharsana.babbleflow.ui.components.ActionChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceTabs
import dev.sudharsana.babbleflow.ui.components.documentBodyStyle
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Why the tidy chips cannot run now, or null when they can. An empty string means the answer is still being read, so the chips wait
 * without a reason. The editor must match the saved note, because a chip always runs on the saved text.
 */
internal fun tidyBlock(c:Context,editorText:String,savedText:String,plan:SamplePlan?):String? = when {
    savedText.isBlank()->userText(c,TidyRun.NOTHING_TO_TIDY)
    savedText.trim().length>TidyRun.MAX_CHARS->userText(c,TidyRun.TOO_BIG)
    editorText!=savedText->c.getString(R.string.na_save_first)
    plan==null->""
    plan is SamplePlan.Refused->userText(c,plan.reason)
    else->null
}

/** The same for the Rewrite chips, whose plan is a [RewritePlan]. */
internal fun rewriteBlock(c:Context,editorText:String,savedText:String,plan:RewritePlan?):String? = when {
    savedText.isBlank()->userText(c,TidyRun.NOTHING_TO_TIDY)
    savedText.trim().length>TidyRun.MAX_CHARS->userText(c,TidyRun.TOO_BIG)
    editorText!=savedText->c.getString(R.string.na_save_first)
    plan==null->""
    plan is RewritePlan.Refused->userText(c,plan.reason)
    else->null
}

/** "48 to 31 words". */
internal fun wordCountLine(c:Context,before:String,after:String)=c.getString(R.string.na_word_count_line,TranscriptWords.count(before),wordsLabel(c,TranscriptWords.count(after)))

/**
 * ADR-010 H4: the "Keep my words" chips of a saved note (Fix punctuation, Polish). A chip runs on the saved text through polishing step 1,
 * opens a review with After and Before, and changes nothing until Keep. [busy] is the screen's one flag for Save, As recognised and these
 * chips (the page also counts the lane's claim in it). Results (a kept text, a message) land in the state; the note page applies them with [ApplyToolResults].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun NoteTidyActions(
    c:Context,history:TranscriptRepository,noteId:String,savedText:String,editorText:String,
    busy:Boolean,
    privateSession:Boolean=false,leadingChip:@Composable () -> Unit = {},
    /** The note page's state, so a running chip and its review outlive these controls. Null keeps the work local to this composable. */
    tools:NoteToolsState?=null,
    /** The note's source. On a `shared_local` note a send to a cloud connection asks first (design share-audio-in, Q5). */
    source:String="studio",
    /** Hides the review without dropping its result, so the person can reach Save. */
    onLeaveReview:()->Unit={},
) {
    val liveEditor by rememberUpdatedState(editorText)
    val liveSaved by rememberUpdatedState(savedText)
    val confirm=rememberSendConfirm(noteId)
    val localTools=rememberLocalToolsState()
    val toolsState=tools ?: localTools
    val lane=toolsState.tidy
    val revision by history.changes.collectAsState()
    // The plan reads the flow and keys, so it is read off the main thread. Until it answers the chips stay disabled.
    val plan by produceState<SamplePlan?>(null,savedText,revision,privateSession) {
        value=null
        value=try {withContext(Dispatchers.IO) {TidyRun.plan(c,PolishStyles.LIGHT,privateSession)}}
        catch(e:CancellationException) {throw e}
        catch(e:Exception) {SamplePlan.Refused(TidyRun.PLAN_FAILED)}
    }
    // The lane is the one guard for the whole screen's taps: it is claimed before anything is launched, so a double tap cannot send twice.
    val running=lane.busy
    val review=lane.preview
    val rewritePlans by produceState<Map<String,RewritePlan>?>(null,savedText,revision,privateSession) {
        value=null
        value=try {withContext(Dispatchers.IO) {RewriteRun.FORMATS.associateWith {RewriteRun.plan(c,it,privateSession)}}}
        catch(e:CancellationException) {throw e}
        catch(e:Exception) {RewriteRun.FORMATS.associateWith {RewritePlan.Refused(RewriteRun.PLAN_FAILED)}}
    }
    val block=tidyBlock(c,editorText,savedText,plan)
    val concise=DraftFormat.CONCISE.id;val summary=DraftFormat.SUMMARY.id
    val conciseBlock=rewriteBlock(c,editorText,savedText,rewritePlans?.get(concise))
    val summaryBlock=rewriteBlock(c,editorText,savedText,rewritePlans?.get(summary))
    /** One run at a time for the whole screen. Everything the run is made from is read once, here: a note that changes meanwhile cannot be kept over. */
    fun launchRun(run:suspend (base:DraftBase,language:String)->TidyResult) {
        if(busy || running)return
        // The lane is claimed on the tap, before the job starts; the page reads it as work in progress. Results go into the state, never into a callback.
        lane.launch {
            try {
                val base=withContext(Dispatchers.IO) {history.entry(noteId)?.let {DraftBase(it.text,it.original,history.policy().epoch)}}
                if(base==null || base.text!=editorText) {lane.message=c.getString(R.string.na_save_first);return@launch}
                val language=withContext(Dispatchers.IO) {history.entry(noteId)?.reportedLanguage} ?: "auto"
                val result=withContext(Dispatchers.IO) {run(base,language)}
                currentCoroutineContext().ensureActive()
                lane.preview=TidyReview(result,base)
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {lane.message=c.applicationContext.getString(R.string.recordings_action_failed)}
        }
    }
    // The job outlives this composable, so it gets the application context, never the Activity.
    val appContext=c.applicationContext
    fun start(styleId:String) {
        val ready=plan as? SamplePlan.Ready
        val shown=ready?.let {TidyRun.destination(it.route)}
        confirm.gate(source,SharedNoteSend.cloudName(ready?.route)) {
            launchRun {base,language->TidyRun.run(appContext,styleId,base.text,privateSession,language=language,epoch=base.epoch,expectedDestination=shown)}
        }
    }
    fun startRewrite(format:String) {
        val ready=rewritePlans?.get(format) as? RewritePlan.Ready
        val shown=ready?.line
        confirm.gate(source,ready?.cloud) {launchRun {base,_->RewriteRun.run(appContext,format,base.text,privateSession,expectedDestination=shown)}}
    }
    Column(verticalArrangement=Arrangement.spacedBy(Spacing.s8)) {
        Text(c.getString(R.string.na_keep_my_words),style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(Spacing.s8)) {
            leadingChip()
            ActionChip({start(PolishStyles.LIGHT)},{Text(c.getString(R.string.na_fix_punctuation))},Modifier.testTag("tidy-light"),enabled=!busy && !running && block==null)
            ActionChip({start(PolishStyles.POLISHED)},{Text(c.getString(R.string.na_polish))},Modifier.testTag("tidy-polished"),enabled=!busy && !running && block==null)
        }
        // One line under the group: where the words go, or why the chips are off.
        val line=when {
            running->c.getString(R.string.na_working)
            block!=null->userText(c,block)
            else->(plan as SamplePlan.Ready).let {c.getString(R.string.na_fix_polish_line,userText(c,TidyRun.destination(it.route)))}
        }
        if(line.isNotBlank())Text(line,Modifier.testTag("tidy-line"),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        // The column already adds s8; s16 more makes the 24 (Spacing.section) break every section has, whatever hint sits above.
        Text(c.getString(R.string.na_rewrite),Modifier.padding(top=Spacing.s16),style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(Spacing.s8)) {
            ActionChip({startRewrite(concise)},{Text(c.getString(R.string.na_make_concise))},Modifier.testTag("rewrite-concise"),enabled=!busy && !running && conciseBlock==null)
            ActionChip({startRewrite(summary)},{Text(c.getString(R.string.na_summarize))},Modifier.testTag("rewrite-summary"),enabled=!busy && !running && summaryBlock==null)
        }
        // The destination of the group, plus why a single chip is off when the other is not.
        val ready=(rewritePlans?.get(summary) as? RewritePlan.Ready) ?: (rewritePlans?.get(concise) as? RewritePlan.Ready)
        val rewriteLine=when {
            running->""
            conciseBlock!=null && summaryBlock!=null->userText(c,conciseBlock.ifBlank {summaryBlock})
            else->listOfNotNull(
                ready?.let {c.getString(R.string.na_concise_summarize_line,userText(c,it.line))},
                conciseBlock?.takeIf {it.isNotBlank()}?.let {c.getString(R.string.na_concise_line,userText(c,it))},
                summaryBlock?.takeIf {it.isNotBlank()}?.let {c.getString(R.string.na_summarize_line,userText(c,it))},
            ).joinToString(" ")
        }
        if(rewriteLine.isNotBlank())Text(rewriteLine,Modifier.testTag("rewrite-line"),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        SendConfirmLine(confirm)
        if(running)AppProgress(Modifier.fillMaxWidth())
    }
    review?.let {r->
        val after=r.result.after
        // Keep replaces the editor text. Typing that is not saved would be lost for good, so it is read live, not only the stored note.
        fun unsaved()=r.result.keepable && liveEditor!=liveSaved && liveEditor!=r.base.text
        // The note was saved with other words since the run: keeping is refused, and the result stays on screen until the person closes it.
        fun noteMoved()=r.result.keepable && !unsaved() && liveSaved!=r.base.text
        AdaptiveAlertDialog(
            protectTaps = true,
            onDismissRequest={
                if(!busy) {
                    if(unsaved()) {lane.message=appContext.getString(R.string.na_save_first);onLeaveReview()}
                    else lane.preview=null
                }
            },
            title={Text(c.getString(if(r.result.keepable)R.string.na_review_result else R.string.na_nothing_to_keep))},
            text={
                Column(verticalArrangement=Arrangement.spacedBy(Spacing.s8)) {
                    if(after!=null) {
                        ChoiceTabs(listOf("after" to c.getString(R.string.na_after),"before" to c.getString(R.string.na_before)),selected=r.tab,onSelect={r.tab=it})
                        Text(wordCountLine(c,r.result.before,after),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer(Modifier.fillMaxWidth().heightIn(max=360.dp).verticalScroll(rememberScrollState())) {
                            Text(if(r.tab=="after")after else r.result.before,Modifier.testTag("tidy-preview"),style=documentBodyStyle())
                        }
                    }
                    Text(userText(c,r.result.line),Modifier.testTag("tidy-verdict"),style=MaterialTheme.typography.bodyMedium)
                    r.result.partial?.let {Text(userText(c,it),Modifier.testTag("tidy-partial"),style=MaterialTheme.typography.bodyMedium)}
                    val held=when {
                        busy->null
                        unsaved()->R.string.na_save_first
                        noteMoved()->R.string.na_note_changed
                        else->null
                    }
                    held?.let {Text(c.getString(it),Modifier.testTag("tidy-held"),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.error)}
                    if(r.result.destination.isNotBlank())Text(userText(c,r.result.destination),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton={
                if(r.result.keepable && after!=null) TextButton({
                    if(busy || unsaved() || noteMoved())return@TextButton
                    // Claims the lane without showing the working line: a Keep is quick and the review already covers the screen.
                    lane.launch(showsBusy=false) {
                        try {
                            val kept=history.keepRewrite(noteId,after,r.result.style,r.result.model,NoteLabels.hash(r.base.text),NoteLabels.hash(r.base.raw),r.base.epoch)
                            if(kept!=null) {toolsState.keptText=kept.text;lane.message=appContext.getString(R.string.na_kept)}
                            else lane.message=appContext.getString(R.string.na_note_changed)
                        } catch(e:CancellationException) {throw e}
                        catch(e:VersionKeepException) {lane.message=appContext.getString(R.string.tdy_keep_failed)}
                        catch(e:Exception) {lane.message=appContext.getString(R.string.na_keep_failed)}
                        finally {lane.preview=null}
                    }
                },Modifier.testTag("tidy-keep"),enabled=!unsaved() && !noteMoved()) {Text(c.getString(R.string.na_keep))}
            },
            dismissButton={TextButton({if(!busy)lane.preview=null},Modifier.testTag("tidy-discard")) {Text(c.getString(if(r.result.keepable)R.string.na_discard else R.string.na_close))}},
        )
    }
}
