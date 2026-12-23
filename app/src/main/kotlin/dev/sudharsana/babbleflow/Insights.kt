package dev.sudharsana.babbleflow

import android.content.Context
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** The time grain. Stored names stay valid: an old MONTH (30 days) now reads as the calendar month. */
enum class InsightGrain(val label:String,val noun:String,@androidx.annotation.StringRes val labelRes:Int,@androidx.annotation.StringRes val nounRes:Int) {
    WEEK("Week","week",R.string.insy_grain_week,R.string.insy_noun_week),MONTH("Month","month",R.string.insy_grain_month,R.string.insy_noun_month),
    YEAR("Year","year",R.string.insy_grain_year,R.string.insy_noun_year),ALL("All","all time",R.string.insy_grain_all,R.string.insy_noun_all);
    companion object {fun parse(stored:String?):InsightGrain=entries.firstOrNull {it.name==stored} ?: WEEK}
}
enum class InsightCleanup(val label:String,@androidx.annotation.StringRes val res:Int) {
    CLEANED("Polished",R.string.insy_cleanup_polished),NOT_CLEANED("Not polished",R.string.insy_cleanup_not)
}
data class InsightSetupKey(val provider:String,val model:String)
/** Narrows the whole page. A null field means any value. */
data class InsightFilter(
    val source:String?=null,val language:String?=null,val setup:InsightSetupKey?=null,val mode:String?=null,
    val cleanup:InsightCleanup?=null,val pinnedOnly:Boolean=false,
) {
    val count:Int get()=listOf(source,language,setup,mode,cleanup).count {it!=null}+if(pinnedOnly)1 else 0
    val active:Boolean get()=count>0
    fun matches(entry:TranscriptEntry):Boolean=
        (source==null || insightSourceKey(entry)==source) &&
            (language==null || language in entry.languages.ifEmpty {setOf("und")}) &&
            (setup==null || insightSetupKey(entry)==setup) &&
            (mode==null || entry.speechMode==mode) &&
            (cleanup==null || insightCleanup(entry)==cleanup) &&
            (!pinnedOnly || entry.pinned)
    /** Plain wording for the note beside the headline numbers. */
    fun describe(c:Context):String=listOfNotNull(
        source?.let {insightSourceLabel(c,it)},language?.let {TranscriptWords.languageName(c,it)},setup?.let {"${it.provider}, ${it.model}"},
        mode?.let {insightModeLabel(c,it)},cleanup?.let {c.getString(it.res)},if(pinnedOnly)c.getString(R.string.insx_filter_pinned) else null,
    ).joinToString(", ")
}
/** The filter values that exist in saved history, so no chip leads to an empty page by construction. */
data class InsightOptions(
    val sources:List<String>,val languages:List<String>,val setups:List<InsightSetupKey>,val modes:List<String>,
    val cleanups:List<InsightCleanup>,val hasPinned:Boolean,
)
/**
 * A meeting and a shared voice note hold other people's words, so neither is part of the user's own dictation figures: words, pace, streaks and
 * goals (ADR-011 section 3, share audio design section 6).
 */
