package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every row of the switch table in design share-audio-in, section 2, plus the preselection and the phone estimate. */
class ShareOptionsTest {
    private fun state(
        phoneOnly: Boolean = false, cloudOff: Boolean = false, server: Boolean = true, phoneModel: Boolean = true,
        preferred: ShareDestination? = null, totalMs: Long? = null, flowRunnable: Boolean = true,
    ) = ShareSheetState(phoneOnly, cloudOff, server, phoneModel, preferred, totalMs, flowRunnable)

    // ---- row 1: none on ----

    @Test fun `none on, no cloud row is the paired server then the phone`() {
        val o = shareOptions(state())
        assertTrue(o.noCloud.enabled); assertNull(o.noCloud.block)
        assertEquals(NoCloudWhere.SERVER_THEN_PHONE, o.noCloudWhere)
    }

    @Test fun `none on, the flow row is open`() {
        val o = shareOptions(state())
        assertTrue(o.flow.enabled); assertNull(o.flow.block)
    }

    // ---- row 2: Phone and my server only on ----

    @Test fun `Phone and my server only keeps the no cloud row as the paired server then the phone`() {
        val o = shareOptions(state(cloudOff = true))
        assertTrue(o.noCloud.enabled)
        assertEquals(NoCloudWhere.SERVER_THEN_PHONE, o.noCloudWhere)
    }

    @Test fun `Phone and my server only greys the flow row with that reason`() {
        val o = shareOptions(state(cloudOff = true))
        assertFalse(o.flow.enabled)
        assertEquals(ShareBlock.PHONE_AND_SERVER_ONLY_ON, o.flow.block)
    }

    // ---- row 3: On this phone only on ----

    @Test fun `On this phone only makes the no cloud row the phone alone even with a paired server`() {
        val o = shareOptions(state(phoneOnly = true, server = true))
        assertTrue(o.noCloud.enabled)
        assertEquals(NoCloudWhere.PHONE, o.noCloudWhere)
    }

    @Test fun `On this phone only greys the flow row with that reason`() {
        val o = shareOptions(state(phoneOnly = true))
        assertFalse(o.flow.enabled)
        assertEquals(ShareBlock.PHONE_ONLY_ON, o.flow.block)
    }

    @Test fun `On this phone only wins over Phone and my server only for the flow reason`() {
        val o = shareOptions(state(phoneOnly = true, cloudOff = true))
        assertEquals(ShareBlock.PHONE_ONLY_ON, o.flow.block)
    }

    @Test fun `On this phone only with no phone model greys the no cloud row, the server cannot be asked`() {
        val o = shareOptions(state(phoneOnly = true, server = true, phoneModel = false))
        assertFalse(o.noCloud.enabled)
        assertEquals(ShareBlock.NO_PHONE_MODEL, o.noCloud.block)
        assertNull(o.noCloudWhere)
    }

    // ---- row 4: no paired server ----

    @Test fun `no paired server makes the no cloud row the phone alone`() {
        val o = shareOptions(state(server = false))
        assertTrue(o.noCloud.enabled)
        assertEquals(NoCloudWhere.PHONE, o.noCloudWhere)
    }

    @Test fun `no paired server and Phone and my server only is the phone alone and a greyed flow`() {
        val o = shareOptions(state(server = false, cloudOff = true))
        assertEquals(NoCloudWhere.PHONE, o.noCloudWhere)
        assertEquals(ShareBlock.PHONE_AND_SERVER_ONLY_ON, o.flow.block)
    }

    // ---- row 5: no phone model for the language and no server ----

    @Test fun `no phone model and no server greys the no cloud row`() {
        val o = shareOptions(state(server = false, phoneModel = false))
        assertFalse(o.noCloud.enabled)
        assertEquals(ShareBlock.NO_PHONE_MODEL, o.noCloud.block)
        assertNull(o.noCloudWhere)
    }

    @Test fun `no phone model but a paired server keeps the row open and it waits for the server`() {
        val o = shareOptions(state(server = true, phoneModel = false))
        assertTrue(o.noCloud.enabled)
        assertEquals(NoCloudWhere.SERVER, o.noCloudWhere)
    }

    @Test fun `no phone model leaves the flow row as the switches say`() {
        assertTrue(shareOptions(state(server = false, phoneModel = false)).flow.enabled)
        assertFalse(shareOptions(state(server = false, phoneModel = false, cloudOff = true)).flow.enabled)
    }

