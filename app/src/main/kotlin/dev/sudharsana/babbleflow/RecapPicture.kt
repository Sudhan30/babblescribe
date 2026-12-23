package dev.sudharsana.babbleflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.DateFormat
import android.icu.text.DisplayContext
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.res.ResourcesCompat
import java.text.BreakIterator
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** The one large figure at the top of the picture, with the estimate line when it is the time saved. */
internal data class RecapHero(val value: String, val label: String, val note: String?)

/**
 * Every word the shared picture draws, its chart, and the text a screen reader hears for it. It is built from [RecapFigures] alone, which hold
 * numbers and dates, so no dictated word, note title, contact or app name can reach the picture. The only name in it is BabbleScribe's own.
 */
internal data class RecapPictureText(
    val period: String, val hero: RecapHero?, val rows: List<RecapRow>, val change: String?, val appName: String,
    /** Words in each day of a month or month of a year, empty when the picture has no chart. */
    val bars: List<Long>,
    /** The chart in words. Heard, never drawn. */
    val chart: String?,
    /** What the bars count, drawn above them. */
    val chartCaption: String? = null,
) {
    val lines: List<String>
        get() = listOfNotNull(period, hero?.let { "${it.label}: ${it.value}" }, hero?.note, chart) +
            rows.map { "${it.label}: ${it.value}" } + listOfNotNull(change, appName)
    val description: String get() = lines.joinToString("\n")
}

/** With fewer bars than this to show, a chart says nothing a figure does not. */
internal const val RECAP_CHART_MIN_BARS = 3

internal fun recapPictureText(c: Context, figures: RecapFigures): RecapPictureText {
    val rows = recapRows(c, figures)
    val saved = figures.savedMs?.let {
        RecapHero(insightDuration(c, it), c.getString(R.string.recap_time_saved), c.getString(R.string.insights_saved_note, figures.typingWpm))
    }
    // Without a time saved, the words take the large place and leave the grid.
    val words = if (saved == null) rows.firstOrNull { it.tag == "words" } else null
    val bars = figures.activity?.takeIf { days -> days.count { it > 0 } >= RECAP_CHART_MIN_BARS }.orEmpty()
    return RecapPictureText(
        recapPeriodName(c, figures.period), saved ?: words?.let { RecapHero(it.value, it.label, null) },
        // The busiest time is the longest value, so it goes last, where it can have the whole width.
        rows.filter { it !== words }.sortedBy { it.tag == "busiest" },
        // A picture someone sends shows a comparison only when the words went up. The page shows every one.
        recapChangeLine(c, figures).takeIf { (figures.change ?: 0) > 0 }, c.getString(R.string.app_name), bars,
        if (bars.isEmpty()) null else recapChartDescription(c, figures.period, bars),
        if (bars.isEmpty()) null else c.getString(if (figures.period.grain == InsightGrain.YEAR) R.string.recap_words_per_month else R.string.recap_words_per_day),
    )
}

/** "… The highest: October 5, 200 words." The date follows a colon, so no language has to decline it. */
private fun recapChartDescription(c: Context, period: RecapPeriod, bars: List<Long>): String {
    val most = bars.max()
    // The latest of equal days, as the best day on Insights.
    val index = bars.lastIndexOf(most)
    val year = period.grain == InsightGrain.YEAR
    val date = if (year) period.start.plusMonths(index.toLong()) else period.start.plusDays(index.toLong())
    val format = DateFormat.getInstanceForSkeleton(if (year) "MMMM" else "MMMMd", c.resources.configuration.locales[0])
    format.timeZone = android.icu.util.TimeZone.GMT_ZONE
    format.setContext(DisplayContext.CAPITALIZATION_FOR_MIDDLE_OF_SENTENCE)
    return c.getString(
        if (year) R.string.recap_chart_months else R.string.recap_chart_days,
        format.format(Date.from(date.atStartOfDay(ZoneOffset.UTC).toInstant())), wordsLabel(c, most, count(most)),
    )
}

internal const val RECAP_PICTURE_WIDTH = 1080
internal const val RECAP_PICTURE_HEIGHT = 1350

private const val MARGIN = 48f
private const val INSET = 68f
private const val LEFT = MARGIN + INSET
private const val WIDTH = RECAP_PICTURE_WIDTH - 2 * LEFT
private const val COLUMN_GAP = 48f
private const val COLUMN = (WIDTH - COLUMN_GAP) / 2
private const val CHART_MIN = 150f
private const val CHART_MAX = 300f