internal fun List<TranscriptEntry>.ownDictation():List<TranscriptEntry> = filter {it.source!="meeting" && TranscriptSource.isOwnVoice(it.source)}
internal fun insightSourceKey(e:TranscriptEntry):String=when(e.source) {"overlay","studio","keyboard"->e.source;else->"other"}
internal fun insightSourceLabel(key:String):String=when(key) {"overlay"->"Floating mic";"studio"->"Inside BabbleScribe";"keyboard"->"Voice keyboard";else->"Other"}
internal fun insightModeLabel(key:String?):String=when(key) {"phone"->"On this phone";"remote"->"Remote speech";else->"Not recorded"}
/** The phone's wording for a source key. The stored breakdown rows keep the English labels above, so [insightBreakdownText] maps those back at display time. */
internal fun insightSourceLabel(c:Context,key:String):String=c.getString(when(key) {"overlay"->R.string.insy_src_overlay;"studio"->R.string.insy_src_studio;"keyboard"->R.string.insy_src_keyboard;else->R.string.insy_src_other})
internal fun insightModeLabel(c:Context,key:String?):String=c.getString(when(key) {"phone"->R.string.insy_mode_phone;"remote"->R.string.insy_mode_remote;else->R.string.insx_fig_not_recorded})
/** A breakdown row's English label as the phone's language shows it; any other label (a language code, a setup) is returned as is. */
internal fun insightBreakdownText(c:Context,label:String):String=when(label) {
    "Floating mic"->c.getString(R.string.insy_src_overlay);"Inside BabbleScribe"->c.getString(R.string.insy_src_studio);"Voice keyboard"->c.getString(R.string.insy_src_keyboard)
    "Other"->c.getString(R.string.insy_src_other);"On this phone"->c.getString(R.string.insy_mode_phone);"Remote speech"->c.getString(R.string.insy_mode_remote)
    "Not recorded"->c.getString(R.string.insx_fig_not_recorded);else->label
}
internal fun insightSetupKey(e:TranscriptEntry)=InsightSetupKey(e.provider.ifBlank {"Unspecified connection"},e.model.ifBlank {"Unspecified model"})
internal fun insightCleanup(e:TranscriptEntry):InsightCleanup=if(e.cleanupOutcome=="cleaned" || e.cleanupOutcome=="partial")InsightCleanup.CLEANED else InsightCleanup.NOT_CLEANED

data class InsightBucket(val date:LocalDate,val words:Long,val takes:Int,val upcoming:Boolean=false)
data class InsightBreakdown(val label:String,val takes:Int,val words:Long)
data class InsightSetup(val provider:String,val model:String,val takes:Int,val words:Long,val speechWaitMs:Double?,val timedTakes:Int)
data class InsightStats(
    val grain:InsightGrain,val offset:Int,val today:LocalDate,val start:LocalDate,val end:LocalDate,val label:String,
    val previousLabel:String?,val nextLabel:String?,val hasEarlier:Boolean,val filter:InsightFilter,val options:InsightOptions,val historyTakes:Int,
    val words:Long,val takes:Int,val recordingMs:Long,
    val recordedTakes:Int,val activeDays:Int,val currentStreak:Int,val longestStreak:Int,val previousWords:Long?,
    val chart:List<InsightBucket>,val languages:List<InsightBreakdown>,val setups:List<InsightSetup>,
    val sources:List<InsightBreakdown>,val modes:List<InsightBreakdown>,val wordsPerRecordedMinute:Double?,
    val speechWaitMs:Double?,val speechTimedTakes:Int,val textWaitMs:Double?,val textTimedTakes:Int,
    val changedTakes:Int,val bestDay:InsightBucket?,val explicitLanguageReports:Int,val differentLanguageReports:Int,
    /** Every day of the period (none for ALL), for the calendar view. */
    val days:List<InsightBucket>,val streakDays:Set<LocalDate>,val heatmap:InsightHeatmap,val cleanup:InsightCleanupStats,
    val wordLists:InsightWordLists,val pace:InsightPace,val length:InsightLength,
    /** Words and measured waits of the takes in view that have a recording time: the only ones the time saved estimate counts. */
    val timedWords:Long,val timedWaitMs:Long,
    /** Words in every saved dictation of the user's own, whatever the period or filters. */
    val lifetimeWords:Long,
) {
    /** The newest day of the period that has happened already. */
    val shownEnd:LocalDate get()=minOf(end,today)
    /** Null when the comparison is off or nothing in view has a recording time. */
    fun timeSavedMs(typingWpm:Int):Long? = if(typingWpm<=0 || recordedTakes==0)null else InsightHighlights.timeSaved(timedWords,typingWpm,recordingMs,timedWaitMs)
    fun summary(c:Context,typingWpm:Int=0):String=buildString {
        val r=c.resources
        append(c.getString(if(filter.active)R.string.insy_sum_title_filtered else R.string.insy_sum_title,label)+"\n")
        append(c.getString(R.string.insy_sum_range,start.toString(),shownEnd.toString())+"\n")
        append(c.getString(R.string.insy_sum_counts,r.getQuantityString(R.plurals.insy_original_words,words.coerceIn(0L,Int.MAX_VALUE.toLong()).toInt(),words.toString()),
            r.getQuantityString(R.plurals.insx_takes,takes,takes),r.getQuantityString(R.plurals.insx_active_days_count,activeDays,activeDays))+"\n")
        if(recordedTakes>0)append(c.getString(R.string.insy_sum_recorded,insightDuration(c,recordingMs))+"\n")
        timeSavedMs(typingWpm)?.takeIf {it>=1000}?.let {append(c.getString(R.string.insights_sum_saved,insightDuration(c,it),typingWpm)+"\n")}
        append(c.getString(if(filter.active)R.string.insy_sum_streak_filtered else R.string.insy_sum_streak_all,r.getQuantityString(R.plurals.insx_days,currentStreak,currentStreak))+"\n")
        if(languages.isNotEmpty())append(c.getString(R.string.insy_sum_langs,languages.joinToString {"${TranscriptWords.languageName(c,it.label)} (${it.takes})"})+"\n")
        if(filter.active)append(r.getQuantityString(R.plurals.insy_filters_applied,filter.count,filter.count)+"\n")
        append(c.getString(R.string.insy_sum_foot))
    }
}

