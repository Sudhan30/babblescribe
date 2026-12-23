package dev.sudharsana.babbleflow

import android.content.Context
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** One point of the pace line. [pace] is null when nothing in that week or month had a recorded duration. */
data class InsightPacePoint(val date:LocalDate,val pace:Double?,val takes:Int)
data class InsightPaceSource(val label:String,val pace:Double,val takes:Int)
/**
 * Words per recorded minute. It includes pauses, because the recording runs while you think. [median] is the middle pace of single
 * takes in the period. [bySource] is filled only when two or more sources have timed takes.
 */
data class InsightPace(
    val points:List<InsightPacePoint>,val monthly:Boolean,val median:Double?,val timedTakes:Int,val bySource:List<InsightPaceSource>,
)
data class InsightLongest(val id:String,val words:Int,val durationMs:Long,val date:LocalDate)
data class InsightLength(val longest:InsightLongest?,val median:Double?,val buckets:List<Int>) {
    companion object {
        fun labels(c:Context)=listOf(R.string.insy_len_0,R.string.insy_len_1,R.string.insy_len_2,R.string.insy_len_3,R.string.insy_len_4).map {c.getString(it)}
        fun bucket(words:Long):Int=when {words<10->0;words<50->1;words<200->2;words<1000->3;else->4}
    }
}

/** What the pace calculation needs from one take. */
internal class PaceInput(val day:LocalDate,val words:Long,val durationMs:Long,val source:String,val id:String)

internal object InsightsPace {
    private fun monday(day:LocalDate)=day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    private fun pace(group:List<PaceInput>):Double? {
        val timed=group.filter {it.durationMs>0}
        val ms=timed.sumOf {it.durationMs}
        return if(ms>0)timed.sumOf {it.words}*60000.0/ms else null
    }

    /**
     * Week grain shows the eight weeks ending at the chosen week, so one week is never a lone dot. Month and Year show their own
     * weeks, All shows months. [all] is every take after filters, [inPeriod] only those inside the period.
     */
    fun pace(all:List<PaceInput>,inPeriod:List<PaceInput>,grain:InsightGrain,start:LocalDate,end:LocalDate,today:LocalDate):InsightPace {
        val monthly=grain==InsightGrain.ALL
        val lastDay=minOf(end,today)
        val points=when {
            grain==InsightGrain.WEEK -> {
                val first=start.minusWeeks(7)
                val byWeek=all.filter {it.day>=first && it.day<=end}.groupBy {monday(it.day)}
                (0L..7L).map {i->first.plusWeeks(i).let {w->InsightPacePoint(w,byWeek[w]?.let(::pace),byWeek[w].orEmpty().size)}}
            }
            monthly -> {
                val byMonth=inPeriod.groupBy {it.day.withDayOfMonth(1)}
                val first=byMonth.keys.minOrNull()
                if(first==null)emptyList() else generateSequence(first) {it.plusMonths(1)}.takeWhile {it<=today.withDayOfMonth(1)}
                    .map {m->InsightPacePoint(m,byMonth[m]?.let(::pace),byMonth[m].orEmpty().size)}.toList()
            }
            else -> {
                val byWeek=inPeriod.groupBy {monday(it.day)}
                generateSequence(monday(start)) {it.plusWeeks(1)}.takeWhile {it<=lastDay}
                    .map {w->InsightPacePoint(w,byWeek[w]?.let(::pace),byWeek[w].orEmpty().size)}.toList()
            }
        }
        val timed=inPeriod.filter {it.durationMs>0}
        val perTake=timed.map {it.words*60000.0/it.durationMs}.sorted()
        val median=if(perTake.isEmpty())null else perTake[perTake.size/2].let {hi->if(perTake.size%2==1)hi else (perTake[perTake.size/2-1]+hi)/2}
        val sources=timed.groupBy {it.source}.map {(key,group)->InsightPaceSource(insightSourceLabel(key),pace(group)!!,group.size)}
            .sortedWith(compareByDescending<InsightPaceSource> {it.takes}.thenBy {it.label})
        return InsightPace(points,monthly,median,timed.size,if(sources.size>=2)sources else emptyList())
    }

    fun length(inPeriod:List<PaceInput>,zone:ZoneId):InsightLength {
        val longest=inPeriod.maxWithOrNull(compareBy<PaceInput> {it.words}.thenBy {it.day})
        val sorted=inPeriod.map {it.words}.sorted()
        val median=if(sorted.isEmpty())null else if(sorted.size%2==1)sorted[sorted.size/2].toDouble() else sorted[sorted.size/2-1]/2.0+sorted[sorted.size/2]/2.0
        val buckets=IntArray(5).also {b->inPeriod.forEach {b[InsightLength.bucket(it.words)]++}}.toList()
        return InsightLength(longest?.let {InsightLongest(it.id,it.words.toInt(),it.durationMs,it.day)},median,buckets)
    }
}

