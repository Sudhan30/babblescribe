package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.time.DayOfWeek
import java.util.Locale

/** A note that has a usable label, with the word count its share is weighted by. */
data class LabelledNote(val id:String,val createdAt:Long,val words:Int,val label:NoteLabel)

enum class ThemeTrend {UP,DOWN,STEADY}
/** One row of the Themes card. [percent] values over all rows add up to exactly 100. */
data class ThemeRow(
    val name:String,val area:String,val noteIds:List<String>,val share:Double,val percent:Int,
    val rollup:Boolean,val trend:ThemeTrend?,
)
data class ThemeResult(val rows:List<ThemeRow>,val analysedNotes:Int,val analysedWords:Int,val noThemeNotes:Int)

/** Groups the free topics a model returned into 5 to 8 stable rows, on the phone, with no second model call (ADR-003 section 3). */
object ThemeMerge {
    const val MAX_ROWS=8
    const val MIN_NOTES_PER_THEME=2
    const val JACCARD=0.5
    /** Arrows need this many labelled notes in each of the two periods. */
    const val TREND_MIN_NOTES=10
    /** Share change, in percentage points, that counts as up or down. */
    const val TREND_POINTS=2.0
    private val DETERMINERS=setOf("the","a","an","my","our")
    private val SINGULAR_KEEP=setOf("news","series","species","bus","gas","lens","chaos","atlas","focus","bonus","canvas","analysis","basis","this","his","its","is","was","has","does","yes","plus","always","perhaps","physics","mathematics","economics","politics","analytics","logistics","ethics","statistics","electronics","dynamics","hardware","jeans","pants","clothes","savings","groceries")
    /** Reviewed by hand. Applied to single words after singularising, so "jobs" and "job" meet at "work". */
    private val SYNONYMS=mapOf(
        "job" to "work","career" to "work","office" to "work","workplace" to "work","employment" to "work",
        "application" to "app","software" to "app","program" to "app","mobile" to "phone","smartphone" to "phone","cellphone" to "phone",
        "call" to "meeting","standup" to "meeting","sync" to "meeting",
        "kid" to "child","children" to "child","son" to "child","daughter" to "child",
        "mom" to "mother","mum" to "mother","amma" to "mother","dad" to "father","appa" to "father",
        "doctor" to "health","medical" to "health","medicine" to "health","hospital" to "health",
        "payment" to "money","bill" to "money","expense" to "money","budget" to "money","finance" to "money","finances" to "money",
        "fee" to "fees","tuition" to "fees","grocery" to "groceries","supermarket" to "groceries",
        "trip" to "travel","vacation" to "travel","holiday" to "travel","flight" to "travel",
        "study" to "learning","studying" to "learning","course" to "learning","class" to "learning","lesson" to "learning",
        "thought" to "idea","brainstorm" to "idea","planning" to "plan",
        "dinner" to "meal","lunch" to "meal","breakfast" to "meal","recipe" to "meal","cooking" to "meal",
        "house" to "home","apartment" to "home","flat" to "home","repair" to "fix","fixing" to "fix",
    )