/** One run of text in the picture at a size in picture pixels. */
private class Type(private val font: Typeface, private val locale: Locale) {
    fun paint(size: Float, weight: Int, color: Color) = TextPaint(Paint.ANTI_ALIAS_FLAG).also {
        it.typeface = font
        it.fontVariationSettings = "'wght' $weight"
        it.textSize = size
        it.color = color.toArgb()
        it.textLocale = locale
    }

    fun layout(text: String, size: Float, weight: Int, color: Color, width: Float): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint(size, weight, color), width.toInt())
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()

    /** The largest size from [size] down to [floor] at which [text] takes at most [lines] lines and no word is cut in two. */
    fun fit(text: String, size: Float, floor: Float, weight: Int, width: Float, lines: Int): Float {
        var s = size
        while (s > floor && (layout(text, s, weight, Color.Black, width).lineCount > lines || widestPiece(text, paint(s, weight, Color.Black)) > width)) s -= 2f
        return s
    }

    private fun widestPiece(text: String, paint: TextPaint): Float {
        val breaks = BreakIterator.getLineInstance(locale).apply { setText(text) }
        var start = breaks.first()
        var widest = 0f
        var end = breaks.next()
        while (end != BreakIterator.DONE) {
            widest = maxOf(widest, paint.measureText(text.substring(start, end).trimEnd(' ')))
            start = end
            end = breaks.next()
        }
        return widest
    }
}

/** Text placed at a position, measured before anything is drawn. */
private class Placed(val text: StaticLayout, val x: Float, val y: Float)

/** A part of the picture: its height, and the space above it before the spare height is shared out. */
private class Section(
    val height: Float, val gap: Float, val items: List<Placed>, val bars: List<Long> = emptyList(),
    /** Where the bars start, under their caption. */
    val barsTop: Float = 0f,
)

/**
 * The picture, portrait and opaque, in the colours of [scheme], so it reads the same on any background it lands on. Its size is fixed and
 * does not follow the phone's text size: long wording and large numbers shrink until everything fits, the chart takes the height that is
 * left, and a picture with few figures spreads them out.
 */
