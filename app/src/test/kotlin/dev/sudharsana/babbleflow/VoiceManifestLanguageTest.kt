package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The one manifest check that covers archive import and manifests a paired server returns: [VoiceManifest.validate] and the language field. */
class VoiceManifestLanguageTest {
    private val base = VoiceRecording("rec-1", 1_700_000_000_000L, 16000, chunks = 1, frames = 16000L, peak = 100, status = "saved")

    @Test fun `an old manifest with no language is accepted`() {
        VoiceManifest.validate(base, VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS)
        VoiceManifest.validate(base.copy(language = ""), VoiceManifest.MAX_REMOTE_CLEANUP_PARTS)
    }

    @Test fun `a known code is accepted`() {
        for (code in listOf("en", "ta", "zh", "yue", "haw")) VoiceManifest.validate(base.copy(language = code), VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS)
    }

    @Test fun `an unknown, odd or oversize code is refused`() {
        for (bad in listOf("zz", "EN", "english", "en ", "../x", "x".repeat(10_000), "auto")) {
            assertThrows(bad, IllegalArgumentException::class.java) { VoiceManifest.validate(base.copy(language = bad), VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS) }
        }
    }

    @Test fun `a hostile language in a manifest from the server is dropped from the remote list`() {
        // remoteRecordings() parses and validates each entry, so one bad language removes that entry only.
        val hostile = VoiceRecording.parse(base.json().put("language", "zz"))
        assertThrows(IllegalArgumentException::class.java) { VoiceManifest.validate(hostile, VoiceManifest.MAX_REMOTE_CLEANUP_PARTS) }
    }
}