private fun skeletonFormat(skeleton:String)=android.icu.text.DateFormat.getInstanceForSkeleton(skeleton,Locale.getDefault()).apply {
    timeZone=android.icu.util.TimeZone.GMT_ZONE
}

/** A date in the phone's language: its own order of year, month and day, and a month named on its own where no day goes with it. */
internal fun localeDate(day:LocalDate,skeleton:String,context:android.icu.text.DisplayContext?=null):String {
    val format=skeletonFormat(skeleton)
    context?.let(format::setContext)
    return format.format(java.util.Date(day.atTime(12,0).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()))
}

/** The pattern the phone's language uses for [skeleton], to tell which part of a date it writes first. */
private fun localePattern(skeleton:String)=(skeletonFormat(skeleton) as android.icu.text.SimpleDateFormat).toPattern()

/** Deterministic on-device aggregates. No transcript text enters the share summary. */
object Insights {
    private data class Take(val entry:TranscriptEntry,val day:LocalDate,val words:Long,val hour:Int)
    private data class Period(val start:LocalDate,val endExclusive:LocalDate)
    private fun period(grain:InsightGrain,today:LocalDate,offset:Int,firstYear:Int):Period=when(grain) {
        InsightGrain.WEEK->today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(offset.toLong()).let {Period(it,it.plusWeeks(1))}
        InsightGrain.MONTH->today.withDayOfMonth(1).minusMonths(offset.toLong()).let {Period(it,it.plusMonths(1))}
        InsightGrain.YEAR->today.withDayOfYear(1).minusYears(offset.toLong()).let {Period(it,it.plusYears(1))}
        InsightGrain.ALL->Period(LocalDate.of(firstYear,1,1),LocalDate.of(today.year+1,1,1))
    }
    private fun label(grain:InsightGrain,p:Period,c:Context?):String {
        val last=p.endExclusive.minusDays(1)
        // A null context is the JVM tests and keeps the English joiner; the screen always passes one.
        fun range(a:String,b:String)=c?.getString(R.string.insy_range,a,b) ?: "$a to $b"
        return when(grain) {
            InsightGrain.WEEK->{
                val full={day:LocalDate->localeDate(day,"yMMMd")};val short={day:LocalDate->localeDate(day,"MMMd")}
                when {
                    p.start.year!=last.year->range(full(p.start),full(last))
                    // A language that writes the year first says it once, on the first day.
                    localePattern("yMMMd").startsWith("y")->range(full(p.start),short(last))
                    // "12 to 18 Oct 2026" only reads right where the day comes before the month.
                    p.start.month==last.month && localePattern("MMMd").startsWith("d")->range(p.start.dayOfMonth.toString(),full(last))
                    // Where the month comes first it is said once too: "Oct 12 to 18, 2026".
                    p.start.month==last.month && localePattern("yMMMd").startsWith("M")->range(short(p.start),full(last).removePrefix(localeDate(last,"MMM")).trim())
                    else->range(short(p.start),full(last))
                }
            }
            InsightGrain.MONTH->localeDate(p.start,"yMMMM")
            InsightGrain.YEAR->p.start.year.toString()
            InsightGrain.ALL->c?.getString(R.string.insy_all_time) ?: "All time"
        }
    }
    fun options(all:List<TranscriptEntry>):InsightOptions {
        val entries=all.ownDictation()
        val sourceOrder=listOf("overlay","keyboard","studio","other")
        return InsightOptions(
            entries.map {insightSourceKey(it)}.distinct().sortedBy {sourceOrder.indexOf(it)},
            entries.flatMap {it.languages.ifEmpty {setOf("und")}}.distinct().sortedWith(compareBy({TranscriptWords.sortName(it)},{it})),
            entries.map {insightSetupKey(it)}.distinct().sortedWith(compareBy({it.provider},{it.model})),
            listOf("phone","remote").filter {mode->entries.any {it.speechMode==mode}},
            InsightCleanup.entries.filter {kind->entries.any {insightCleanup(it)==kind}},
            entries.any {it.pinned},
        )
    }
    /** The notes any figure may count: the person's own dictations, once each, never from the future. */
    fun counted(entries:List<TranscriptEntry>,now:Instant):List<TranscriptEntry> =
        entries.ownDictation().distinctBy {it.id}.filter {it.createdAt>=0 && it.createdAt<=now.toEpochMilli()}
    /** The longest run of consecutive days in [days], which are distinct and in ascending order. */
    fun longestRun(days:List<LocalDate>):Int {
        var longest=0;var run=0;var last:LocalDate?=null
        days.forEach {day->run=if(last?.plusDays(1)==day)run+1 else 1;longest=maxOf(longest,run);last=day}
        return longest
    }
    /**
     * Figures for one period of [grain], [offset] periods before the current one (0 is now). The comparison covers the same point
     * of the previous period while the current one is still running, and the whole previous period otherwise. [filter] narrows
     * everything, streaks included. ALL ignores [offset] and has no comparison.
     */
    fun calculate(
        entries:List<TranscriptEntry>,grain:InsightGrain,now:Instant=Instant.now(),zone:ZoneId=ZoneId.systemDefault(),
        offset:Int=0,filter:InsightFilter=InsightFilter(),hidden:Set<String> = emptySet(),c:Context?=null,
        /** False leaves the word lists empty. Counting them reads every word of the period, and a caller with no use for them skips it. */
        wordStats:Boolean=true,
    ):InsightStats {
        val current=now.atZone(zone);val today=current.toLocalDate()
        val valid=counted(entries,now)
        val all=valid.filter {filter.matches(it)}
            .map {val at=Instant.ofEpochMilli(it.createdAt).atZone(zone);Take(it,at.toLocalDate(),it.words.toLong(),at.hour)}
        val step=if(grain==InsightGrain.ALL)0 else offset.coerceAtLeast(0)
        val firstYear=all.minOfOrNull {it.day.year}?.coerceAtMost(today.year) ?: today.year
        val span=period(grain,today,step,firstYear)
        val start=span.start;val end=span.endExclusive.minusDays(1)
        val takes=all.filter {it.day>=start && it.day<=end}
        val earliest=valid.minOfOrNull {Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate()}
        val hasEarlier=grain!=InsightGrain.ALL && earliest!=null && earliest<start
        val before=if(grain==InsightGrain.ALL)null else period(grain,today,step+1,firstYear)
        val after=if(grain==InsightGrain.ALL || step==0)null else period(grain,today,step-1,firstYear)
        val active=all.map {it.day}.distinct().sorted()
        val activeSet=active.toSet();var cursor=if(today in activeSet)today else today.minusDays(1);var streak=0
        val streakDays=linkedSetOf<LocalDate>()
        while(cursor in activeSet) {streak++;streakDays+=cursor;cursor=cursor.minusDays(1)}
        val longest=longestRun(active)
        val previousTakes=if(before!=null) {
            val from=before.start.atStartOfDay(zone).toInstant().toEpochMilli()
            val wholeEnd=before.endExclusive.atStartOfDay(zone).toInstant().toEpochMilli()-1
            val to=if(step>0)wholeEnd else when(grain) {
                InsightGrain.WEEK->minOf(current.minusWeeks(1).toInstant().toEpochMilli(),wholeEnd)
                InsightGrain.MONTH->if(today.dayOfMonth>before.start.lengthOfMonth())wholeEnd else minOf(current.minusMonths(1).toInstant().toEpochMilli(),wholeEnd)
                else->minOf(current.minusYears(1).toInstant().toEpochMilli(),wholeEnd)
            }
            all.filter {it.entry.createdAt in from..to}
        } else null
        val previous=previousTakes?.sumOf {it.words}
        val daily=takes.groupBy {it.day}
        fun bucket(date:LocalDate,group:List<Take>)=InsightBucket(date,group.sumOf {it.words},group.size,date>today)
        val chart=when(grain) {
            InsightGrain.WEEK,InsightGrain.MONTH->generateSequence(start) {it.plusDays(1)}.takeWhile {it<=end}.map {bucket(it,daily[it].orEmpty())}.toList()
            InsightGrain.YEAR->takes.groupBy {it.day.withDayOfMonth(1)}.let {monthly->(0L..11L).map {i->start.plusMonths(i).let {bucket(it,monthly[it].orEmpty())}}}
            InsightGrain.ALL->takes.groupBy {it.day.withDayOfYear(1)}.let {yearly->(firstYear..today.year).map {y->LocalDate.of(y,1,1).let {bucket(it,yearly[it].orEmpty())}}}
        }
        val days=if(grain==InsightGrain.ALL)emptyList() else generateSequence(start) {it.plusDays(1)}.takeWhile {it<=end}.map {bucket(it,daily[it].orEmpty())}.toList()
        val grid=Array(7) {LongArray(InsightHeatmap.BLOCKS)}
        takes.forEach {grid[it.day.dayOfWeek.ordinal][it.hour/4]+=it.words}
        val ran=takes.filter {insightCleanup(it.entry)==InsightCleanup.CLEANED}
        val cleanup=InsightCleanupStats(
            takes.count {it.entry.cleanupOutcome=="cleaned"},takes.count {it.entry.cleanupOutcome=="partial"},
            takes.count {it.entry.cleanupOutcome=="raw_fallback"},takes.count {it.entry.cleanupOutcome=="none" || it.entry.cleanupOutcome=="empty"},
            ran.filter {it.entry.text!=it.entry.original}.sumOf {(it.words-TranscriptWords.count(it.entry.text)).coerceAtLeast(0)},
            takes.count {it.entry.text!=it.entry.original && insightCleanup(it.entry)==InsightCleanup.NOT_CLEANED && it.entry.cleanupOutcome!="empty"},
            ran.count {it.entry.text!=it.entry.original},
        )
        val wordLists=if(!wordStats)InsightWordLists.EMPTY else InsightWordCounter.build(takes.sortedBy {it.entry.createdAt}.map {it.entry.original},previousTakes?.map {it.entry.original},hidden)
        fun input(t:Take)=PaceInput(t.day,t.words,t.entry.durationMs,insightSourceKey(t.entry),t.entry.id)
        val pace=InsightsPace.pace(all.map(::input),takes.map(::input),grain,start,end,today)
        val length=InsightsPace.length(takes.map(::input),zone)
        val best=daily.map {(day,group)->InsightBucket(day,group.sumOf {it.words},group.size)}
            .sortedWith(compareByDescending<InsightBucket> {it.words}.thenByDescending {it.date}).firstOrNull()
        fun breakdown(key:(Take)->String)=takes.groupBy(key).map {(label,group)->InsightBreakdown(label,group.size,group.sumOf {it.words})}
            .sortedWith(compareByDescending<InsightBreakdown> {it.words}.thenBy {it.label})
        val languages=takes.flatMap {take->take.entry.languages.ifEmpty {setOf("und")}.map {it to take}}
            .groupBy({it.first},{it.second}).map {(label,group)->InsightBreakdown(label,group.size,group.sumOf {it.words})}
            .sortedWith(compareByDescending<InsightBreakdown> {it.takes}.thenBy {it.label})
        val setups=takes.groupBy {it.entry.provider to it.entry.model}.map {(key,group)->
            val times=group.mapNotNull {it.entry.recognitionMs?.takeIf {ms->ms>=0}}
            InsightSetup(key.first.ifBlank {"Unspecified connection"},key.second.ifBlank {"Unspecified model"},group.size,group.sumOf {it.words},median(times),times.size)
        }.sortedWith(compareByDescending<InsightSetup> {it.words}.thenBy {it.provider}.thenBy {it.model})
        val timed=takes.filter {it.entry.durationMs>0}
        val recording=timed.sumOf {it.entry.durationMs}
        val speechTimes=takes.mapNotNull {it.entry.recognitionMs?.takeIf {ms->ms>=0}}
        val textTimes=takes.mapNotNull {it.entry.textProcessingMs?.takeIf {ms->ms>=0}}
        val explicitReports=takes.filter {it.entry.requestedLanguage in TranscriptionLanguages.CODES && it.entry.reportedLanguage in TranscriptionLanguages.CODES}
        return InsightStats(grain,step,today,start,end,label(grain,span,c),before?.let {label(grain,it,c)},after?.let {label(grain,it,c)},hasEarlier,filter,options(valid),valid.size,
            takes.sumOf {it.words},takes.size,recording,timed.size,daily.size,streak,longest,previous,chart,languages,setups,
            breakdown {insightSourceLabel(insightSourceKey(it.entry))},
            breakdown {insightModeLabel(it.entry.speechMode)},
            if(recording>0)timed.sumOf {it.words}*60000.0/recording else null,
            median(speechTimes),speechTimes.size,median(textTimes),textTimes.size,
            takes.count {it.entry.text!=it.entry.original},best,explicitReports.size,
            explicitReports.count {it.entry.requestedLanguage!=it.entry.reportedLanguage},
            days,streakDays,InsightHeatmap(grid.map {it.toList()}),cleanup,wordLists,pace,length,
            // Polishing drops fillers and false starts that nobody would have typed, so a polished take counts whichever is shorter.
            timed.sumOf {if(insightCleanup(it.entry)==InsightCleanup.CLEANED)minOf(it.words,TranscriptWords.count(it.entry.text).toLong()) else it.words},timed.sumOf {(it.entry.recognitionMs ?: 0L).coerceAtLeast(0)+(it.entry.textProcessingMs ?: 0L).coerceAtLeast(0)},
            valid.sumOf {it.words.toLong()})
    }
    private fun median(values:List<Long>):Double? {
        if(values.isEmpty())return null
        val sorted=values.sorted();val mid=sorted.size/2
        return if(sorted.size%2==1)sorted[mid].toDouble() else sorted[mid-1]/2.0+sorted[mid]/2.0
    }
}

internal fun insightDuration(c:Context,ms:Long):String {
    val seconds=ms.coerceAtLeast(0)/1000
    return when {
        seconds>=3600->c.getString(R.string.insy_dur_hm,seconds/3600,(seconds%3600)/60)
        // From ten minutes up the seconds say nothing and push the figure onto a second line.
        seconds>=600->c.getString(R.string.insy_dur_m,seconds/60)
        seconds>=60->c.getString(R.string.insy_dur_ms,seconds/60,seconds%60)
        else->c.getString(R.string.insy_dur_s,seconds)
    }
}
internal fun insightWait(c:Context,ms:Double?):String=when {
    ms==null->c.getString(R.string.insx_fig_not_recorded);ms<100->c.getString(R.string.insy_wait_under)
    else->c.getString(R.string.insy_wait_secs,String.format(Locale.getDefault(),"%.1f",ms/1000))
}