internal fun drawRecapPicture(c: Context, text: RecapPictureText, scheme: ColorScheme): Bitmap {
    val font = runCatching { ResourcesCompat.getFont(c, R.font.inter) }.getOrNull() ?: Typeface.DEFAULT
    val type = Type(font, c.resources.configuration.locales[0])
    val brand = type.layout(text.appName, 40f, 600, scheme.primary, WIDTH)
    val room = RECAP_PICTURE_HEIGHT - 2 * (MARGIN + INSET) - brand.height - 48f
    var scale = 1f
    var sections = sections(type, text, scheme, scale)
    fun needed() = sections.sumOf { (it.height + it.gap).toDouble() }.toFloat()
    while (needed() > room && scale > 0.5f) {
        scale -= 0.04f
        sections = sections(type, text, scheme, scale)
    }

    // Spare height goes to the chart first, then evenly between the parts.
    val spare = (room - needed()).coerceAtLeast(0f)
    val grown = if (sections.any { it.bars.isNotEmpty() }) minOf(spare, CHART_MAX - CHART_MIN * scale) else 0f
    // Without a chart there is more height to share, so the parts may stand further apart.
    val between = ((spare - grown) / sections.size).coerceAtMost(if (grown > 0f) 72f else 150f)

    val bitmap = Bitmap.createBitmap(RECAP_PICTURE_WIDTH, RECAP_PICTURE_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(scheme.background.toArgb())
    val card = RectF(MARGIN, MARGIN, RECAP_PICTURE_WIDTH - MARGIN, RECAP_PICTURE_HEIGHT - MARGIN)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = scheme.surface.toArgb() }
    canvas.drawRoundRect(card, 48f, 48f, paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 3f
    paint.color = scheme.outlineVariant.toArgb()
    canvas.drawRoundRect(card, 48f, 48f, paint)
    paint.style = Paint.Style.FILL

    fun draw(layout: StaticLayout, x: Float, y: Float) {
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
    var y = MARGIN + INSET
    sections.forEachIndexed { index, section ->
        y += section.gap + if (index == 0) 0f else between
        section.items.forEach { draw(it.text, it.x, y + it.y) }
        var height = section.height
        if (section.bars.isNotEmpty()) {
            height += grown
            drawBars(canvas, section.bars, y + section.barsTop, height - section.barsTop, scheme)
        }
        y += height
    }
    draw(brand, LEFT, RECAP_PICTURE_HEIGHT - MARGIN - INSET - brand.height)
    return bitmap
}

private fun sections(type: Type, text: RecapPictureText, scheme: ColorScheme, scale: Float): List<Section> = buildList {
    val period = type.layout(text.period, type.fit(text.period, 64f * scale, 36f, 600, WIDTH, 1), 600, scheme.onSurface, WIDTH)
    add(Section(period.height.toFloat(), 0f, listOf(Placed(period, LEFT, 0f))))

    text.hero?.let { hero ->
        val value = type.layout(hero.value, type.fit(hero.value, (if (text.bars.isEmpty()) 240f else 168f) * scale, 72f * scale, 700, WIDTH, 1), 700, scheme.primary, WIDTH)
        val label = type.layout(hero.label, 40f * scale, 600, scheme.onSurface, WIDTH)
        val note = hero.note?.let { type.layout(it, 28f * scale, 400, scheme.onSurfaceVariant, WIDTH) }
        var y = 0f
        val placed = listOfNotNull(value, label, note).map { line -> Placed(line, LEFT, y).also { y += line.height + 4f * scale } }
        add(Section(y, 36f * scale, placed))
    }

    if (text.bars.isNotEmpty()) {
        val caption = text.chartCaption?.let { type.layout(it, 28f * scale, 400, scheme.onSurfaceVariant, WIDTH) }
        val top = caption?.let { it.height + 16f * scale } ?: 0f
        add(Section(top + CHART_MIN * scale, 40f * scale, listOfNotNull(caption?.let { Placed(it, LEFT, 0f) }), text.bars, top))
    }

    // Two columns of one value size. A last figure on its own takes the whole width.
    val cells = text.rows.chunked(2)
    if (cells.isNotEmpty()) {
        fun width(row: List<RecapRow>) = if (row.size == 1) WIDTH else COLUMN
        val size = cells.minOf { row -> row.minOf { type.fit(it.value, 60f * scale, 36f * scale, 600, width(row), if (it.tag == "busiest") 2 else 1) } }
        var y = 0f
        val placed = mutableListOf<Placed>()
        cells.forEachIndexed { index, row ->
            val values = row.map { type.layout(it.value, size, 600, scheme.onSurface, width(row)) }
            val labels = row.map { type.layout(it.label, 30f * scale, 400, scheme.onSurfaceVariant, width(row)) }
            if (index > 0) y += 36f * scale
            val under = y + values.maxOf { it.height } + 4f * scale
            values.forEachIndexed { column, value -> placed += Placed(value, LEFT + column * (COLUMN + COLUMN_GAP), y) }
            labels.forEachIndexed { column, label -> placed += Placed(label, LEFT + column * (COLUMN + COLUMN_GAP), under) }
            y = under + labels.maxOf { it.height }
        }
        add(Section(y, 48f * scale, placed))
    }

    text.change?.let {
        val line = type.layout(it, 30f * scale, 400, scheme.onSurfaceVariant, WIDTH)
        add(Section(line.height.toFloat(), 40f * scale, listOf(Placed(line, LEFT, 0f))))
    }
}

/** One bar for each day or month and no axis: the shape of the period. A day without words, and a month still to come, is a short mark. */
private fun drawBars(canvas: Canvas, bars: List<Long>, top: Float, height: Float, scheme: ColorScheme) {
    val gap = if (bars.size > 12) 8f else 20f
    val width = (WIDTH - gap * (bars.size - 1)) / bars.size
    val most = bars.max().toDouble()
    val round = (width / 3).coerceAtMost(10f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    bars.forEachIndexed { index, words ->
        val left = LEFT + index * (width + gap)
        val tall = if (words > 0) (height * (words / most)).roundToInt().toFloat().coerceAtLeast(14f) else 6f
        paint.color = (if (words > 0) scheme.primary else scheme.outlineVariant).toArgb()
        canvas.drawRoundRect(left, top + height - tall, left + width, top + height, minOf(round, tall / 2), minOf(round, tall / 2), paint)
    }
}
