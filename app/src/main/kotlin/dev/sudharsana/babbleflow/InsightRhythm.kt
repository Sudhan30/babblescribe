package dev.sudharsana.babbleflow

import android.content.Context
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

/** Words by weekday (Monday first) and four hour block of the day, in the phone's time zone. */
data class InsightHeatmap(val cells:List<List<Long>>) {
    val total:Long get()=cells.sumOf {it.sum()}
    /** The weekday index (0 is Monday) and block index of the busiest cell, or null when nothing was said. */
    val busiest:Pair<Int,Int>? get()=cells.flatMapIndexed {d,row->row.mapIndexed {b,v->Triple(d,b,v)}}
        .filter {it.third>0}.maxWithOrNull(compareBy<Triple<Int,Int,Long>> {it.third}.thenByDescending {it.first}.thenByDescending {it.second})
        ?.let {it.first to it.second}
    fun sentence(c:Context):String=busiest?.let {(day,block)->c.getString(R.string.insy_heat_sentence,dayName(day),blockPhrase(c,block),block*4,block*4+4)}
        ?: c.getString(R.string.insy_heat_none)
    /** Non-zero cells, busiest first, for the list alternative. */
    fun ranked():List<Triple<Int,Int,Long>> = cells.flatMapIndexed {d,row->row.mapIndexed {b,v->Triple(d,b,v)}}
        .filter {it.third>0}.sortedWith(compareByDescending<Triple<Int,Int,Long>> {it.third}.thenBy {it.first}.thenBy {it.second})
    companion object {
        const val BLOCKS=6
        fun empty()=InsightHeatmap(List(7) {List(BLOCKS) {0L}})
        fun dayName(index:Int):String=DayOfWeek.of(index+1).getDisplayName(TextStyle.FULL,Locale.getDefault())
        fun blockPhrase(c:Context,block:Int):String=c.getString(listOf(R.string.insy_block_0,R.string.insy_block_1,R.string.insy_block_2,R.string.insy_block_3,R.string.insy_block_4,R.string.insy_block_5)[block])
        fun blockRange(c:Context,block:Int)=c.getString(R.string.insy_block_range,block*4,block*4+4)
    }
}

/**
 * Shade band from 0 (nothing) to 4 (heaviest), ranked within the owner's own non-zero values so any volume uses the full range.
 * [nonZeroSorted] must be ascending.
 */
internal fun heatBand(value:Long,nonZeroSorted:List<Long>):Int {
    if(value<=0 || nonZeroSorted.isEmpty())return 0
    val below=nonZeroSorted.count {it<value}
    return (1+below*4/nonZeroSorted.size).coerceIn(1,4)
}

/** What cleanup did to the notes in view. Hand edits made after cleanup cannot be told from cleanup changes: BabbleScribe does not record them. */
data class InsightCleanupStats(
    val cleaned:Int,val partial:Int,val keptRaw:Int,val notRun:Int,val wordsRemoved:Long,
    val editedByHand:Int,val changedAfterCleanup:Int,
) {
    val ran:Int get()=cleaned+partial
}
