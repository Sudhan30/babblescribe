@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.FlowRow

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.TrendingDown
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.material3.LinearProgressIndicator
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Everything the card shows, computed off the main thread. [previousLabel] names the period the arrows compare with, such as "September". */
data class ThemesToneModel(
    val themes:ThemeResult,val tone:ToneSummary,val provenance:String,val tooShort:Int,val previousLabel:String?,
)

/** Fixture-driven in S1: no run, no network. Reachable only in debug builds with the preference set. */
const val DEBUG_THEMES_KEY="debug_themes_tone_fixtures"
internal fun themesFixturesEnabled(debug:Boolean,prefs:SharedPreferences)=debug && prefs.getBoolean(DEBUG_THEMES_KEY,false)

internal fun notesLabel(c:android.content.Context,n:Int):String=c.resources.getQuantityString(R.plurals.l10n_fin_c_notes_n,n,n)

/** One sentence per row for TalkBack. The visible row shows the same facts in columns. */
internal fun themeSentence(c:android.content.Context,row:ThemeRow,previousLabel:String?):String {
    val before=previousLabel ?: c.getString(R.string.l10n_fin_c_last_period)
    val notes=notesLabel(c,row.noteIds.size)
    val res=when(row.trend) {
        ThemeTrend.UP->R.string.l10n_fin_c_theme_up
        ThemeTrend.DOWN->R.string.l10n_fin_c_theme_down
        ThemeTrend.STEADY->R.string.l10n_fin_c_theme_steady
        null->R.string.l10n_fin_c_theme_none
    }
    return c.getString(res,row.name,row.percent,notes,before)
}

internal fun toneLabel(tone:String)=tone.replaceFirstChar {it.titlecase(Locale.ROOT)}

/** The run controls under the card title. [pending] is how many notes a tap would read now; [failedRows] how many came back unreadable. */
data class RunPanel(
    val state:LabelRunState,val pending:Int,val failedRows:Int,
    val onStart:()->Unit,val onContinue:()->Unit,val onCancel:()->Unit,val onRetryFailed:()->Unit,
)

/** The text a screen reader announces: changes only every 10 percent, so it is not read for every note. */
internal fun progressAnnouncement(c:android.content.Context,state:LabelRunState):String=c.getString(R.string.l10n_fin_c_run_announce,state.percent/10*10)
internal fun progressLabel(c:android.content.Context,state:LabelRunState):String=c.getString(R.string.l10n_fin_c_run_progress,state.done+state.failed,state.total)
internal fun pausedLabel(c:android.content.Context,state:LabelRunState):String=c.resources.getQuantityString(R.plurals.l10n_fin_c_run_paused,state.left,state.left)