    fun normalise(topic:String):List<String> {
        val words=Normalizer.normalize(topic,Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim().split(Regex("\\s+")).filter {it.isNotEmpty()}
        val trimmed=if(words.size>1 && words.first() in DETERMINERS)words.drop(1) else words
        return trimmed.map {w->
            if(w.any {it in '஀'..'௿'})w
            else {val s=singular(w);SYNONYMS[s] ?: s}
        }
    }
    internal fun singular(w:String):String = when {
        w.length<=3 || w in SINGULAR_KEEP -> w
        w.endsWith("ies") && w.length>4 -> w.dropLast(3)+"y"
        w.endsWith("ches") || w.endsWith("shes") || w.endsWith("xes") || w.endsWith("sses") -> w.dropLast(2)
        w.endsWith("ss") || w.endsWith("us") || w.endsWith("is") -> w
        w.endsWith("s") -> w.dropLast(1)
        else -> w
    }
    private fun jaccard(a:Set<String>,b:Set<String>):Double {
        if(a.isEmpty() && b.isEmpty())return 1.0
        return a.intersect(b).size.toDouble()/a.union(b).size
    }

    private class Cluster(val area:String,val seed:Set<String>) {
        val names=mutableMapOf<String,Int>()
        val current=mutableMapOf<String,Double>()   // note id to word share
        val previous=mutableMapOf<String,Double>()
        fun display():String=names.entries.sortedWith(compareByDescending<Map.Entry<String,Int>> {it.value}.thenBy {it.key}).first().key.let {it.replaceFirstChar {c->c.titlecase(Locale.ROOT)}}
    }

    /** [previous] is the period before [current]; trends are computed only when both hold at least [TREND_MIN_NOTES] notes. */
    fun merge(current:List<LabelledNote>,previous:List<LabelledNote> = emptyList()):ThemeResult {
        val withThemes=current.filter {it.label.ok && it.label.themes.isNotEmpty()}
        val analysedWords=withThemes.sumOf {it.words}
        val noTheme=current.count {it.label.ok && it.label.themes.isEmpty()}
        // Cluster the union so a theme in the earlier period lines up with the same theme now.
        val tagged=withThemes.map {true to it}+previous.filter {it.label.ok && it.label.themes.isNotEmpty()}.map {false to it}
        val topics=tagged.flatMap {(_,n)->n.label.themes.map {t->Triple(t.area,normalise(t.topic).toSet(),t.topic)}}
        val frequency=topics.groupingBy {it.first to it.second}.eachCount()
        val clusters=mutableListOf<Cluster>()
        val order=frequency.entries.sortedWith(compareByDescending<Map.Entry<Pair<String,Set<String>>,Int>> {it.value}.thenBy {it.key.first}.thenBy {it.key.second.sorted().joinToString(" ")})
        val assigned=HashMap<Pair<String,Set<String>>,Cluster>()
        order.forEach {(key,_)->
            val (area,words)=key
            val home=clusters.firstOrNull {it.area==area && jaccard(it.seed,words)>=JACCARD} ?: Cluster(area,words).also {clusters+=it}
            assigned[key]=home
        }
        tagged.forEach {(isCurrent,note)->
            val total=note.label.themes.size
            note.label.themes.forEach {t->
                val cluster=assigned.getValue(t.area to normalise(t.topic).toSet())
                if(isCurrent)cluster.names.merge(t.topic.trim(),1,Int::plus)
                val target=if(isCurrent)cluster.current else cluster.previous
                target.merge(note.id,note.words.toDouble()/total,Double::plus)
            }
        }
        val live=clusters.filter {it.current.isNotEmpty()}
        val main=live.filter {it.current.size>=MIN_NOTES_PER_THEME}.sortedWith(compareByDescending<Cluster> {it.current.values.sum()}.thenBy {it.display()})
        // Largest K of top clusters whose rows plus the area roll ups fit in MAX_ROWS.
        fun rollups(k:Int)=(live-main.take(k).toSet()).groupBy {it.area}
        var k=minOf(MAX_ROWS,main.size)
        while(k>0 && k+rollups(k).size>MAX_ROWS)k--
        class Row(val name:String,val area:String,val cur:Map<String,Double>,val prev:Map<String,Double>,val rollup:Boolean)
        val rows=mutableListOf<Row>()
        main.take(k).forEach {rows+=Row(it.display(),it.area,it.current,it.previous,false)}
        var groups=rollups(k).map {(area,list)->Row("${LabelSets.areaName(area)}, other topics",area,sumShares(list.map {it.current}),sumShares(list.map {it.previous}),true)}
            .sortedByDescending {it.cur.values.sum()}
        if(rows.size+groups.size>MAX_ROWS) {
            // Only reachable when no topic has two notes: fold the smallest areas, and any "other" row, into one "other" row.
            val keep=groups.filter {it.area!="other"}.take(MAX_ROWS-rows.size-1)
            val folded=groups-keep.toSet()
            groups=keep+Row("${LabelSets.areaName("other")}, other topics","other",sumShares(folded.map {it.cur}),sumShares(folded.map {it.prev}),true)
        }
        val all=(rows+groups).sortedWith(compareByDescending<Row> {it.cur.values.sum()}.thenBy {it.name})
        val percents=largestRemainder(all.map {it.cur.values.sum()},analysedWords.toDouble())
        val created=current.associate {it.id to it.createdAt}
        val compare=current.count {it.label.ok}>=TREND_MIN_NOTES && previous.count {it.label.ok}>=TREND_MIN_NOTES
        val prevWords=previous.filter {it.label.ok && it.label.themes.isNotEmpty()}.sumOf {it.words}.toDouble()
        return ThemeResult(all.mapIndexed {i,r->
            val share=if(analysedWords>0)r.cur.values.sum()/analysedWords else 0.0
            val trend=if(!compare || prevWords<=0.0)null else {
                val delta=(share-r.prev.values.sum()/prevWords)*100
                when {delta>=TREND_POINTS->ThemeTrend.UP;delta<=-TREND_POINTS->ThemeTrend.DOWN;else->ThemeTrend.STEADY}
            }
            ThemeRow(r.name,r.area,r.cur.keys.sortedByDescending {created.getValue(it)},share,percents[i],r.rollup,trend)
        },withThemes.size,analysedWords,noTheme)
    }
    private fun sumShares(maps:List<Map<String,Double>>):Map<String,Double> {
        val out=HashMap<String,Double>();maps.forEach {m->m.forEach {(k,v)->out.merge(k,v,Double::plus)}};return out
    }
    /** Whole percents that add up to exactly 100 (or all zero when there is nothing to share). */
    internal fun largestRemainder(values:List<Double>,total:Double):List<Int> {
        if(values.isEmpty() || total<=0.0)return values.map {0}
        val exact=values.map {it*100/total}
        val floors=exact.map {it.toInt()}.toMutableList()
        var left=100-floors.sum()
        exact.indices.sortedByDescending {exact[it]-floors[it]}.forEach {if(left>0){floors[it]++;left--}}
        return floors
    }
}

/** Counts of each tone in one ISO week (Monday start). */
data class ToneWeek(val start:LocalDate,val week:Int,val counts:Map<String,Int>) {val total get()=counts.values.sum()}
data class ToneSummary(val weeks:List<ToneWeek>,val totals:Map<String,Int>,val unread:Int,val finding:String) {
    companion object {
        const val RISE_POINTS=15.0
        const val RISE_MIN_NOTES=3
        fun build(notes:List<LabelledNote>,zone:ZoneId=ZoneId.systemDefault()):ToneSummary {
            val read=notes.filter {it.label.ok && it.label.tone!=null}
            val byWeek=read.groupBy {Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))}
            val weeks=byWeek.toSortedMap().map {(start,list)->ToneWeek(start,start.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR),LabelSets.TONES.associateWith {t->list.count {it.label.tone==t}}.filterValues {it>0})}
            val totals=LabelSets.TONES.associateWith {t->read.count {it.label.tone==t}}.filterValues {it>0}
            val unread=notes.count {it.label.ok && it.label.tone==null}
            return ToneSummary(weeks,totals,unread,finding(weeks,totals))
        }
        private fun finding(weeks:List<ToneWeek>,totals:Map<String,Int>):String {
            val top=totals.maxWithOrNull(compareBy<Map.Entry<String,Int>> {it.value}.thenByDescending {LabelSets.TONES.indexOf(it.key)}) ?: return "No tone was read yet"
            val base="Mostly ${top.key} wording"
            val last=weeks.lastOrNull();val earlier=weeks.dropLast(1)
            if(last==null || earlier.isEmpty() || last.total<RISE_MIN_NOTES)return base
            val before=earlier.sumOf {it.total}.toDouble()
            val rose=LabelSets.TONES.filter {it!=top.key}.map {t->t to (last.counts[t]?:0)*100.0/last.total-earlier.sumOf {w->w.counts[t]?:0}*100.0/before}
                .filter {it.second>=RISE_POINTS}.maxByOrNull {it.second}
            return if(rose==null)base else "$base; ${rose.first} rose in week ${last.week}"
        }
    }
}
