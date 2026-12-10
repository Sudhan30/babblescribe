package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.MicOrbState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceKeyboardOrbTest {
    @Test fun idleIsReady() = assertEquals(MicOrbState.READY, micOrbStateOf(PanelUi()))

    @Test fun recordingIsListening() {
        assertEquals(MicOrbState.LISTENING, micOrbStateOf(PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP)))
        assertEquals(MicOrbState.LISTENING, micOrbStateOf(PanelUi(PanelMode.BUSY, StatusId.BUSY_OVERLAY, mic = MicAction.STOP_OTHER)))
    }

    @Test fun workingIsProcessing() {
        assertEquals(MicOrbState.PROCESSING, micOrbStateOf(PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING, mic = MicAction.DISABLED, spinner = true)))
        assertEquals(MicOrbState.PROCESSING, micOrbStateOf(PanelUi(PanelMode.BUSY, StatusId.BUSY_PROCESSING, mic = MicAction.DISABLED, spinner = true)))
    }

    @Test fun resultsMapToInsertedAndError() {
        assertEquals(MicOrbState.INSERTED, micOrbStateOf(PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE)))
        assertEquals(MicOrbState.ERROR, micOrbStateOf(PanelUi(PanelMode.RESULT, StatusId.LITERAL, icon = PillKind.ERROR)))
        assertEquals(MicOrbState.READY, micOrbStateOf(PanelUi(PanelMode.RESULT, StatusId.UNDONE, icon = PillKind.NOTICE)))
    }

    @Test fun blockedFieldsAreBlockedButMicNeededStaysTappable() {
        assertEquals(MicOrbState.BLOCKED, micOrbStateOf(PanelUi(PanelMode.BLOCKED, StatusId.PASSWORD, mic = MicAction.DISABLED)))
        assertEquals(MicOrbState.READY, micOrbStateOf(PanelUi(PanelMode.BLOCKED, StatusId.MIC_NEEDED, mic = MicAction.ALLOW)))
    }

    @Test fun cuesFireOnlyOnTheEnteringTransition() {
        assertEquals(HapticCue.LISTEN, hapticCueFor(MicOrbState.READY, MicOrbState.LISTENING))
        assertEquals(HapticCue.INSERTED, hapticCueFor(MicOrbState.PROCESSING, MicOrbState.INSERTED))
        assertEquals(HapticCue.ERROR, hapticCueFor(MicOrbState.PROCESSING, MicOrbState.ERROR))
        assertNull(hapticCueFor(MicOrbState.LISTENING, MicOrbState.LISTENING))
        assertNull(hapticCueFor(MicOrbState.LISTENING, MicOrbState.PROCESSING))
        assertNull(hapticCueFor(MicOrbState.INSERTED, MicOrbState.READY))
    }

    @Test fun theCuesAreTheSystemConstantsThatFollowTheTouchFeedbackSetting() {
        assertEquals(android.view.HapticFeedbackConstants.GESTURE_START, HapticCue.LISTEN.constant)
        assertEquals(android.view.HapticFeedbackConstants.CONFIRM, HapticCue.INSERTED.constant)
        assertEquals(android.view.HapticFeedbackConstants.REJECT, HapticCue.ERROR.constant)
    }

    @Test fun theFloatingMicOnlyFollowsATakeThatBeganOnIt() {
        assertEquals(MicOrbState.LISTENING, overlayHapticOrb("overlay", StudioPhase.RECORDING))
        assertEquals(MicOrbState.PROCESSING, overlayHapticOrb("overlay", StudioPhase.PROCESSING))
        assertEquals(MicOrbState.ERROR, overlayHapticOrb("overlay", StudioPhase.ERROR))
        assertEquals(MicOrbState.READY, overlayHapticOrb("overlay", StudioPhase.READY))
        assertEquals(MicOrbState.READY, overlayHapticOrb("overlay", StudioPhase.IDLE))
        for (source in listOf("keyboard", "studio", "meeting", "widget", "")) for (phase in StudioPhase.values()) {
            assertEquals("$source $phase", MicOrbState.READY, overlayHapticOrb(source, phase))
        }
    }

    @Test fun previewTagIsUpperCaseCodeOrNullForAuto() {
        assertNull(SpeechPreview("auto", true).tag)
        assertNull(SpeechPreview("", true).tag)
        assertEquals("EN", SpeechPreview("en", true).tag)
        assertEquals("PT", SpeechPreview("pt-BR", false).tag)
    }
}