@Composable private fun RunControls(run:RunPanel,hasResults:Boolean) {
    val ctx=LocalContext.current
    val s=run.state
    Column(Modifier.padding(top=Spacing.s12).testTag("run-panel"),verticalArrangement=Arrangement.spacedBy(Spacing.s8)) {
        when(s.phase) {
            RunPhase.RUNNING->{
                Column(Modifier.testTag("run-progress").clearAndSetSemantics {liveRegion=LiveRegionMode.Polite;contentDescription=progressAnnouncement(ctx,s)}) {
                    Text(progressLabel(ctx,s),style=MaterialTheme.typography.bodyLarge)
                    LinearProgressIndicator(progress={s.percent/100f},Modifier.fillMaxWidth().padding(top=Spacing.s8))
                }
                if(s.message.isNotEmpty())MutedText(LabelRunText.show(ctx, s.message))
                SecondaryButton(stringResource(R.string.l10n_set_themes_cancel),run.onCancel,Modifier.testTag("run-cancel"))
            }
            RunPhase.PAUSED->{
                Text(pausedLabel(ctx,s),Modifier.testTag("run-paused"),style=MaterialTheme.typography.bodyLarge)
                if(s.message.isNotEmpty())MutedText(LabelRunText.show(ctx, s.message))
                FlowRow(horizontalArrangement=Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    PrimaryButton(stringResource(R.string.l10n_set_themes_continue),run.onContinue,Modifier.testTag("run-continue"))
                    SecondaryButton(stringResource(R.string.l10n_set_themes_cancel),run.onCancel,Modifier.testTag("run-cancel"))
                }
            }
            else->{
                if(s.phase==RunPhase.STOPPED && s.message.isNotEmpty())MutedText(LabelRunText.show(ctx, s.message),Modifier.testTag("run-stopped"))
                if(run.pending>0)PrimaryButton(
                    if(hasResults)stringResource(R.string.l10n_set_themes_read_more, notesLabel(ctx,run.pending)) else stringResource(R.string.l10n_set_themes_find),run.onStart,Modifier.testTag("run-start"),
                )
                if(s.more>0 && s.phase==RunPhase.DONE)MutedText(stringResource(R.string.l10n_fin_c_more_waiting,notesLabel(ctx,s.more),LabelPacking.RUN_NOTES))
                if(run.failedRows>0)SecondaryButton(stringResource(R.string.l10n_set_themes_retry_failed),run.onRetryFailed,Modifier.testTag("run-retry"))
            }
        }
    }
}

@Composable internal fun ThemesToneCard(model:ThemesToneModel?,onOpenNotes:(List<String>)->Unit={},onForget:()->Unit={},run:RunPanel?=null) {
    val ctx=LocalContext.current
    var confirm by remember {mutableStateOf(false)}
    var asList by remember {mutableStateOf(false)}
    Section(stringResource(R.string.l10n_set_themes_title), Modifier.testTag("themes-card"), style = GroupStyle.Primary) {
        if(model==null || model.themes.rows.isEmpty() && model.tone.totals.isEmpty()) {
            MutedText(
                stringResource(R.string.l10n_set_themes_intro),
                Modifier.padding(top=Spacing.s12),
            )
            if(run!=null)RunControls(run,false)
            return@Section
        }
        if(run!=null)RunControls(run,true)
        MutedText(model.provenance,Modifier.padding(top=Spacing.s12).testTag("themes-provenance"))
        if(model.tooShort>0)MutedText(pluralStringResource(R.plurals.l10n_fin_c_too_short,model.tooShort,model.tooShort),Modifier.padding(top=4.dp))
        model.themes.rows.forEach {row->
            ListRow(
                row.name,
                Modifier.semantics {contentDescription=themeSentence(ctx,row,model.previousLabel)}.testTag("theme-row"),
                supporting=notesLabel(ctx,row.noteIds.size),
                trailing={
                    Row(horizontalArrangement=Arrangement.spacedBy(Spacing.s8),verticalAlignment=Alignment.CenterVertically) {
                        when(row.trend) {
                            ThemeTrend.UP->Icon(Icons.AutoMirrored.Rounded.TrendingUp,null,Modifier.size(20.dp))
                            ThemeTrend.DOWN->Icon(Icons.AutoMirrored.Rounded.TrendingDown,null,Modifier.size(20.dp))
                            ThemeTrend.STEADY->Icon(Icons.Rounded.Remove,null,Modifier.size(20.dp))
                            null->{}
                        }
                        TabularValue("${row.percent}%")
                    }
                },
                onClick={onOpenNotes(row.noteIds)},
            )
        }
        Text(model.tone.finding,Modifier.padding(top=Spacing.s16).testTag("tone-finding"),style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.onSurface)
        ToneBar(model.tone.totals)
        model.tone.totals.forEach {(tone,n)->ValueRow(toneLabel(tone),notesLabel(ctx,n))}
        TextButton({asList=!asList},Modifier.heightIn(min=48.dp).testTag("tone-list-toggle")) {Text(if(asList)stringResource(R.string.l10n_set_themes_hide_list) else stringResource(R.string.l10n_set_themes_show_list))}
        if(asList)model.tone.weeks.forEach {w->
            val text=w.counts.entries.joinToString(", ") {"${it.key} ${it.value}"}
            ListRow(stringResource(R.string.l10n_set_themes_week_from, w.week, w.start.format(DateTimeFormatter.ofPattern("d MMM"))),supporting=text,supportingMaxLines=3)
        }
        MutedText(stringResource(R.string.l10n_fin_c_reading_caveat),Modifier.padding(top=Spacing.s12))
        TextButton({confirm=true},Modifier.heightIn(min=48.dp).testTag("themes-forget")) {Text(stringResource(R.string.l10n_set_themes_forget))}
    }
    if(confirm)QuietDialog(stringResource(R.string.l10n_set_themes_forget_title),{confirm=false},stringResource(R.string.l10n_set_themes_forget_confirm),{confirm=false;onForget()}) {
        Text(stringResource(R.string.l10n_set_themes_forget_body))
    }
}

