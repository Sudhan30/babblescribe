package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-010 BW-007 H13: the Add correction to dictionary card. Nothing is saved until the person taps Add or Save. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CorrectionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val prefs get() = app.appPrefs()
    private val fix = CorrectionFinder.Correction("Sudarsana", "Sudharsana")
    private var done = 0

    private val originalExpansions = CorrectionOffers.expansionSource
    @Before fun setup() { awaitStartupStamp(app); prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit() }
    @org.junit.After fun restoreSeams() { CorrectionOffers.expansionSource = originalExpansions }

    private fun show(vararg offers: CorrectionFinder.Correction) {
        compose.setContent { BabbleFlowTheme(false) { CorrectionCard(offers.toList(), prefs, { done++ }) } }
        compose.waitForIdle()
    }
    private fun dictionary() = prefs.getString(Dictionary.PREF_KEY, null)
    private fun text(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun input(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    @Test fun `the card shows the new spelling and what was heard and saves nothing by itself`() {
        show(fix)
        compose.onNodeWithTag("correction-term-0").assertTextEquals("Sudharsana")
        compose.onNodeWithText(app.getString(R.string.corr_changed, "Sudarsana")).assertExists()
        assertNull(dictionary())
    }
    @Test fun `Add saves the term alone, without the heard spelling`() {
        show(fix)
        compose.onNodeWithTag("correction-add-0").performClick()
        assertEquals("Sudharsana", dictionary())
        assertEquals(1, done)
    }
    @Test fun `Not now closes the card and leaves the preferences exactly as they were`() {
        prefs.edit().putString(Dictionary.PREF_KEY, "Kubera").commit()
        val before = prefs.all.toMap()
        show(fix)
        compose.onNodeWithTag("correction-not-now").performClick()
        assertEquals(1, done);assertEquals(before, prefs.all.toMap())
    }
    @Test fun `Edit starts with the alias off, previews the exact line and saves exactly that line`() {
        show(fix)
        compose.onNodeWithTag("correction-edit-0").performClick()
        assertEquals("Sudharsana", input("correction-term-input"))
        assertEquals(app.getString(R.string.corr_preview, "Sudharsana"), text("correction-preview"))
        compose.onNodeWithTag("correction-alias").performClick()
        val preview = "Sudharsana | Sudarsana"
        assertEquals(app.getString(R.string.corr_preview, preview), text("correction-preview"))
        compose.onNodeWithTag("correction-save").performClick()
        assertEquals("the preview is what Dictionary.save wrote", preview, dictionary())
    }
    @Test fun `the term can be edited before it is saved`() {
        show(fix)
        compose.onNodeWithTag("correction-edit-0").performClick()
        compose.onNodeWithTag("correction-term-input").performTextClearance(); compose.onNodeWithTag("correction-term-input").performTextInput("Sudharsana S")
        assertEquals(app.getString(R.string.corr_preview, "Sudharsana S"), text("correction-preview"))
        compose.onNodeWithTag("correction-save").performClick()
        assertEquals("Sudharsana S", dictionary())
    }
    @Test fun `Cancel in the editor saves nothing`() {
        show(fix)
        compose.onNodeWithTag("correction-edit-0").performClick(); compose.onNodeWithTag("correction-cancel").performClick()
        assertNull(dictionary());compose.onNodeWithTag("correction-add-0").assertExists()
    }
    @Test fun `the same term in another case asks first and keeps its aliases`() {
        prefs.edit().putString(Dictionary.PREF_KEY, "sudharsana | Sudarsana\nKubera").commit()
        show(CorrectionFinder.Correction("sudharsan", "Sudharsana"))
        compose.onNodeWithTag("correction-add-0").performClick()
        compose.onNodeWithTag("correction-replace").assertExists()
        assertEquals("nothing is written until Replace", "sudharsana | Sudarsana\nKubera", dictionary())
        compose.onNodeWithText(app.getString(R.string.cancel)).performClick()
        assertEquals("sudharsana | Sudarsana\nKubera", dictionary())
        compose.onNodeWithTag("correction-add-0").performClick()
        compose.onNodeWithText(app.getString(R.string.corr_replace)).performClick()
        assertEquals("Sudharsana | Sudarsana\nKubera", dictionary())
        assertEquals(1, done)
    }
    @Test fun `a spelling already in the dictionary is refused with a message and nothing changes`() {
        prefs.edit().putString(Dictionary.PREF_KEY, "Sudharsana").commit()
        show(fix)
        compose.onNodeWithTag("correction-add-0").performClick()
        compose.onNodeWithTag("correction-problem").assertExists();compose.onNodeWithText(app.getString(R.string.corr_problem_already)).assertExists()
        assertEquals("Sudharsana", dictionary());assertEquals(0, done)
    }
    @Test fun `a spelling that belongs to another entry names it`() {
        prefs.edit().putString(Dictionary.PREF_KEY, "Kubera | Sudharsana").commit()
        show(fix)
        compose.onNodeWithTag("correction-add-0").performClick()
        compose.onNodeWithText(app.getString(R.string.corr_problem_other, "Kubera")).assertExists()
    }
    @Test fun `with two offers each is added on its own and the card closes after the last`() {
        show(fix, CorrectionFinder.Correction("iphone", "iPhone"))
        compose.onNodeWithTag("correction-add-0").performClick()
        assertEquals(0, done);compose.onNodeWithTag("correction-term-0").assertTextEquals("iPhone")
        compose.onNodeWithTag("correction-add-0").performClick()
        assertEquals("Sudharsana\niPhone", dictionary());assertEquals(1, done)
    }

    // The gate

    @Test fun `offers come only from an explicit save that changed the text, and never in a private take`() {
        val before = "Tell Sudarsana the build is blocked."; val after = "Tell Sudharsana the build is blocked."
        assertEquals(1, CorrectionOffers.forSave(before, after, false, prefs).size)
        assertTrue("a private take", CorrectionOffers.forSave(before, after, true, prefs).isEmpty())
        assertTrue("text unchanged", CorrectionOffers.forSave(before, before, false, prefs).isEmpty())
        assertTrue("blank result", CorrectionOffers.forSave(before, " ", false, prefs).isEmpty())
        prefs.edit().putString(Dictionary.PREF_KEY, "Sudharsana").commit()
        assertTrue("already in the dictionary", CorrectionOffers.forSave(before, after, false, prefs).isEmpty())
    }
    @Test fun `a note that holds snippet expansions is never mined for corrections`() {
        val before = "Tell Sudarsana the build is blocked."; val after = "Tell Sudharsana the build is blocked."
        assertTrue(CorrectionOffers.forSave(before, after, false, prefs, snippetsUsed = 1).isEmpty())
        assertEquals(1, CorrectionOffers.forSave(before, after, false, prefs, snippetsUsed = 0).size)
    }
    @Test fun `words inside a stored snippet expansion are never offered, even when the note's snippet count was reset`() {
        val before = "My address is 12 Rosewud Lane Springfield"; val after = "My address is 12 Rosewood Lane Springfield"
        assertEquals(1, CorrectionOffers.forSave(before, after, false, prefs).size)
        assertTrue(CorrectionOffers.forSave(before, after, false, prefs, 0, listOf("12 Rosewood Lane\nSpringfield")).isEmpty())
        assertEquals("an unrelated expansion changes nothing", 1, CorrectionOffers.forSave(before, after, false, prefs, 0, listOf("https://meet.example/abc")).size)
    }
    @Test fun `the expansion match ignores case`() {
        val before = "My address is 12 rosewud lane Springfield"; val after = "My address is 12 Rosewood Lane Springfield"
        assertTrue(CorrectionOffers.forSave(before, after, false, prefs, 0, listOf("12 rosewood lane\nspringfield")).isEmpty())
    }
    @Test fun `an offer the dictionary rules would refuse is not shown`() {
        // The dictionary already holds the term as another entry's sounds-like spelling.
        prefs.edit().putString(Dictionary.PREF_KEY, "Kubera | Sudharsana").commit()
        assertTrue(CorrectionOffers.forSave("Tell Sudarsana now", "Tell Sudharsana now", false, prefs).isEmpty())
    }
    @Test fun `the preview of a replace shows the aliases that are kept`() {
        val existing = listOf(Dictionary.Entry("sudharsana", listOf("Sudarsana")))
        assertEquals("Sudharsana | Sudarsana", CorrectionOffers.previewLine(Dictionary.Entry("Sudharsana", emptyList()), existing))
    }

    // The History note, end to end

    private fun openNote(text: String): Pair<TranscriptRepository, TranscriptEntry> {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "cc-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "cv-${UUID.randomUUID()}.db"), cipher))
        val note = TranscriptEntry(id = "n", text = text, reportedLanguage = "en")
        runBlocking { repo.save(note, repo.policy()) }
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, {}) } }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("transcript-text") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.awaitNotePageSettled()
        return repo to note
    }
    /** The state a stuck note page step needs to be read from: the editor's text, whether Save is on, and whether the saved line or the card is up. Read when a wait fails, not before. */
    private fun noteState(): String {
        val field = runCatching { "'" + input("transcript-text") + "'" }.getOrElse { "<no field: ${it.message?.lineSequence()?.firstOrNull()}>" }
        val saves = compose.onAllNodes(hasText("Save changes")).fetchSemanticsNodes().size
        val enabled = compose.onAllNodes(hasText("Save changes") and isEnabled()).fetchSemanticsNodes().size
        val savedLine = compose.onAllNodesWithText("Saved on this phone").fetchSemanticsNodes().size
        val cards = compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().size
        return "field text=$field, Save nodes=$saves, Save enabled nodes=$enabled, saved line nodes=$savedLine, correction card nodes=$cards; now: ${compose.titleState()}, Save top=${compose.saveTop()}; the Save tap: ${lastSaveTap ?: "not made yet"}"
    }
    /** What the page held right before and after the last Save tap ([tapSaveOnNotePage]); in the message of a wait that gave up after it. */
    private var lastSaveTap: String? = null
    /** [waitUntilIdling] that names the step it was waiting for and the field and Save state when it gives up. */
    private fun waitStep(step: String, condition: () -> Boolean) {
        try { compose.waitUntilIdling(condition = condition) }
        catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("gave up waiting for $step; ${noteState()}\n${timeout.message}", timeout) }
    }
    /**
     * Types [fixed] into the open note and taps Save; with [waitForSavedLine] it also waits for the saved line. Every Save flow in this class goes through
     * here, so a timeout always names the step and prints the field text and the Save state.
     *
     * Likely cause of the Save taps that produced no save in CI, not established: the title line. The page reads, on an IO thread, where a title suggestion
     * would go, and when the answer is "nothing to ask" it inserts a line above the text that moves Save down by 73 px. The editor and an enabled Save are
     * there from the first frame, so waiting for them did not wait for it, and a tap that worked out Save's place before the line landed would be released
     * after: no click, no save. That was reproduced only with an injected delay (see [notePageSettled], with the measurements), never seen in a CI log. The
     * failure message now records the title state and Save's position before and after the tap ([lastSaveTap]), which will confirm this or rule it out.
     * The tap waits for the page to settle first. The other waits stay because a tap on a disabled
     * control is dropped without a sound, and the step names say which wait gave up and what the screen held.
     */
    private fun typeFixAndTapSave(fixed: String, waitForSavedLine: Boolean = false) {
        waitStep("the editor to be enabled") { compose.onAllNodes(hasTestTag("transcript-text") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        waitStep("the note page to settle (see notePageSettled)") { compose.notePageSettled() }
        compose.onNodeWithTag("transcript-text").performTextReplacement(fixed)
        waitStep("the field to hold the new text") { input("transcript-text") == fixed }
        waitStep("Save changes to be enabled") { compose.onAllNodes(hasText("Save changes") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        lastSaveTap = compose.tapSaveOnNotePage()
        if (waitForSavedLine) waitStep("the saved line (Saved on this phone) after the Save tap") { compose.onAllNodesWithText("Saved on this phone").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a saved note whose text was fixed shows the card, and a save with no change does not`() {
        openNote("Tell Sudarsana the build is blocked.")
        // Save is not drawn while nothing is edited, so a save with no change cannot happen at all.
        compose.onAllNodesWithText("Save changes").assertCountEquals(0)
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
        typeFixAndTapSave("Tell Sudharsana the build is blocked.")
        waitStep("the save to finish (the saved line, or the card that follows it)") {
            compose.onAllNodesWithText("Saved on this phone").fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().isNotEmpty()
        }
        waitStep("the correction card to show") { compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("correction-term-0").assertTextEquals("Sudharsana")
        assertNull("nothing is saved by showing it", dictionary())
        compose.onNodeWithTag("correction-add-0").performScrollTo().performClick()
        assertEquals("Sudharsana", dictionary())
    }
    /**
     * The card after a save has tappable buttons. Save is gone by then, and the card must not rise into the room Save had, or a second tap on Save lands on
     * "Add to dictionary". Measured from the bottom of the text, so a scroll or a field that grew does not matter.
     */
    @Test fun `the card that follows a save starts below the room Save had`() {
        openNote("Tell Sudarsana the build is blocked.")
        compose.onNodeWithTag("transcript-text").performTextReplacement("Tell Sudharsana the build is blocked.")
        waitStep("Save changes to be enabled") { compose.onAllNodes(hasText("Save changes") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        fun px(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().let { it.positionInRoot.y to it.size.height.toFloat() }
        val textBottomBefore = px("transcript-text").let { it.first + it.second }
        val saveBottom = px("note-save").let { it.first + it.second } - textBottomBefore
        lastSaveTap = compose.tapSaveOnNotePage()
        waitStep("the correction card to show") { compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        val textBottomAfter = px("transcript-text").let { it.first + it.second }
        val cardTop = px("correction-card").first - textBottomAfter
        assertTrue("the card rose into Save's room: starts $cardTop px under the text, Save's room ended at $saveBottom px", cardTop >= saveBottom - 1f)
    }
    @Test fun `a note saved with snippets used shows no card even when a fix was typed`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "cs-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "cw-${UUID.randomUUID()}.db"), cipher))
        val note = TranscriptEntry(id = "n", text = "Tell Sudarsana the build is blocked.", reportedLanguage = "en", snippetsUsed = 1)
        runBlocking { repo.save(note, repo.policy()) }
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, {}) } }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("transcript-text") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.awaitNotePageSettled()
        typeFixAndTapSave("Tell Sudharsana the build is blocked.")
        waitStep("the repository to hold the new text") { runBlocking { repo.entry("n")!!.text } == "Tell Sudharsana the build is blocked." }
        waitStep("the saved line (Saved on this phone)") { compose.onAllNodesWithText("Saved on this phone").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }

    private class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }
    private fun repository(): TranscriptRepository {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        return TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "cc-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "cv-${UUID.randomUUID()}.db"), cipher))
    }
    private fun showNote(repo: TranscriptRepository, controller: StudioViewModel? = null) {
        val note = runBlocking { repo.entry("n")!! }
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, {}, controller = controller) } }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("transcript-text") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.awaitNotePageSettled()
    }
    private fun typeFixAndSave(fixed: String) = typeFixAndTapSave(fixed, waitForSavedLine = true)

    @Test fun `after a version switch a Save shows no card`() {
        val repo = repository()
        // The note differs from its older version by one spelling, so a Save after switching would look like a correction without the guard.
        val first = TranscriptEntry(id = "n", text = "Tell Sudarsana the build is blocked.", reportedLanguage = "en")
        runBlocking { repo.save(first, repo.policy()); repo.update("n", "Tell Sudharsana the build is blocked.", "", false) }
        val older = runBlocking { repo.versionsOf("n") }.first { it.text == first.text }
        showNote(repo)
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-more").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("note-more").performClick()
        // The versions are read off the main thread, so the menu item appears once they are in; then wait for the older version's button.
        compose.waitUntilIdling { compose.onAllNodesWithTag("menu-versions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("use-${older.id}").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("use-${older.id}").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Now using", substring = true).fetchSemanticsNodes().isNotEmpty() }
        // The switch leaves the editor equal to the saved note, so Save is not drawn until the user types; the typed fix after a switch offers no card.
        typeFixAndSave("Tell Sudharsana the build is blocked.")
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }
    @Test fun `after As recognised a Save shows no card`() {
        val repo = repository()
        runBlocking { repo.save(TranscriptEntry(id = "n", text = "Tell Sudarsana the build is blocked.", original = "tell sudarsana the build is blocked", reportedLanguage = "en"), repo.policy()) }
        showNote(repo)
        compose.onNodeWithTag("dock-tools").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitUntilIdling { runCatching { compose.onNodeWithTag("as-recognised").assertIsEnabled() }.isSuccess }
        compose.onNodeWithTag("as-recognised").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Now using as recognised").fetchSemanticsNodes().isNotEmpty() }
        typeFixAndSave("tell Sudharsana the build is blocked")
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }
    @Test fun `a fix inside a stored snippet's text shows no card even though the note's count is zero`() {
        val saved = CorrectionOffers.expansionSource
        CorrectionOffers.expansionSource = { listOf("12 Rosewood Lane\nSpringfield") }
        try {
            val repo = repository()
            runBlocking { repo.save(TranscriptEntry(id = "n", text = "My address is 12 Rosewud Lane Springfield", reportedLanguage = "en"), repo.policy()) }
            showNote(repo)
            typeFixAndSave("My address is 12 Rosewood Lane Springfield")
            compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
        } finally { CorrectionOffers.expansionSource = saved }
    }
    @Test fun `without a stored snippet the same fix shows the card`() {
        val repo = repository()
        runBlocking { repo.save(TranscriptEntry(id = "n", text = "My address is 12 Rosewud Lane Springfield", reportedLanguage = "en"), repo.policy()) }
        CorrectionOffers.expansionSource = { emptyList() }
        showNote(repo)
        typeFixAndSave("My address is 12 Rosewood Lane Springfield")
        compose.waitUntilIdling { compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().isNotEmpty() }
    }
    @Test fun `in a Private session a Save shows no card`() {
        val repo = repository()
        runBlocking { repo.save(TranscriptEntry(id = "n", text = "Tell Sudarsana the build is blocked.", reportedLanguage = "en"), repo.policy()) }
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        val studio = StudioViewModel(StudioController(app, repo, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("x", language = "en") }, { route }, { true }), true)
        studio.privateSession(true)
        showNote(repo, studio)
        typeFixAndSave("Tell Sudharsana the build is blocked.")
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }

    // W3: the problem sits under its own row, the last add is confirmed, and a vanished word does not crash the replace dialog

    @Test fun `a problem shows under the offer it belongs to and not under every row`() {
        prefs.edit().putString(Dictionary.PREF_KEY, "Sudharsana").commit()
        show(fix, CorrectionFinder.Correction("iphone", "iPhone"))
        compose.onNodeWithTag("correction-add-0").performClick()
        compose.onAllNodesWithTag("correction-problem").assertCountEquals(1)
        compose.onNode(hasTestTag("correction-problem") and hasAnyAncestor(hasTestTag("correction-0"))).assertExists()
        compose.onNode(hasTestTag("correction-problem") and hasAnyAncestor(hasTestTag("correction-1"))).assertDoesNotExist()
    }

    @Test fun `the last added correction is confirmed where the card goes away`() {
        show(fix)
        compose.onNodeWithTag("correction-add-0").performClick()
        assertEquals(1, done)
        assertEquals(app.getString(R.string.corr_added), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun `Not now gives no added confirmation`() {
        show(fix)
        compose.onNodeWithTag("correction-not-now").performClick()
        assertNull(org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

}
