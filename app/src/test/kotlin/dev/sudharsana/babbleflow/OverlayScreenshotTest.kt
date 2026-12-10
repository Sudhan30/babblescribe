package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Builds the real overlay views (collapsed mic, expanded recording HUD, progress pill) off-window, measures and
 * draws them to bitmaps for light and dark. The window itself (WindowManager, touch handling) is not rendered;
 * the views are laid out at the size the live window gives them (248dp by 56dp, or 56dp for the collapsed mic).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayScreenshotTest {
    /** The words of a shot come from the service's own resources, so the picture shows what a phone shows. */
    private class Shot(val name: String, val width: Int, val prepare: (DictationOverlayService) -> Unit)

    private val shots = listOf(
        Shot("idle-mic", 56) {},
        Shot("recording-1m24", 248) { it.previewRecording("1:24", 0.7f) },
        Shot("transcribing-3-of-12", 248) { it.previewPill(PillState(PillKind.PROGRESS, it.getString(R.string.vk_transcribing_progress, 3, 12), spinner = true)) },
        Shot("polishing-2-of-4", 248) { it.previewPill(PillState(PillKind.PROGRESS, it.getString(R.string.vk_polishing_progress, 2, 4), spinner = true)) },
        Shot("inserted", 248) { it.previewPill(PillState(PillKind.DONE, it.getString(R.string.vk_inserted), holdMs = OverlayPill.DONE_MS)) },
        // Words that could not be typed into the field: a notice that tells the person to paste, not the check label.
        Shot("copied", 248) { it.previewPill(PillState(PillKind.NOTICE, it.getString(R.string.overlay_pill_copied_paste), holdMs = OverlayPill.NOTICE_MS)) },
        Shot("notice-polished-11-of-12", 248) { it.previewPill(PillState(PillKind.NOTICE, userText(it, "11 of 12 polished · 1 kept as spoken"), holdMs = OverlayPill.NOTICE_MS)) },
        Shot("error", 248) { it.previewPill(PillState(PillKind.ERROR, "Could not reach your server. Try again.", holdMs = OverlayPill.ERROR_READ_MS, recoverable = true)) },
        Shot("error-chip", 168) { it.previewPill(PillState(PillKind.ERROR, it.getString(OverlayPill.CHIP_RES), recoverable = true, collapsed = true)) },
    )

    /** The recovery panel is its own window, so it is built and drawn apart from the pill: [width] is the window's 300dp. */
    private class PanelShot(val name: String, val state: StudioState, val facts: ErrorFacts)

    private fun failed(kind: FailureKind, delivery: Delivery = Delivery.NOT_SENT) =
        StudioState(phase = StudioPhase.ERROR, source = "overlay", sessionId = "s1", retry = true, failure = StudioFailure(kind, delivery))

    private val panels = listOf(
        // A passing failure with the audio kept: Retry leads.
        PanelShot("panel-offline", failed(FailureKind.OFFLINE), ErrorFacts(audioKept = true)),
        // A rejected key: no Retry, Settings leads to Providers.
        PanelShot("panel-key-rejected", failed(FailureKind.KEY_REJECTED), ErrorFacts(audioKept = true)),
        // The field changed under a take that has words: Copy and Open, never Retry.
        PanelShot("panel-field-changed", failed(FailureKind.OFFLINE).copy(text = StudioText("Hello there")),
            ErrorFacts(targetValid = false, hasText = true, textSaved = true)),
        // The provider may already have processed the audio: Retry is off and the panel says why.
        PanelShot("panel-maybe-processed", failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED), ErrorFacts(audioKept = true)),
        // A private take: nothing saved to open, and the panel says where the audio lives.
        PanelShot("panel-private", failed(FailureKind.OFFLINE), ErrorFacts(privateTake = true)),
    )

    private fun buildService(night: Boolean): DictationOverlayService {
        RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        service.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
        return service
    }

    private fun overlay(service: DictationOverlayService) =
        DictationOverlayService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }.get(service) as FrameLayout

    /** Text views that are visible themselves and through every ancestor (the views are off-window, so isShown is useless). */
    private fun texts(view: View): List<TextView> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun progressBars(view: View): List<android.widget.ProgressBar> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is android.widget.ProgressBar -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { progressBars(view.getChildAt(it)) }
        else -> emptyList()
    }

    /**
     * Robolectric does not run the platform's animated spinner drawable, so an off-window ProgressBar draws nothing.
     * For the picture only, swap in a static 270 degree arc in the same colour, stroke and size. The live view keeps
     * the platform spinner (see DictationOverlayService.showOverlay).
     */
    private fun staticSpinner(view: View, color: Int, density: Float) {
        progressBars(view).forEach { bar ->
            bar.indeterminateDrawable = object : android.graphics.drawable.Drawable() {
                private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE; strokeWidth = 2 * density; strokeCap = android.graphics.Paint.Cap.ROUND; this.color = color
                }
                override fun draw(canvas: Canvas) {
                    val inset = paint.strokeWidth / 2 + 1
                    canvas.drawArc(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset, -60f, 270f, false, paint)
                }
                override fun setAlpha(alpha: Int) {}
                override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
                @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }.also { it.setBounds(0, 0, bar.width, bar.height) }
        }
    }

    private fun draw(service: DictationOverlayService, widthDp: Int): Bitmap {
        val density = service.resources.displayMetrics.density
        val view = overlay(service)
        val w = (widthDp * density).toInt()
        val h = (56 * density).toInt()
        view.alpha = 1f
        view.visibility = View.VISIBLE
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        staticSpinner(view, OverlayStyle(service).accent, density)
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val margin = (16 * density).toInt()
        val bitmap = Bitmap.createBitmap(w + 2 * margin, h + 2 * margin, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ContextCompat.getColor(service, R.color.bf_background))
        canvas.save(); canvas.translate(margin.toFloat(), margin.toFloat())
        // The waveform eases towards its target over successive frames, so draw a few before the real one.
        repeat(20) { view.draw(Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))) }
        view.draw(canvas)
        canvas.restore()
        return bitmap
    }

    private fun drawPanel(service: DictationOverlayService, shot: PanelShot): Pair<Bitmap, OverlayError> {
        val density = service.resources.displayMetrics.density
        val error = OverlayErrors.classify(shot.state, shot.facts) { service.getString(it) }
        val view = service.errorPanelView(error) {}
        val w = (300 * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, w, view.measuredHeight)
        val margin = (16 * density).toInt()
        val bitmap = Bitmap.createBitmap(w + 2 * margin, view.measuredHeight + 2 * margin, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ContextCompat.getColor(service, R.color.bf_background))
        canvas.translate(margin.toFloat(), margin.toFloat())
        view.draw(canvas)
        // Every row is at least 48dp tall and the labels are the actions in order.
        val rows = texts(view).filter { it.isClickable }
        assertEquals(error.actions.size, rows.size)
        rows.forEach { assertTrue("48dp tap target: ${it.text}", it.minHeight >= (48 * density).toInt()) }
        // One sentence, then at most the one line about where the audio is: no second headline, no reason line.
        val lines = texts(view).filter { !it.isClickable }.map { it.text.toString() }
        assertEquals(listOf(error.sentence) + listOfNotNull(error.kept.takeIf { it.isNotBlank() }), lines)
        return bitmap to error
    }

    private fun save(name: String, bitmap: Bitmap) {
        val out = File("../artifacts/screenshots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun render(night: Boolean) {
        val mode = if (night) "dark" else "light"
        val sheets = mutableListOf<Bitmap>()
        for (shot in shots) {
            val service = buildService(night)
            try {
                shot.prepare(service)
                val bitmap = draw(service, shot.width)
                save("overlay-${shot.name}-$mode", bitmap)
                sheets += bitmap
                val style = OverlayStyle(service)
                val density = service.resources.displayMetrics.density
                // The pill body is the surface colour, with ink or accent only in content. Working (progress) is the soft teal container.
                val inside = bitmap.getPixel((bitmap.width / 2), (16 * density).toInt() + 4)
                if (shot.name != "idle-mic" && shot.name != "recording-1m24") assertEquals(
                    "pill surface, $mode", if (shot.name.startsWith("transcribing") || shot.name.startsWith("polishing")) style.accentContainer else style.surface, inside,
                )
                texts(overlay(service)).firstOrNull { it.text.isNotBlank() }?.let { label ->
                    when (shot.name) {
                        "recording-1m24" -> assertEquals("1:24", label.text.toString())
                        "transcribing-3-of-12" -> assertEquals(service.getString(R.string.vk_transcribing_progress, 3, 12), label.text.toString())
                        "polishing-2-of-4" -> assertEquals(service.getString(R.string.vk_polishing_progress, 2, 4), label.text.toString())
                        "inserted" -> assertEquals(service.getString(R.string.vk_inserted), label.text.toString())
                        "copied" -> assertEquals(service.getString(R.string.overlay_pill_copied_paste), label.text.toString())
                        "notice-polished-11-of-12" -> assertEquals(userText(service, "11 of 12 polished · 1 kept as spoken"), label.text.toString())
                        "error-chip" -> assertEquals(service.getString(OverlayPill.CHIP_RES), label.text.toString())
                    }
                    assertEquals(style.ink, label.currentTextColor)
                }
            } finally { service.onDestroy() }
        }
        for (shot in panels) {
            val service = buildService(night)
            try {
                val (bitmap, error) = drawPanel(service, shot)
                save("overlay-${shot.name}-$mode", bitmap)
                sheets += bitmap
            } finally { service.onDestroy() }
        }
        val gap = 8
        val sheet = Bitmap.createBitmap(sheets.maxOf { it.width }, sheets.sumOf { it.height } + gap * sheets.size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(ContextCompat.getColor(RuntimeEnvironment.getApplication(), R.color.bf_background))
        var y = 0
        for (s in sheets) { canvas.drawBitmap(s, 0f, y.toFloat(), null); y += s.height + gap }
        save("overlay-all-$mode", sheet)
        assertTrue(sheet.height > 0)
    }

    @Test fun lightStates() = render(false)
    @Test fun darkStates() = render(true)
}
