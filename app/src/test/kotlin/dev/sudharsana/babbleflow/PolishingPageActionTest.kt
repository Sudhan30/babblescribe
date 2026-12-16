package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * S4: the Polishing page's one action (cases a..d), the switch, the simple consent sheet, downloading progress, On this phone only,
 * sample refusals, and the Custom phone-only line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PolishingPageActionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gib = 1024L * 1024L * 1024L
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B
    private var opened = ""

    @Before fun setup() {
        LocalPolishDownloads.resetForTest()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(c, false)
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        PolishStyles.save(c, PolishStyles.LIGHT)
        File(c.filesDir, "models/polish").deleteRecursively()
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib) }
        opened = ""
    }

    @After fun tearDown() {
        LocalPhoneModel.deviceProvider = LocalPhoneModel::device
        LocalPolishDownloads.resetForTest()
        PhoneOnly.set(c, false)
    }

    private fun installModel(m: LocalPolishModel) {
        val dir = File(c.filesDir, "models/polish").apply { mkdirs() }
        val file = File(dir, m.fileName)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(m.bytes) }
        File(dir, "${m.id}.ok.json").writeText(
            """{"sha256":"${m.sha256}","bytes":${m.bytes},"mtime":${file.lastModified()},"verifiedAt":1,"appVersion":"${BuildConfig.VERSION_NAME}"}""",
        )
    }

    private val phoneModel = PhoneModelLoadProbe()

    /** Shows the page and waits for the phone model check, so a tap on the switch sees the phone the test set up. */
    private fun show() {
        phoneModel.install()
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), 0) { opened = it } } }
        phoneModel.awaitPhoneModelLoaded(compose)
    }

    /**
     * Waits for the action button that opens the phone model dialog. The button that shows while the page still reads the phone for the model a step names
     * ("Open Polishing flow") carries the same tag, so the tag alone is there too early and a tap on it opens no dialog.
     */
    private fun awaitPhoneButton() = compose.waitUntilIdling {
        compose.onAllNodes(hasTestTag("polish-action") and hasText(c.getString(R.string.phone_dialog_title))).fetchSemanticsNodes().isNotEmpty()
    }

    private fun tapSwitch() = compose.onNode(hasText("Polish my dictation") and isToggleable()).performScrollTo().performClick()

    @Test fun `opening the page writes nothing`() {
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        val before = c.appPrefs().all.toMap()
        show()
        assertEquals(before, c.appPrefs().all)
        compose.onNodeWithTag("polish-hint").assertExists()
    }

    @Test fun `case a turns polishing on and adds the installed phone model with no prompt`() {
        installModel(e4b)
        show()
        tapSwitch()
        compose.waitForIdle()
        val flow = PolishFlows.load(c)
        assertTrue(flow.enabled)
        assertTrue(flow.steps.any { it.isPhone && it.model == e4b.id })
        compose.onAllNodesWithText("Add and download").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
    }

    @Test fun `case a as a standing hint adds the phone step with no dialog`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(PolishFlows.load(c).steps.any { it.isPhone && it.model == e4b.id })
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
    }

    @Test fun `case b offers Polish with service, uses simple sheet, and turns polishing on only after Use for polishing`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-1", allowNoKey = true)
        c.saveConnection(openrouter, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, model = "openai/whisper-1"))))
        show()

        // Declining "Not now" leaves polishing off and shows the hint with "Polish with OpenRouter".
        tapSwitch()
        compose.waitForIdle()
        compose.onNodeWithText("Use OpenRouter for polishing?").assertExists()
        compose.onNodeWithText("Use for polishing").assertExists()
        compose.onNodeWithText(c.getString(R.string.use_chip_passes_on, "OpenRouter")).assertExists()
        compose.onNodeWithText("Not now").performClick()
        compose.waitForIdle()
        assertFalse(PolishFlows.load(c).enabled)
        assertTrue(PolishFlows.load(c).steps.isEmpty())
        compose.onNodeWithTag("polish-hint").assertExists()
        compose.onNodeWithTag("polish-action").assertExists()

        // Confirming from the button adds the step (hint disappears); confirming from the switch also turns polishing on.
        tapSwitch()
        compose.waitForIdle()
        compose.onNodeWithText("Use for polishing").performClick()
        compose.waitForIdle()
        val flow = PolishFlows.load(c)
        assertTrue(flow.enabled)
        assertEquals(listOf("or"), flow.steps.map { it.target })
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
    }

    @Test fun `Advanced consent sheet keeps today's title and buttons`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-1", allowNoKey = true)
        c.saveConnection(openrouter, "")
        val conn = Connections.all(c).first { it.id == "or" }
        compose.setContent { BabbleFlowTheme(false) { AddToPolishFlowDialog(c, conn, "openai/gpt-4o-mini", savedNow = true) {} } }
        compose.onNodeWithText("OpenRouter joins your polishing flow as step 1").assertExists()
        compose.onNodeWithText("Add to flow").assertExists()
        compose.onNodeWithText("Save without adding").assertExists()
    }

    @Test fun `case c opens AddPhoneStepDialog and dismissing writes nothing`() {
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.waitUntilIdling { compose.onAllNodesWithText("Polish on this phone").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Cancel").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertTrue(PolishFlows.load(c).steps.isEmpty())
        compose.onNodeWithTag("polish-hint").assertExists()
    }

    @Test fun `case d opens Polishing flow when no other option applies`() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("x86_64"), 12 * gib, 50 * gib) }
        show()
        tapSwitch()
        compose.waitForIdle()
        assertEquals(Routes.POLISH_FLOW, opened)
        assertFalse(PolishFlows.load(c).enabled)
    }

    @Test fun `Custom with only a This phone step counts as nowhere to run`() {
        installModel(e4b)
        PolishFlows.addPhone(c, e4b.id, enable = true)
        PolishStyles.saveCustom(c, "Make bullets")
        show()
        compose.onNodeWithTag("polish-hint").assertExists()
        compose.onNodeWithText("Open Polishing flow").assertExists()
    }

    @Test fun `a This phone step whose model is downloading shows its progress and no hint`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        LocalPolishDownloads.publish(e4b.id, DownloadState.Downloading(0.42f))
        show()
        compose.onNodeWithTag("polish-phone-progress").assertExists()
        compose.onNodeWithText("${e4b.displayName} · Downloading 42%").assertExists()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
    }

    @Test fun `on a phone that could run a larger model, a running download of setupRecommendedModel shows that model and no hint`() {
        // 12 GiB phone would normally pick e4b via LocalPhoneModel.choose, but the step names setupRecommendedModel (e2b).
        val recommended = setupRecommendedModel(LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib))!!
        assertEquals(e2b.id, recommended.id)
        PolishFlows.addPhone(c, recommended.id, enable = true)
        LocalPolishDownloads.publish(recommended.id, DownloadState.Downloading(0.35f))
        show()
        compose.onNodeWithText("${recommended.displayName} · Downloading 35%").assertExists()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
    }

    @Test fun `with On this phone only on, only case a is offered and the paused line shows otherwise`() {
        PhoneOnly.set(c, true)
        val openrouter = ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-1", allowNoKey = true)
        c.saveConnection(openrouter, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, model = "openai/whisper-1"))))

        show()
        tapSwitch()
        compose.waitForIdle()
        assertFalse(PolishFlows.load(c).enabled)
        compose.onNodeWithTag("polish-paused").assertExists()
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)

        // When a model is already on the phone, case a still works under On this phone only.
        compose.activityRule.scenario.recreate()
        installModel(e4b)
        show()
        tapSwitch()
        compose.waitForIdle()
        assertTrue(PolishFlows.load(c).enabled)
    }

    @Test fun `the sample shows Polishing is off while off and never repeats the hint`() {
        show()
        compose.waitUntilIdling { compose.onAllNodesWithTag("sample-refusal").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Polishing is off").assertExists()
        compose.onNodeWithTag("sample-run").assertIsNotEnabled()

        compose.activityRule.scenario.recreate()
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.onNodeWithTag("polish-hint").assertExists()
        compose.onAllNodesWithTag("sample-refusal").assertCountEquals(0)
        compose.onNodeWithTag("sample-run").assertIsNotEnabled()
    }

    @Test fun `the Custom line is hidden when a later step can run Custom`() {
        installModel(e2b)
        val openrouter = ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", allowNoKey = true)
        c.saveConnection(openrouter, "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("phone", addedAt = 1, model = e2b.id), FlowStep("or", addedAt = 2, model = "openai/gpt-4o-mini"))))
        PolishStyles.saveCustom(c, "Make bullets")
        show()
        compose.onAllNodesWithText(c.getString(R.string.polish_style_phone_custom_light, e2b.displayName)).assertCountEquals(0)
    }

    @Test fun `an unsaved Custom choice and its typed text survive a resume and a preference write`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", allowNoKey = true)
        c.saveConnection(openrouter, "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, model = "openai/gpt-4o-mini"))))
        val revision = androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), revision.intValue) { opened = it } } }
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("custom-editor").performTextInput("Make bullets")
        compose.onNodeWithTag("custom-editor").assertExists()
        // The person leaves to copy a prompt and comes back: a resume raises the revision. Another preference write comes with it.
        compose.runOnIdle { c.appPrefs().edit().putBoolean("something_else", true).commit(); revision.intValue++ }
        compose.waitForIdle()
        compose.onNodeWithTag("custom-editor").assertExists().assertTextContains("Make bullets")
        assertEquals(PolishStyles.LIGHT, PolishStyles.storedId(c))
    }

    @Test fun `a style stored elsewhere shows when there is no unsaved choice`() {
        val revision = androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), revision.intValue) { opened = it } } }
        compose.onAllNodesWithTag("custom-editor").assertCountEquals(0)
        compose.runOnIdle { PolishStyles.saveCustom(c, "Make bullets"); revision.intValue++ }
        compose.waitForIdle()
        compose.onNodeWithTag("custom-editor").assertExists()
    }

    @Test fun `Not now then Polish with the service then confirm ends with polishing on`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-1", allowNoKey = true)
        c.saveConnection(openrouter, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, model = "openai/whisper-1"))))
        show()
        tapSwitch()
        compose.waitForIdle()
        compose.onNodeWithText("Not now").performClick()
        compose.waitForIdle()
        assertFalse(PolishFlows.load(c).enabled)
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Use for polishing").performClick()
        compose.waitForIdle()
        val flow = PolishFlows.load(c)
        assertEquals(listOf("or"), flow.steps.map { it.target })
        assertTrue(flow.enabled)
    }

    @Test fun `a cancelled phone download leaves a button to download again`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-action").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-hint").assertExists()
        compose.onNodeWithTag("polish-action").assertExists()
    }

    @Test fun `On this phone only with only a cloud step says polishing is paused`() {
        PhoneOnly.set(c, true)
        val openrouter = ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", allowNoKey = true)
        c.saveConnection(openrouter, "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, model = "openai/gpt-4o-mini"))))
        show()
        compose.onNodeWithTag("polish-paused").assertExists()
    }

    private fun cloudAllowedOffWith(connection: Connection) {
        FakeAndroidKeyStore.install()
        Connections.save(c, connection, "k")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("phone", addedAt = 1))))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse(SpeechFlows.load(c).cloudAllowed)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(connection.id, addedAt = 1, model = "m"))))
        show()
    }

    @Test fun `with Phone and my server only on a public cloud step shows the hint`() {
        try {
            cloudAllowedOffWith(Connection("or", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1"))
            compose.onNodeWithTag("polish-hint").assertExists()
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `with Phone and my server only on a private connection step runs and shows no hint`() {
        try {
            cloudAllowedOffWith(Connection("lan", "Home", ConnectionKind.OPENAI_COMPATIBLE, "https://192.168.1.5:8080/v1"))
            compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `with Phone and my server only on the paired server runs and shows no hint`() {
        try {
            cloudAllowedOffWith(Connection(PAIRED_SERVER_ID, "Server", ConnectionKind.PAIRED, "https://gpu.example.com", allowNoKey = true))
            compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `a step whose connection is gone does not count`() {
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(FlowStep("gone", addedAt = 1, model = "m"))).json().toString()).commit()
        show()
        compose.onNodeWithTag("polish-hint").assertExists()
    }

    @Test fun `a paused phone download is not treated like a cancelled one`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        LocalPolishDownloads.publish(e4b.id, DownloadState.Paused)
        show()
        compose.onNodeWithTag("polish-phone-progress").assertExists()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
    }

    @Test fun `an unsaved Custom choice survives the app being recreated`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", allowNoKey = true)
        c.saveConnection(openrouter, "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, model = "openai/gpt-4o-mini"))))
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), 0) { opened = it } } }
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("custom-editor").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithTag("custom-editor").assertExists()
    }

    private fun saveRawFlow(flow: PolishFlow) { c.appPrefs().edit().putString(PolishFlows.KEY, flow.json().toString()).commit() }

    @Test fun `On this phone only with a phone step whose model is missing offers its download and not the paused line`() {
        PolishFlows.addPhone(c, e2b.id, enable = true)
        PhoneOnly.set(c, true)
        show()
        awaitPhoneButton()
        compose.onAllNodesWithTag("polish-paused").assertCountEquals(0)
        compose.onNodeWithTag("polish-hint").assertExists()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.phone_dialog_body, e2b.displayName)).assertExists()
    }

    @Test fun `On this phone only with a phone step and polishing off opens the download when the switch is turned on`() {
        PolishFlows.addPhone(c, e2b.id, enable = false)
        PhoneOnly.set(c, true)
        show()
        compose.waitForIdle()
        tapSwitch()
        compose.waitForIdle()
        compose.onNodeWithText("Cancel").assertExists()
    }

    @Test fun `the phone button with a step whose connection is gone shows a notice and Open Polishing flow instead of crashing`() {
        installModel(e4b)
        saveRawFlow(PolishFlow(1, true, listOf(FlowStep("gone", addedAt = 1, model = "m"))))
        show()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(PolishFlows.load(c).steps.none { it.isPhone })
        compose.onNodeWithText("Open Polishing flow").assertExists()
        compose.onNodeWithText(c.getString(R.string.polishscr_err_settings)).assertExists()
        compose.onAllNodesWithText("no longer exists", substring = true).assertCountEquals(0)
    }

    @Test fun `a connection that needs a key and has none does not count as able to run`() {
        FakeAndroidKeyStore.install()
        try {
            c.saveConnection(ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "m"), "sk-1")
            SecureKeyStorage.saveProfileApiKey(c, "or", "") // the key is gone, as after a wipe or a restore
            saveRawFlow(PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, model = "m"))))
            show()
            compose.onNodeWithTag("polish-hint").assertExists()
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `a step that was never agreed to does not count as able to run`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "text", "openai", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        c.saveConnection(openrouter, "")
        saveRawFlow(PolishFlow(1, true, listOf(FlowStep("or", addedAt = 0, model = "m"))))
        show()
        compose.onNodeWithTag("polish-hint").assertExists()
    }

    @Test fun `a connection that cannot polish does not count as able to run`() {
        FakeAndroidKeyStore.install()
        try {
            val speechOnly = Connection("dg", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, preset = "Deepgram")
            Connections.save(c, speechOnly, "k")
            saveRawFlow(PolishFlow(1, true, listOf(FlowStep("dg", addedAt = 1, model = "m"))))
            show()
            compose.onNodeWithTag("polish-hint").assertExists()
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `with Light running, tapping Custom unsaved does not say Custom has nowhere to run`() {
        installModel(e4b)
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        assertEquals(PolishStyles.LIGHT, PolishStyles.storedId(c))
    }

    @Test fun `a cancelled E2B step is offered E2B and keeps it, not the larger model`() {
        PolishFlows.addPhone(c, e2b.id, enable = true)
        show()
        awaitPhoneButton()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.phone_dialog_body, e2b.displayName)).assertExists()
        compose.onAllNodesWithText(e4b.displayName, substring = true).assertCountEquals(0)
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(e2b.id, PolishFlows.load(c).steps.single { it.isPhone }.model)
    }

    @Test fun `the unsaved Custom choice stays when the Private session switch changes`() {
        val priv = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), 0, privateSession = priv.value) { opened = it } } }
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("custom-editor").assertExists()
        compose.runOnIdle { priv.value = true }
        compose.waitForIdle()
        compose.onNodeWithTag("custom-editor").assertExists()
    }

    @Test fun `Clear with an unsaved Custom choice keeps the editor and changes no stored style`() {
        show()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("custom-editor").performTextInput("Make bullets")
        compose.onNodeWithTag("custom-clear").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("custom-editor").assertExists()
        assertEquals(PolishStyles.LIGHT, PolishStyles.storedId(c))
    }

    @Test fun `a download that finishes while the page is open leaves no hint, no button and no download needed line`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        // The phone was read with no model: the page offers the download. Then the download runs to its end while the page stays open.
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-action").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { LocalPolishDownloads.publish(e4b.id, DownloadState.Downloading(0.5f)) }
        compose.waitForIdle()
        compose.runOnIdle { installModel(e4b); LocalPolishDownloads.publish(e4b.id, DownloadState.Done) }
        compose.waitForIdle()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-phone-progress").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
        compose.onAllNodesWithText("Needs a model", substring = true).assertCountEquals(0)
    }

    @Test fun `the style line describes the installed model when the step names another one, in both directions`() {
        // Step names E2B (Light only), only E4B (Light and Polished) is installed: Polished runs, so no light only line.
        PolishStyles.save(c, PolishStyles.POLISHED)
        installModel(e4b)
        PolishFlows.addPhone(c, e2b.id, enable = true)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-style-polished").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(c.getString(R.string.polish_style_phone_light_only, e2b.displayName, PolishStyles.displayName(c, PolishStyles.POLISHED))).assertCountEquals(0)
        compose.onAllNodesWithText(c.getString(R.string.polish_style_phone_light_only, e4b.displayName, PolishStyles.displayName(c, PolishStyles.POLISHED))).assertCountEquals(0)
    }

    @Test fun `the style line says light only when the installed model is E2B though the step names E4B`() {
        PolishStyles.save(c, PolishStyles.POLISHED)
        installModel(e2b)
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.polish_style_phone_light_only, e2b.displayName, PolishStyles.displayName(c, PolishStyles.POLISHED))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a step naming E2B with only E4B installed can run and shows no hint, no download needed line and no button`() {
        installModel(e4b)
        PolishFlows.addPhone(c, e2b.id, enable = true)
        show()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-phone-progress").assertCountEquals(0)
    }

    private fun unsavedLine() = c.getString(R.string.lo_custom_unsaved)

    @Test fun `an unsaved Custom says it is not in use, and the line goes when it is saved or another style is picked`() {
        installModel(e4b)
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.onAllNodesWithText(unsavedLine()).assertCountEquals(0)
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithText(unsavedLine()).assertExists()
        compose.onNodeWithTag("polish-style-light").performScrollTo().performClick()
        compose.onAllNodesWithText(unsavedLine()).assertCountEquals(0)
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithText(unsavedLine()).assertExists()
        compose.onNodeWithTag("custom-editor").performTextInput("Make bullets")
        compose.onNodeWithTag("custom-save").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(unsavedLine()).assertCountEquals(0)
    }

    @Test fun `an unsaved Custom shows no line while polishing is off`() {
        show()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onAllNodesWithText(unsavedLine()).assertCountEquals(0)
    }

    @Test fun `an unsaved Custom says it is not in use even when nothing can run`() {
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithText(unsavedLine()).assertExists()
        compose.onNodeWithTag("polish-hint").assertExists()
    }

    @Test fun `a Done entry whose model is not installed stops counting once the phone is read again`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-action").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { LocalPolishDownloads.publish(e4b.id, DownloadState.Done) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-hint").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-action").assertExists()
    }

    @Test fun `a step naming a model that does not fit this phone is offered the model the phone picks`() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 6 * gib, 50 * gib) }
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        awaitPhoneButton()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.phone_dialog_body, e2b.displayName)).assertExists()
        compose.onAllNodesWithText(c.getString(R.string.phone_dialog_body, e4b.displayName)).assertCountEquals(0)
    }

    @Test fun `a step naming E4B is not offered E4B while E2B is downloading`() {
        PolishFlows.addPhone(c, e4b.id, enable = true)
        LocalPolishDownloads.publish(e2b.id, DownloadState.Downloading(0.4f))
        show()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
        compose.onNodeWithText("${e2b.displayName} · Downloading 40%").assertExists()
    }

    @Test fun `with Remove fillers in use and a typed Custom draft, Try it says why it is off`() {
        PolishStyles.save(c, PolishStyles.FILLERS)
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("custom-editor").performTextInput("Make bullets")
        compose.waitUntilIdling { compose.onAllNodesWithTag("sample-refusal").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("sample-run").assertIsNotEnabled()
        compose.onNodeWithTag("sample-refusal").assertTextContains("nowhere to run", substring = true)
    }

    @Test fun `Polish with the service when a connection in the flow is gone shows the one notice and Open Polishing flow`() {
        val openrouter = ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-1", allowNoKey = true)
        c.saveConnection(openrouter, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, model = "openai/whisper-1"))))
        saveRawFlow(PolishFlow(1, true, listOf(FlowStep("gone", addedAt = 1, model = "m"))))
        show()
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.onNodeWithText("Use for polishing").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(c.getString(R.string.polishscr_err_settings)).assertExists()
        compose.onAllNodesWithText("no longer exists", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Open Polishing flow").assertExists()
    }

    @Test fun `the download needed line names the model the button offers`() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 6 * gib, 50 * gib) }
        PolishFlows.addPhone(c, e4b.id, enable = true)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithText("${e2b.displayName} · ", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(e4b.displayName, substring = true).assertCountEquals(0)
    }

    @Test fun `the phone is read again when a different model finishes while the count of finished ones stays the same`() {
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-action").fetchSemanticsNodes().isNotEmpty() }
        val firstReads = phoneModel.reads
        compose.runOnIdle { LocalPolishDownloads.publish(e2b.id, DownloadState.Done) }
        phoneModel.awaitPhoneModelLoadedAfter(compose, firstReads)
        // One finished entry is swapped for another in one step, so the count is still one, and the model that now exists is the one the phone picks.
        val readsBefore = phoneModel.reads
        compose.runOnIdle { installModel(e4b); LocalPolishDownloads.forget(e2b.id); LocalPolishDownloads.publish(e4b.id, DownloadState.Done) }
        // The page reads the phone on a background thread, and the fallback button has the same tag before and after that read: tap only once the read the swap starts is on screen.
        phoneModel.awaitPhoneModelLoadedAfter(compose, readsBefore)
        compose.onNodeWithTag("polish-action").performScrollTo().performClick()
        compose.waitUntilIdling { PolishFlows.load(c).steps.any { it.isPhone } }
        compose.onAllNodesWithText("Cancel").assertCountEquals(0)
    }

    @Test fun `the sample plan refuses instead of throwing when the phone stops fitting between its two reads`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish", model = e4b.id))))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val good = LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib)
        val bad = LocalPolishDevice(listOf("x86_64"), 12 * gib, 50 * gib)
        LocalPhoneModel.deviceProvider = { if (calls.incrementAndGet() == 1) good else bad }
        val plan = PolishSample.plan(c, PolishStyle(PolishStyles.LIGHT), false)
        assertTrue("the second read saw the phone change: $plan", calls.get() >= 2)
        assertTrue(plan is SamplePlan.Refused)
    }
}
