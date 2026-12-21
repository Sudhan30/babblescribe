package dev.sudharsana.babbleflow

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** A quick add of a word the dictionary already has says so, and text from another app is only ever one term. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryAlreadyTest {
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
        assertEquals(app.getString(R.string.dictionary_already), addThroughTheActivity("Kubera"))
        assertEquals(listOf("Kubera"), Dictionary.load(prefs))
    }

    @Test fun `a new word still says Added to dictionary`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences(Prefs.FILE, 0).apply { edit().clear().commit() }
        assertEquals(app.getString(R.string.dictionary_added), addThroughTheActivity("Kubera"))
        assertEquals(listOf("Kubera"), Dictionary.load(prefs))
    }

    private val app get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun prefs(vararg words: String) = app.getSharedPreferences(Prefs.FILE, 0).apply { edit().clear().commit(); Dictionary.save(this, words.toList()) }

    @Test fun `text from another app never becomes dictionary syntax`() {
        for (text in listOf("Bob | the, a", "Bob\nEve | Bob", "ok        | not", "x".repeat(101), "one two three four five six seven", "1234")) {
            val prefs = prefs("Kubera")
            addThroughTheActivity(text)
            assertEquals(text, listOf("Kubera"), Dictionary.load(prefs))
        }
    }

    @Test fun `a different spelling of a saved word is replaced only after a yes`() {
        val prefs = prefs("kubera | cubera")
        val intent = android.content.Intent(android.content.Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(android.content.Intent.EXTRA_PROCESS_TEXT, "Kubera")
        val controller = Robolectric.buildActivity(AddToDictionaryActivity::class.java, intent).create().start().resume()
        try {
            val activity = controller.get()
            AddToDictionaryActivity::class.java.getDeclaredMethod("add", String::class.java).apply { isAccessible = true }.invoke(activity, "Kubera")
            assertEquals("nothing is written before the answer", listOf("kubera | cubera"), Dictionary.load(prefs))
            assertFalse(activity.isFinishing)
            AddToDictionaryActivity::class.java.getDeclaredMethod("save", Dictionary.Entry::class.java).apply { isAccessible = true }
                .invoke(activity, Dictionary.Entry("Kubera", emptyList()))
            assertEquals(listOf("Kubera | cubera"), Dictionary.load(prefs))
        } finally { controller.destroy() }
    }
}
