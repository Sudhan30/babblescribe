package dev.sudharsana.babbleflow

import android.content.Context
import androidx.annotation.StringRes

/**
 * The note under a connection preset, in the phone's language. A preset's title is a frozen id, so the note is found by title and the stored
 * English [ConnectionPreset.note] is the fallback for any preset this map does not know.
 */
internal object PresetNotes {
    private val byTitle: Map<String, Int> = mapOf(
        "OpenRouter" to R.string.preset_note_openrouter,
        "Groq" to R.string.preset_note_groq,
        "OpenAI" to R.string.preset_note_openai,
        "ElevenLabs" to R.string.preset_note_elevenlabs,
        "Sarvam" to R.string.preset_note_sarvam,
        "Together" to R.string.preset_note_together,
        "Deepgram" to R.string.preset_note_deepgram,
        "Google Gemini" to R.string.preset_note_gemini,
        "Anthropic / Claude" to R.string.preset_note_anthropic,
        "OpenAI Responses" to R.string.preset_note_openai_responses,
        "Ollama / Local Llama" to R.string.preset_note_ollama,
        "Local Whisper server" to R.string.preset_note_local_whisper,
        "Custom OpenAI compatible" to R.string.preset_note_custom_openai,
    )

    @StringRes fun resource(title: String): Int? = byTitle[title]

    fun text(c: Context, preset: ConnectionPreset): String = byTitle[preset.title]?.let { c.getString(it, *emptyArray<Any>()) } ?: preset.note
    internal val titles: Set<String> get() = byTitle.keys
}
