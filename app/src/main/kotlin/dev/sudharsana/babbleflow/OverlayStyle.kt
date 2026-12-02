package dev.sudharsana.babbleflow

import android.content.Context
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat

/**
 * Colours and type for the View-based floating overlay, read from the same tokens as the Compose theme
 * (res/values/colors.xml, with values-night for dark). Follows the in app Appearance choice, and the phone's own
 * night mode when that is System. A new instance picks up a switch of either.
 */
internal class OverlayStyle(base: Context, appearance: String = AppearanceMode.read(base)) {
    /** Dark when the in app Appearance says so, or when it is System and the phone is dark. */
    val dark = AppearanceMode.isDark(base, appearance)
    private val context: Context = AppearanceMode.themed(base, appearance)
    private fun color(id: Int) = ContextCompat.getColor(context, id)

    val surface = color(R.color.bf_surface)
    val ink = color(R.color.bf_ink)
    val muted = color(R.color.bf_muted)
    val hairline = color(R.color.bf_hairline)
    val accent = color(R.color.bf_accent)
    val accentContainer = color(R.color.bf_accent_container)
    val onAccent = color(R.color.bf_on_accent)
    val recording = color(R.color.bf_recording)
    val buttonFill = color(R.color.overlay_button_fill)
    val buttonMark = color(R.color.overlay_button_mark)

    /** Inter 400, falling back to the system face if the font cannot load. */
    val regular: Typeface = runCatching { ResourcesCompat.getFont(context, R.font.inter) }.getOrNull() ?: Typeface.DEFAULT

    /** Inter 500 for the timer and pill text. */
    val medium: Typeface = Typeface.create(regular, 500, false)

    companion object {
        /** Tabular figures so the timer does not jitter as digits change. */
        const val TABULAR = "tnum"
    }
}
