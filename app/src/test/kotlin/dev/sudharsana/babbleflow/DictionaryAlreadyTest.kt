package dev.sudharsana.babbleflow

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** W3 P2.4.2: a quick add of a word the dictionary already has says so instead of claiming it was added. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryAlreadyTest {
    @Test fun `alreadyHas is true for the same word in any case, false for a new word or a new sounds-like`() {
        val words = listOf("Kubera", "Sudharsana | Sudarsana")
        assertTrue(Dictionary.alreadyHas(words, "kubera"))
        assertTrue(Dictionary.alreadyHas(words, "Sudharsana | Sudarsana"))
        assertFalse(Dictionary.alreadyHas(words, "Kubernetes"))
        assertFalse("a new sounds-like spelling is new information", Dictionary.alreadyHas(words, "Sudharsana | Sutarsana"))
        assertFalse(Dictionary.alreadyHas(words, "  "))
    }

    private fun addThroughTheActivity(text: String): String? {
        ShadowToast.reset()
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, text)
        val controller = Robolectric.buildActivity(AddToDictionaryActivity::class.java, intent).create().start().resume()
        try {
            val method = AddToDictionaryActivity::class.java.getDeclaredMethod("add", String::class.java).apply { isAccessible = true }
            method.invoke(controller.get(), text)
        } finally { runCatching { controller.destroy() } }
        return ShadowToast.getTextOfLatestToast()
    }

    @Test fun `a duplicate quick add toasts Already in dictionary and saves nothing new`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences(Prefs.FILE, 0).apply { edit().clear().commit() }
        Dictionary.save(prefs, listOf("Kubera"))
        assertEquals(app.getString(R.string.dictionary_already), addThroughTheActivity("kubera"))
        assertEquals(listOf("Kubera"), Dictionary.load(prefs))
    }

    @Test fun `a new word still says Added to dictionary`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences(Prefs.FILE, 0).apply { edit().clear().commit() }
        assertEquals(app.getString(R.string.dictionary_added), addThroughTheActivity("Kubera"))
        assertEquals(listOf("Kubera"), Dictionary.load(prefs))
    }
}