/** Colour is never the only signal: the legend rows under the bar name each tone and its count. */
@Composable private fun ToneBar(totals:Map<String,Int>) {
    val colors=mapOf(
        "neutral" to MaterialTheme.colorScheme.outline,"calm" to MaterialTheme.colorScheme.primary,"upbeat" to MaterialTheme.colorScheme.tertiary,
        "urgent" to MaterialTheme.colorScheme.error,"frustrated" to MaterialTheme.colorScheme.secondary,
    )
    Row(Modifier.fillMaxWidth().padding(vertical=Spacing.s12).height(12.dp).clip(RoundedCornerShape(6.dp)).clearAndSetSemantics {}) {
        totals.forEach {(tone,n)->Box(Modifier.weight(n.toFloat()).height(12.dp).background(colors[tone] ?: Color.Gray))}
    }
}

/** Fixed sample notes so the card can be seen and tested before any run exists. */
object ThemesFixtures {
    fun notes(now:Instant,zone:ZoneId = ZoneId.systemDefault()):List<LabelledNote> {
        val day=86_400_000L;val t0=now.toEpochMilli()
        val sample=listOf(
            Triple(listOf("work" to "sprint planning"),"calm",60),Triple(listOf("work" to "sprint planning"),"urgent",40),
            Triple(listOf("work" to "job interview"),"upbeat",50),Triple(listOf("money" to "school fees"),"calm",70),
            Triple(listOf("money" to "school fees"),"urgent",30),Triple(listOf("family" to "school fees","money" to "school fees"),"calm",44),
            Triple(listOf("projects" to "BabbleScribe app"),"upbeat",90),Triple(listOf("projects" to "babblescribe application"),"calm",80),
            Triple(listOf("home" to "kitchen repair"),"neutral",35),Triple(listOf("home" to "kitchen repair"),"frustrated",25),
            Triple(listOf("travel" to "flight booking"),"calm",20),Triple(listOf("health" to "doctor visit"),"neutral",18),
        )
        return (0 until 36).map {i->
            val (themes,tone,words)=sample[i%sample.size]
            val label=NoteLabel("fixture-$i",NoteLabels.hash("fixture-$i"),model="fixture",themes=themes.map {LabelTheme(it.first,it.second)},tone=tone,register="casual",labelledAt=t0)
            LabelledNote("fixture-$i",t0-(i/4)*day-i*60_000L,words,label)
        }
    }
    fun model(now:Instant=Instant.now(),zone:ZoneId=ZoneId.systemDefault()):ThemesToneModel {
        val all=notes(now,zone)
        val cut=now.toEpochMilli()-4*86_400_000L
        val current=all.filter {it.createdAt>=cut};val previous=all.filter {it.createdAt<cut}
        return ThemesToneModel(
            ThemeMerge.merge(current,previous),ToneSummary.build(all,zone),
            "Sample notes only · not read from your history",5,"the week before",
        )
    }
}
