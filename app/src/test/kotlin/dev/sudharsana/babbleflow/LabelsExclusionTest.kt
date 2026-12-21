package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Labels must stay out of backups, exports and shares by construction (ADR-003 section 4). This scans an explicit list of the code that
 * serialises or sends notes. The mutation checks prove the scan can fail.
 */
class LabelsExclusionTest {
    private val main=File("src/main/kotlin/dev/sudharsana/babbleflow")
    private val labelCode=Regex(
        "\\b(NoteLabels?|NoteLabelDatabase|LabelTheme|LabelSets|LabelValidator|LabelledNote|ThemeMerge|ThemeRow|ThemeResult|ToneSummary|ToneWeek|StoredLabel|" +
            "ThemesTone\\w*|ThemesFixtures|LabelRun\\w*|LabelsClient|LabelRoute|RunPanel|clearFailedLabels|sweepLabels|saveLabel|forgetLabels)\\b|babbleflow-note-labels",
    )
    /** Whole files, except where only one part of a shared file leaves the app. */
    private val wholeFiles=listOf(
        "BackupArchive.kt","BackupScreen.kt","BackupViewModel.kt","VoiceServerClient.kt","VoiceArchive.kt","VoiceSyncWorker.kt",
        "ServerSyncSection.kt","VoiceArchiveSection.kt","AudioOnlyDetail.kt","TranscriptActions.kt","Insights.kt","InsightsExtras.kt",
    )
    /** file to (start marker, end marker): the export object in the history settings, the share block in the Insights screen. */
    private val parts=mapOf(
        "HistorySettingsScreen.kt" to ("object HistoryExport" to "\n}\n"),
        "InsightsScreen.kt" to ("private fun ShareSection" to "// Small pieces"),
    )
    private fun part(name:String,text:String):String {
        val (start,end)=parts.getValue(name)
        val from=text.indexOf(start);check(from>=0) {"$name: '$start' not found"}
        val to=text.indexOf(end,from+start.length);check(to>from) {"$name: '$end' not found"}
        return text.substring(from,to)
    }
    internal fun scanned(sources:Map<String,String>):Map<String,String> =
        wholeFiles.associateWith {sources.getValue(it)}+parts.keys.associateWith {part(it,sources.getValue(it))}
    internal fun violations(sources:Map<String,String>)=scanned(sources).filterValues {labelCode.containsMatchIn(it)}.keys.sorted()
    private fun real()=main.walkTopDown().filter {it.isFile && it.extension=="kt"}.associate {it.name to it.readText()}
    private fun mutate(name:String,at:String,add:String)=real().toMutableMap().apply {put(name,getValue(name).replace(at,at+add))}

    @Test fun `every guarded file exists and no export or share code mentions labels`() {
        val sources=real()
        assertTrue("source directory not found from ${File(".").absolutePath}",sources.size>50)
        (wholeFiles+parts.keys).forEach {assertTrue("$it missing",it in sources)}
        assertEquals(emptyList<String>(),violations(sources))
    }
    @Test fun `mutation check adding labels to BackupArchive fails the scan`() {
        val m=real().toMutableMap().apply {put("BackupArchive.kt",getValue("BackupArchive.kt")+"\nval leaked=NoteLabels::class")}
        assertEquals(listOf("BackupArchive.kt"),violations(m))
        val share=real().toMutableMap().apply {put("TranscriptActions.kt",getValue("TranscriptActions.kt")+"\n// ThemeMerge.merge")}
        assertEquals(listOf("TranscriptActions.kt"),violations(share))
    }
    @Test fun `mutation check HistoryExport calling a label method fails the scan`() {
        assertEquals(listOf("HistorySettingsScreen.kt"),violations(mutate("HistorySettingsScreen.kt","object HistoryExport {","\n    val x=repo.sweepLabels()")))
        assertEquals(listOf("HistorySettingsScreen.kt"),violations(mutate("HistorySettingsScreen.kt","object HistoryExport {","\n    val x=ThemesFixtures")))
        // The same words outside the export object are fine (the Forget control lives in the settings file in a later phase).
        val outside=real().toMutableMap().apply {put("HistorySettingsScreen.kt",getValue("HistorySettingsScreen.kt")+"\nval ok=repo.forgetLabels()")}
        assertEquals(emptyList<String>(),violations(outside))
    }
    @Test fun `mutation check the Insights share block mentioning themes fails the scan`() {
        assertEquals(listOf("InsightsScreen.kt"),violations(mutate("InsightsScreen.kt","private fun ShareSection(c: Context, s: InsightStats, typing: Int) {","\n    val t=ThemeResult::class")))
        // The card elsewhere in the same file is allowed.
        assertEquals(emptyList<String>(),violations(real()))
    }
    @Test fun `the history entry payload carries no label field`() {
        val history=main.resolve("TranscriptHistory.kt").readText()
        val entry=history.substringAfter("data class TranscriptEntry(").substringBefore("data class WeeklyScorecard")
        assertFalse(Regex("(?i)label|theme|tone").containsMatchIn(entry.replace("labelled","")))
    }
    @Test fun `label code writes no logs`() {
        listOf("NoteLabels.kt","ThemeMerge.kt","ThemesToneUi.kt","ThemesToneHost.kt","LabelsClient.kt","LabelRun.kt").forEach {
            val text=main.resolve(it).readText()
            assertFalse("$it logs",Regex("android\\.util\\.Log|\\bLog\\.[a-z]\\(|println\\(|Timber").containsMatchIn(text))
        }
    }
}