    // ---- selection ----

    @Test fun `the last choice is preselected when it can still be used`() {
        assertEquals(ShareDestination.FLOW, shareOptions(state(preferred = ShareDestination.FLOW)).selected)
        assertEquals(ShareDestination.NO_CLOUD, shareOptions(state(preferred = ShareDestination.NO_CLOUD)).selected)
    }

    @Test fun `a first share starts on the no cloud row`() {
        assertEquals(ShareDestination.NO_CLOUD, shareOptions(state(preferred = null)).selected)
    }

    @Test fun `a last choice that a switch now blocks falls back to the other row, never to a refused one`() {
        assertEquals(ShareDestination.NO_CLOUD, shareOptions(state(phoneOnly = true, preferred = ShareDestination.FLOW)).selected)
        assertEquals(ShareDestination.NO_CLOUD, shareOptions(state(cloudOff = true, preferred = ShareDestination.FLOW)).selected)
        assertEquals(ShareDestination.FLOW, shareOptions(state(server = false, phoneModel = false, preferred = ShareDestination.NO_CLOUD)).selected)
    }

    @Test fun `nothing is selected and Start is off when neither row can be used`() {
        val o = shareOptions(state(phoneOnly = true, phoneModel = false, preferred = ShareDestination.FLOW))
        assertNull(o.selected)
        assertFalse(o.canStart)
    }

    @Test fun `no selection is ever a blocked row`() {
        for (phoneOnly in listOf(false, true)) for (cloudOff in listOf(false, true)) for (server in listOf(false, true)) for (model in listOf(false, true))
            for (preferred in listOf(null, ShareDestination.NO_CLOUD, ShareDestination.FLOW)) {
                val o = shareOptions(state(phoneOnly, cloudOff, server, model, preferred))
                when (o.selected) {
                    ShareDestination.NO_CLOUD -> assertTrue("$phoneOnly $cloudOff $server $model $preferred", o.noCloud.enabled)
                    ShareDestination.FLOW -> assertTrue("$phoneOnly $cloudOff $server $model $preferred", o.flow.enabled)
                    null -> assertFalse("$phoneOnly $cloudOff $server $model $preferred", o.noCloud.enabled || o.flow.enabled)
                }
            }
    }

    // ---- the phone estimate ----

    @Test fun `the phone estimate shows only when the phone alone would run it and the length is known`() {
        val ten = 10 * 60_000L
        assertEquals(5, shareOptions(state(server = false, totalMs = ten)).phoneMinutes)
        assertNull("the server would run it first", shareOptions(state(server = true, totalMs = ten)).phoneMinutes)
        assertNull("length unknown", shareOptions(state(server = false, totalMs = null)).phoneMinutes)
        assertNull("blocked row", shareOptions(state(server = false, phoneModel = false, totalMs = ten)).phoneMinutes)
    }

    @Test fun `the phone estimate rounds up and is at least one minute`() {
        assertEquals(1, shareOptions(state(server = false, totalMs = 1_000)).phoneMinutes)
        assertEquals(2, shareOptions(state(server = false, totalMs = 3 * 60_000L + 1)).phoneMinutes)
    }

    @Test fun `On this phone only with a model shows the phone estimate even with a paired server`() {
        assertEquals(5, shareOptions(state(phoneOnly = true, server = true, totalMs = 10 * 60_000L)).phoneMinutes)
    }

    // ---- a flow with no runnable step ----

    @Test fun `a flow with no runnable step is blocked with that reason and never selected, even when it was the last choice`() {
        val o = shareOptions(state(flowRunnable = false, preferred = ShareDestination.FLOW))
        assertFalse(o.flow.enabled); assertEquals(ShareBlock.NO_RUNNABLE_STEP, o.flow.block)
        assertEquals(ShareDestination.NO_CLOUD, o.selected)
    }

    @Test fun `a privacy switch keeps its own reason ahead of the no runnable step reason`() {
        assertEquals(ShareBlock.PHONE_ONLY_ON, shareOptions(state(phoneOnly = true, flowRunnable = false)).flow.block)
        assertEquals(ShareBlock.PHONE_AND_SERVER_ONLY_ON, shareOptions(state(cloudOff = true, flowRunnable = false)).flow.block)
    }

    @Test fun `a runnable flow stays open`() { assertTrue(shareOptions(state(flowRunnable = true)).flow.enabled) }
}
