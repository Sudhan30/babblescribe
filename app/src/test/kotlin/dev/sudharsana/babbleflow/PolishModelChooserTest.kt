package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile

/** Choosing the phone polishing model: the saved choice, the Polishing list, its sheet, the This phone row and the licence texts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishModelChooserTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B
    private fun device(mem: Long, abis: List<String> = listOf("arm64-v8a")) = LocalPolishDevice(abis, mem, 50 * gib)
    private val navigated = mutableListOf<String>()

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit()
        PolishFlows.save(app, PolishFlow(1, false, emptyList()))
        LocalPhoneModel.deviceProvider = { device(12 * gib) }
    }
    @After fun tearDown() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device; installed.forEach { removeInstalled(it) }; installed.clear() }

    // A sparse file of the pinned size and a marker that describes it: what isReady reads, with no 2.6 GB write.
    private val installed = mutableListOf<LocalPolishModel>()
    private fun install(m: LocalPolishModel) {
        val dl = LocalModelDownloader(app.filesDir, File(app.cacheDir, "litertlm"))
        dl.dir().mkdirs()
        val f = dl.file(m)
        RandomAccessFile(f, "rw").use { it.setLength(m.bytes) }
        File(dl.dir(), "${m.id}.ok.json").writeText(JSONObject().put("sha256", m.sha256).put("bytes", m.bytes).put("mtime", f.lastModified()).put("verifiedAt", 1L).put("appVersion", BuildConfig.VERSION_NAME).toString())
        installed += m
        assertTrue(dl.isReady(m))
    }
    private fun removeInstalled(m: LocalPolishModel) {
        val dl = LocalModelDownloader(app.filesDir, File(app.cacheDir, "litertlm")); dl.file(m).delete(); File(dl.dir(), "${m.id}.ok.json").delete()
    }
    private fun phoneFlow(model: String = "") = PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish", model = model)))
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun show() = compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { PolishingModelsSection(app, 0, { navigated += it }, {}) } }

    // choose with a saved model

    @Test fun `a saved model that is installed and fits wins over the automatic pick`() {
        // Automatic on a 12 GiB phone is E4B; the saved E2B is installed.
        assertSame(e4b, LocalPhoneModel.choose(device(12 * gib)) { true })
        assertSame(e2b, LocalPhoneModel.choose(device(12 * gib), savedId = e2b.id) { true })
    }

    @Test fun `a saved model that is not installed falls back to today's rule`() {
        assertSame(e4b, LocalPhoneModel.choose(device(12 * gib), savedId = e2b.id) { it === e4b })
        assertSame("nothing installed: the tier", e4b, LocalPhoneModel.choose(device(12 * gib), savedId = e2b.id) { false })
    }

    @Test fun `blank or unknown saved ids read as automatic`() {
        val auto = LocalPhoneModel.choose(device(12 * gib)) { it === e2b }
        assertSame(auto, LocalPhoneModel.choose(device(12 * gib), savedId = "") { it === e2b })
        assertSame(auto, LocalPhoneModel.choose(device(12 * gib), savedId = "  ") { it === e2b })
        assertSame(auto, LocalPhoneModel.choose(device(12 * gib), savedId = "removed-model-9") { it === e2b })
    }

    @Test fun `a saved model that does not fit this phone is ignored`() {
        // E4B needs 7 GiB; on 6 GiB the saved E4B, even when installed, gives way to E2B.
        assertSame(e2b, LocalPhoneModel.choose(device(6 * gib), savedId = e4b.id) { true })
        assertNull("off arm64 nothing is chosen", LocalPhoneModel.choose(device(12 * gib, listOf("x86_64")), savedId = e2b.id) { true })
    }

    @Test fun `the saved model comes from the phone step, and chooseId reads it`() {
        assertNull("no flow step: automatic", LocalPhoneModel.savedId(app))
        PolishFlows.save(app, phoneFlow())
        assertNull("blank model: automatic", LocalPhoneModel.savedId(app))
        PolishFlows.save(app, phoneFlow(e2b.id))
        assertEquals(e2b.id, LocalPhoneModel.savedId(app))
        assertEquals("saved but not installed: today's rule", e4b.id, LocalPhoneModel.chooseId(app))
        install(e2b); install(e4b)
        assertEquals(e2b.id, LocalPhoneModel.chooseId(app))
        PolishFlows.save(app, phoneFlow(e4b.id))
        assertEquals(e4b.id, LocalPhoneModel.chooseId(app))
    }

    // the list

    private fun data(installedIds: Set<String> = emptySet(), saved: String? = null, step: String? = null, dev: LocalPolishDevice = device(12 * gib)) = PolishingModels(dev, installedIds, saved, step)

    @Test fun `rows follow the speed rank, with the speed label of each`() {
        val rows = PolishingList.rows(data(), emptyMap(), "en")
        assertEquals(listOf(e2b.id, e4b.id), rows.map { it.model.id })
        assertEquals(listOf("Fastest", "Slowest"), rows.map { it.speed.text })
        val shuffled = PolishingList.rows(data(), emptyMap(), "en", listOf(e4b, e2b))
        assertEquals("order comes from the rank, not the list", listOf(e2b.id, e4b.id), shuffled.map { it.model.id })
    }

    @Test fun `exactly the recommended model carries the badge`() {
        assertEquals(listOf(true, false), PolishingList.rows(data(), emptyMap(), "en").map { it.recommended })
        // On a 6 GiB phone E4B cannot run, E2B is still the one.
        assertEquals(listOf(true, false), PolishingList.rows(data(dev = device(6 * gib)), emptyMap(), "en").map { it.recommended })
        assertEquals("a phone that fits none recommends none", listOf(false, false), PolishingList.rows(data(dev = device(2 * gib)), emptyMap(), "en").map { it.recommended })
    }

    @Test fun `states cover download, progress, in use, and the gate reason with no download`() {
        val rows = PolishingList.rows(data(), emptyMap(), "en")
        assertTrue(rows.all { it.state is PolishingRowState.NeedsDownload })
        val busy = PolishingList.rows(data(), mapOf(e2b.id to DownloadState.Downloading(0.4f)), "en")
        assertEquals(PolishingRowState.Downloading(0.4f), busy[0].state)
        val inUse = PolishingList.rows(data(setOf(e2b.id), saved = e2b.id, step = "phone-polish"), emptyMap(), "en")
        assertEquals(PolishingRowState.Installed(true), inUse[0].state); assertEquals(PolishingRowState.NeedsDownload(true), inUse[1].state)
        val noStep = PolishingList.rows(data(setOf(e2b.id)), emptyMap(), "en")
        assertEquals("with no phone step nothing is in use", PolishingRowState.Installed(false), noStep[0].state)
        val small = PolishingList.rows(data(dev = device(6 * gib)), emptyMap(), "en")
        assertEquals(PolishingRowState.Unavailable(PhoneModelState.Unavailable(PhoneUnavailable.MEMORY, e4b.minTotalMemBytes)), small[1].state)
        val abi = PolishingList.rows(data(dev = device(12 * gib, listOf("x86_64"))), emptyMap(), "en")
        assertTrue(abi.all { (it.state as PolishingRowState.Unavailable).reason.why == PhoneUnavailable.ABI })
    }

    @Test fun `the summary line and the sheet texts name speed, size, styles and languages`() {
        assertEquals("Fastest · ${sizeText(app, e2b.bytes)} · Light polish", PolishingList.summary(app, e2b, LocalPolishSpeed.FASTEST))
        assertEquals("All languages", PolishingList.languagesText(e2b))
        assertEquals("English", PolishingList.languagesText(e2b.copy(languages = setOf("en")), java.util.Locale.ENGLISH))
    }

    @Test fun `use sets the phone step model and nothing else`() {
        install(e2b); install(e4b)
        PolishFlows.save(app, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 6, id = "phone-polish", enabled = false))))
        val read = PolishingModels.read(app)
        assertEquals("phone-polish", read.phoneStepId)
        assertTrue(PolishingList.use(app, read, e2b))
        val flow = PolishFlows.load(app)
        assertEquals(e2b.id, flow.steps.single().model)
        assertTrue(flow.enabled); assertFalse("the step's switch stays", flow.steps.single().enabled)
    }

    @Test fun `use does nothing for a model that is not on the phone or a flow with no phone step`() {
        install(e2b)
        PolishFlows.save(app, phoneFlow())
        assertFalse("E4B is not installed", PolishingList.use(app, PolishingModels.read(app), e4b))
        assertEquals("", PolishFlows.load(app).steps.single().model)
        PolishFlows.save(app, PolishFlow(1, false, emptyList()))
        assertFalse(PolishingList.use(app, PolishingModels.read(app), e2b))
        assertTrue(PolishFlows.load(app).steps.isEmpty())
    }

    // the screen

    @Test fun `the section lists both models in order with labels, the badge and Download`() {
        show()
        compose.waitUntil(5_000) { exists("polishing-row-${e2b.id}") }
        val y = { id: String -> compose.onNodeWithTag("polishing-row-$id").fetchSemanticsNode().positionInRoot.y }
        assertTrue(y(e2b.id) < y(e4b.id))
        compose.onNodeWithText("Fastest · ${sizeText(app, e2b.bytes)} · Light polish").assertExists()
        compose.onNodeWithText("Slowest · ${sizeText(app, e4b.bytes)} · Light polish, Polished").assertExists()
        assertTrue(exists("polishing-recommended-${e2b.id}"))
        assertFalse(exists("polishing-recommended-${e4b.id}"))
        assertTrue(exists("polishing-download-${e2b.id}") && exists("polishing-download-${e4b.id}"))
        assertTrue("with no phone step the old row stays", exists("polishing-use-it"))
    }

    @Test fun `a phone that cannot run a model shows the reason and no Download for it`() {
        LocalPhoneModel.deviceProvider = { device(6 * gib) }
        show()
        compose.waitUntil(5_000) { exists("polishing-row-${e2b.id}") }
        assertTrue(exists("polishing-reason-${e4b.id}")); assertFalse(exists("polishing-download-${e4b.id}")); assertTrue(exists("polishing-download-${e2b.id}"))
    }

    @Test fun `tapping a downloaded model sets the phone step model, and In use follows`() {
        install(e2b); install(e4b)
        PolishFlows.save(app, phoneFlow())
        show()
        compose.waitUntil(5_000) { exists("polishing-row-${e2b.id}") }
        compose.onNodeWithTag("polishing-row-${e2b.id}").performScrollTo().performClick()
        compose.waitUntil(5_000) { PolishFlows.load(app).steps.single().model == e2b.id }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("polishing-status-${e2b.id}") and hasText("In use"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse("no use-it row once the flow has the step", exists("polishing-use-it"))
    }

    @Test fun `with no phone step a tap on a downloaded model opens its sheet and the flow is untouched`() {
        install(e2b)
        show()
        compose.waitUntil(5_000) { exists("polishing-row-${e2b.id}") }
        compose.onNodeWithTag("polishing-row-${e2b.id}").performScrollTo().performClick()
        compose.waitUntil(5_000) { exists("polishing-sheet") }
        assertTrue(PolishFlows.load(app).steps.isEmpty())
    }

    @Test fun `the sheet shows size, speed, languages, styles, licence and Remove for a downloaded model`() {
        install(e2b)
        show()
        compose.waitUntil(5_000) { exists("polishing-details-${e2b.id}") }
        compose.onNodeWithTag("polishing-details-${e2b.id}").performScrollTo().performClick()
        compose.waitUntil(5_000) { exists("polishing-sheet-licence") }
        compose.onNodeWithText(sizeText(app, e2b.bytes)).assertExists()
        compose.onNodeWithText("Fastest").assertExists(); compose.onNodeWithText("All languages").assertExists()
        compose.onNodeWithText("Light polish").assertExists(); compose.onNodeWithText("Apache License 2.0").assertExists()
        assertTrue(exists("polishing-sheet-remove"))
    }

    @Test fun `the sheet of a model that is not downloaded has no Remove`() {
        show()
        compose.waitUntil(5_000) { exists("polishing-details-${e4b.id}") }
        compose.onNodeWithTag("polishing-details-${e4b.id}").performScrollTo().performClick()
        compose.waitUntil(5_000) { exists("polishing-sheet-licence") }
        assertFalse(exists("polishing-sheet-remove"))
    }

    @Test fun `Remove in the sheet deletes the file and leaves the flow alone`() {
        install(e2b)
        PolishFlows.save(app, phoneFlow(e2b.id))
        show()
        compose.waitUntil(5_000) { exists("polishing-details-${e2b.id}") }
        compose.onNodeWithTag("polishing-details-${e2b.id}").performScrollTo().performClick()
        compose.waitUntil(5_000) { exists("polishing-sheet-remove") }
        compose.onNodeWithTag("polishing-sheet-remove").performClick()
        compose.waitUntil(5_000) { !LocalModelDownloader(app.filesDir, File(app.cacheDir, "litertlm")).isReady(e2b) }
        assertEquals("the saved choice stays; choose falls back while the file is gone", e2b.id, PolishFlows.load(app).steps.single().model)
    }

    @Test fun `the phone step row names the chosen model, or Automatic`() {
        PolishFlows.save(app, phoneFlow())
        compose.setContent { PolishFlowScreen(app, 0, emptyList()) {} }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(app.getString(R.string.phone_model_automatic)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `the phone step row shows the saved model name`() {
        PolishFlows.save(app, phoneFlow(e4b.id))
        compose.setContent { PolishFlowScreen(app, 0, emptyList()) {} }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(e4b.displayName).fetchSemanticsNodes().isNotEmpty() }
    }

    // licences

    @Test fun `every licence maps to a bundled text and the Apache one is the full licence`() {
        for (l in LocalPolishLicence.entries) assertTrue("$l has a text", ModelLicences.text(app, l).isNotBlank())
        val apache = ModelLicences.text(app, LocalPolishLicence.APACHE_2)
        assertTrue(apache.contains("Apache License") && apache.contains("Version 2.0, January 2004") && apache.contains("END OF TERMS AND CONDITIONS"))
        assertEquals("Apache License 2.0", ModelLicences.name(LocalPolishLicence.APACHE_2))
        assertNotEquals(ModelLicences.rawRes(LocalPolishLicence.APACHE_2), ModelLicences.rawRes(LocalPolishLicence.LFM_OPEN))
    }

    @Test fun `every catalog model has a licence text`() {
        for (m in LocalPolishModels.ALL) assertTrue(m.id, ModelLicences.text(app, m.licence).isNotBlank())
    }

    @Test fun `the model licences screen lists only downloaded models and opens the text`() {
        install(e2b)
        assertEquals(listOf(e2b.id), ModelLicences.downloaded(app).map { it.id })
        compose.setContent { ModelLicencesScreen(app) }
        compose.waitUntil(5_000) { exists("model-licence-${e2b.id}") }
        assertFalse(exists("model-licence-${e4b.id}"))
        compose.onNodeWithTag("model-licence-${e2b.id}").performClick()
        compose.onNodeWithTag("model-licence-text-${e2b.id}").assertExists()
    }

    @Test fun `the model licences screen says so when no model is downloaded`() {
        compose.setContent { ModelLicencesScreen(app) }
        compose.waitUntil(5_000) { exists("model-licences-empty") }
    }

    @Test fun `model licences is a registered route under settings`() {
        assertEquals(Routes.MODEL_LICENCES, Routes.resolve("model-licences"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.MODEL_LICENCES))
        assertEquals("Model licences", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.MODEL_LICENCES))
    }
}