/**
 * Last week in numbers, shown from Monday for the whole week. Always built from unfiltered history, so a filter on the Insights page
 * never changes it. Top words are content from the notes, so [share] leaves them out unless the caller asks.
 */
data class InsightRecap(
    val weekKey:String,val weekStart:LocalDate,val words:Long,val takes:Int,val previousWords:Long,
    val busiest:InsightBucket?,val topWords:List<String>,val longest:InsightLongest?,
) {
    val change:Long get()=words-previousWords
    fun label(c:Context):String=weekStart.let {c.getString(R.string.insy_recap_range,it.dayOfMonth,it.month.getDisplayName(TextStyle.SHORT,Locale.getDefault()),it.plusDays(6).dayOfMonth,it.plusDays(6).month.getDisplayName(TextStyle.SHORT,Locale.getDefault()))}
    fun share(c:Context,includeTopWords:Boolean):String=buildString {
        append(c.getString(R.string.insy_rs_title,label(c))+"\n")
        append(c.getString(R.string.insy_rs_counts,wordsLabel(c,words,count(words)),c.resources.getQuantityString(R.plurals.insx_takes,takes,takes))+"\n")
        append(when {change>0->c.getString(R.string.insy_rs_up,wordsLabel(c,change,count(change)));change<0->c.getString(R.string.insy_rs_down,wordsLabel(c,-change,count(-change)));else->c.getString(R.string.insy_rs_same)}+"\n")
        busiest?.let {append(c.getString(R.string.insy_rs_busiest,it.date.dayOfWeek.getDisplayName(TextStyle.FULL,Locale.getDefault()),wordsLabel(c,it.words,count(it.words)))+"\n")}
        longest?.let {append(c.getString(R.string.insy_rs_longest,wordsLabel(c,it.words,count(it.words.toLong())))+"\n")}
        if(includeTopWords && topWords.isNotEmpty())append(c.getString(R.string.insy_rs_top,topWords.joinToString(", "))+"\n")
        append(c.getString(R.string.insy_rs_foot))
    }
    companion object {
        const val DISMISSED_KEY="insights_recap_dismissed"
        fun weekKey(day:LocalDate)="${day.get(IsoFields.WEEK_BASED_YEAR)}-W${day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR).toString().padStart(2,'0')}"
        /** The recap for the week that contains today (it describes the week before), or null when that week held no notes. */
        fun calculate(entries:List<TranscriptEntry>,now:Instant=Instant.now(),zone:ZoneId=ZoneId.systemDefault(),hidden:Set<String> = emptySet()):InsightRecap? {
            val today=now.atZone(zone).toLocalDate()
            val thisWeek=today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val start=thisWeek.minusWeeks(1);val before=start.minusWeeks(1)
            val valid=entries.ownDictation().distinctBy {it.id}.filter {it.createdAt in 0..now.toEpochMilli()}
                .map {it to Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate()}
            val last=valid.filter {it.second>=start && it.second<thisWeek}
            if(last.isEmpty())return null
            val daily=last.groupBy({it.second},{it.first})
            val busiest=daily.map {(day,group)->InsightBucket(day,group.sumOf {it.words.toLong()},group.size)}
                .maxWithOrNull(compareBy<InsightBucket> {it.words}.thenByDescending {it.date})
            val lists=InsightWordCounter.build(last.map {it.first.original},null,hidden)
            val top=(lists.english.words+lists.tamil.words).sortedWith(compareByDescending<InsightWord> {it.count}.thenBy {it.text}).take(3).map {it.text}
            val longest=last.maxWithOrNull(compareBy<Pair<TranscriptEntry,LocalDate>> {it.first.words}.thenBy {it.second})?.let {InsightLongest(it.first.id,it.first.words,it.first.durationMs,it.second)}
            return InsightRecap(weekKey(today),start,last.sumOf {it.first.words.toLong()},last.size,
                valid.filter {it.second>=before && it.second<start}.sumOf {it.first.words.toLong()},busiest,top,longest)
        }
    }
}

/** Hands a note id from Insights to History, which opens it once. Lives in memory only. */
internal object OpenNote {
    @Volatile private var pending:String?=null
    fun request(id:String) {pending=id}
    fun take():String? {val id=pending;pending=null;return id}
    @Volatile private var list=false
    /** The next Notes request must show the list, not the note that happens to be open (the failure notice of a shared file). */
    fun requestList() {list=true}
    fun takeList():Boolean {val was=list;list=false;return was}
}

/** True when the Notes list must be brought back to: a note is open over it (its route is "history/<id>"), and Back would not reach the list in one tap. */
internal fun noteOpenOverList(current:String?):Boolean=current!=null && current.startsWith("history/")
