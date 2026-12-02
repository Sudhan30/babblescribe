package dev.sudharsana.babbleflow

import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PasteActionTest {
    private val base = listOf(PasteStep.Standard, PasteStep.SetText)

    private fun steps(vararg labels: String?) =
        pasteStepsFor(labels.mapIndexed { i, l -> (0x7f010000 + i) to l })

    @Test fun exactPasteLabelsAreAccepted() {
        assertEquals(base + PasteStep.Custom(0x7f010000), steps("Paste"))
        assertEquals(base + PasteStep.Custom(0x7f010000), steps(" paste "))
    }

    @Test fun lookAlikeLabelsAreRefused() {
        for (label in listOf("Paste and go", "Paste and send", "Paste as plain text", "Pasted", null, "")) {
            assertEquals(label, base, steps(label))
        }
    }

    @Test fun orderIsStandardThenSetTextThenCustom() {
        assertEquals(base + PasteStep.Custom(0x7f010001), steps("Paste and send", "paste"))
    }

    @Test fun frameworkActionsRelabelledPasteAreRefused() {
        val ids = listOf(
            AccessibilityNodeInfo.ACTION_PASTE,
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            AccessibilityNodeInfo.ACTION_CUT,
            AccessibilityNodeInfo.ACTION_CLICK,
            android.R.id.accessibilityActionImeEnter,
            android.R.id.accessibilityActionScrollDown,
        )
        for (id in ids) {
            assertEquals(id.toString(), base, pasteStepsFor(listOf(id to "Paste")))
        }
    }

    @Test fun appOwnIdLabelledPasteIsAccepted() {
        assertEquals(base + PasteStep.Custom(0x7f0a0123), pasteStepsFor(listOf(0x7f0a0123 to "Paste")))
    }
}
