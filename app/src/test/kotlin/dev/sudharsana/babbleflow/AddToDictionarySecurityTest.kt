package dev.sudharsana.babbleflow

import android.content.Intent
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AddToDictionarySecurityTest {
    @Test fun `the dictionary window permits screenshots before selection is accepted`() {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, "")
        val controller = Robolectric.buildActivity(AddToDictionaryActivity::class.java, intent).create()
        try {
            assertEquals(0, controller.get().window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        } finally { controller.destroy() }
    }

    /** A selection another app sent that cannot be read back: reading it throws, as an extra of a class this app does not have does. */
    private fun unreadable() = object : Intent(ACTION_PROCESS_TEXT) {
        override fun getCharSequenceExtra(name: String?): CharSequence = throw android.os.BadParcelableException("unknown class")
    }

    @Test fun `a selection that cannot be read closes the screen with the no text notice`() {
        val controller = Robolectric.buildActivity(AddToDictionaryActivity::class.java)
        controller.get().intent = unreadable()
        controller.create()
        assertNoText(controller.get())
    }

    @Test fun `a new selection that cannot be read closes the open screen the same way`() {
        val first = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, "word")
        val controller = Robolectric.buildActivity(AddToDictionaryActivity::class.java, first).create()
        controller.newIntent(unreadable())
        assertNoText(controller.get())
    }

    private fun assertNoText(activity: AddToDictionaryActivity) {
        org.junit.Assert.assertTrue(activity.isFinishing)
        assertEquals(activity.getString(R.string.dictionary_no_text), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }
}
