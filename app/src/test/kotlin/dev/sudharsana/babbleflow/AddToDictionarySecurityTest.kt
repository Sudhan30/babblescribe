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
}
