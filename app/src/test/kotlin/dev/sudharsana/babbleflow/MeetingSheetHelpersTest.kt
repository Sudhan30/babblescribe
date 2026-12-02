package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The pure helpers behind the End sheet and the confirm sheet, and the bar mic's key release path. */
class MeetingSheetHelpersTest {
    private fun view(speaker: Boolean, phoneMs: Long = 0, packReady: Boolean = true) =
        PassPlanView("with speakers line", PassPlan.TURNS, packReady, speaker, phoneMs, plainLine = "plain line")

    @Test fun `the sheet shows the line that matches the step that can run`() {
        assertEquals("with speakers line", findSheetUi(view(true), true, false, false, "").line)
        assertEquals("plain line", findSheetUi(view(false), true, false, false, "").line)
    }

    @Test fun `the charging offer needs a slow pass, the offer allowed and a phone not charging`() {
        val slow = MeetingEstimate.CHARGING_OFFER_MS + 1
        assertTrue(findSheetUi(view(true, slow), true, false, false, "").chargingOffer)
        assertFalse(findSheetUi(view(true, slow), false, false, false, "").chargingOffer)
        assertFalse(findSheetUi(view(true, slow), true, true, false, "").chargingOffer)
        assertFalse(findSheetUi(view(true, MeetingEstimate.CHARGING_OFFER_MS), true, false, false, "").chargingOffer)
    }

    @Test fun `the sheet carries the queued flag, the note and the pack state`() {
        val ui = findSheetUi(view(false, packReady = false), true, false, true, "refused")
        assertTrue(ui.queued); assertEquals("refused", ui.note); assertFalse(ui.packReady); assertFalse(ui.hasSpeakerStep)
    }

    @Test fun `the confirm sheet hides a speakers button that can only fail`() {
        assertFalse(confirmCanSend(ConfirmKind.FINISH, false))
        assertFalse(confirmCanSend(ConfirmKind.RETRY, false))
        assertTrue(confirmCanSend(ConfirmKind.FINISH, true))
        assertTrue(confirmCanSend(ConfirmKind.RETRY, true))
        assertTrue("the plain transcript never needs a speaker step", confirmCanSend(ConfirmKind.PLAIN, false))
    }

    private class Fake : BarMicActions {
        val log = mutableListOf<String>()
        override fun start(): Boolean { log += "start"; return true }
        override fun stop() { log += "stop" }
        override fun cancel() { log += "cancel" }
        override fun lockByTap() { log += "lockByTap" }
        override fun lock() { log += "lock" }
    }

    @Test fun `the button leaving the screen with a key held keeps the take`() {
        val f = Fake()
        assertTrue(stopKeyboardTakeOnLeave(true, false, f))
        assertEquals(listOf("stop"), f.log)
    }

    @Test fun `a locked take or no key held is left alone`() {
        val f = Fake()
        assertFalse(stopKeyboardTakeOnLeave(true, true, f)); assertFalse(stopKeyboardTakeOnLeave(false, false, f))
        assertTrue(f.log.isEmpty())
    }

    @Test fun `a meeting offered once is remembered beyond the screen, so Later is not undone`() {
        MeetingOffers.reset()
        assertFalse(MeetingOffers.wasOffered("m1"))
        MeetingOffers.markOffered("m1")
        assertTrue(MeetingOffers.wasOffered("m1")); assertFalse(MeetingOffers.wasOffered("m2"))
        MeetingOffers.reset()
    }
}
