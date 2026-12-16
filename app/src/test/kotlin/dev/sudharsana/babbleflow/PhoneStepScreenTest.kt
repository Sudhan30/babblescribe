package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/** PR 6: the This phone step on the Polishing flow screen, its dialog, its model section and the states of the download. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneStepScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B

    @Before fun seed() {
        LocalPolishDownloads.resetForTest()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        File(c.filesDir, "models/polish").deleteRecursively()
        device(12 * gib)
    }
    @After fun tearDown() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device; LocalPolishDownloads.resetForTest() }

    private fun device(mem: Long, abi: String = "arm64-v8a", free: Long = 50 * gib) { LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf(abi), mem, free) } }
    private val navigated = mutableListOf<String>()
    private fun show() = compose.setContent { PolishFlowScreen(c, 0, emptyList()) { navigated += it } }
    private fun flow() = PolishFlows.load(c)
    private fun string(id: Int, vararg args: Any) = c.getString(id, *args)
    private fun installModel(m: LocalPolishModel) {
        val dir = File(c.filesDir, "models/polish").apply { mkdirs() }
        val file = File(dir, m.fileName)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(m.bytes) }
        File(dir, "${m.id}.ok.json").writeText("""{"sha256":"${m.sha256}","bytes":${m.bytes},"mtime":${file.lastModified()},"verifiedAt":1,"appVersion":"${BuildConfig.VERSION_NAME}"}""")
    }

    // The pure states

    @Test fun `the model state follows the phone, the files and the downloader`() {
        fun d(mem: Long = 12 * gib, abi: String = "arm64-v8a") = LocalPolishDevice(listOf(abi), mem, 50 * gib)
        assertEquals(PhoneModelState.Unavailable(PhoneUnavailable.ABI, 0), phoneModelState(d(abi = "x86_64"), e4b, false, 0, null))
        assertEquals(PhoneModelState.Unavailable(PhoneUnavailable.MEMORY, e2b.minTotalMemBytes), phoneModelState(d(mem = 3 * gib), null, false, 0, null))
        assertEquals(PhoneModelState.NeedsDownload(0), phoneModelState(d(), e4b, false, 0, null))
        assertEquals(PhoneModelState.NeedsDownload(123), phoneModelState(d(), e4b, false, 123, DownloadState.Error("x", DownloadFailure.CANCELLED)))
        assertEquals(PhoneModelState.Downloading(0.4f), phoneModelState(d(), e4b, false, 0, DownloadState.Downloading(0.4f)))
        assertEquals(PhoneModelState.Checking, phoneModelState(d(), e4b, false, 0, DownloadState.Downloading(1f)))
        assertEquals(PhoneModelState.Failed(DownloadFailure.NETWORK), phoneModelState(d(), e4b, false, 0, DownloadState.Error("x", DownloadFailure.NETWORK)))
        assertEquals(PhoneModelState.Failed(DownloadFailure.STORAGE), phoneModelState(d(), e4b, false, 0, DownloadState.Error("x", DownloadFailure.STORAGE)))
        assertEquals(PhoneModelState.Ready, phoneModelState(d(), e4b, true, 0, DownloadState.Downloading(0.3f)))
    }

    // The screen

    @Test fun `a phone with enough memory offers This phone with the model and its size, and nothing else changes`() {
        show()
        compose.onNodeWithTag("add-phone-step").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(string(R.string.phone_add_supporting, e4b.displayName, sizeText(c, e4b.bytes))).assertExists()
        assertTrue("nothing was added by looking", flow().steps.isEmpty())
    }

    @Test fun `adding the step says what it is, then adds it and starts nothing when the model is already there`() {
        installModel(e4b); show()
        compose.onNodeWithTag("add-phone-step").performScrollTo().performClick()
        compose.onNodeWithText(string(R.string.phone_dialog_title)).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_body, e4b.displayName)).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_styles)).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_add)).performClick()
        assertEquals(listOf(PHONE_TARGET), flow().steps.map { it.target })
        assertTrue(flow().steps.single().enabled); assertTrue("added steps sit last", flow().steps.last().isPhone)
        compose.onNodeWithText(string(R.string.phone_this_phone)).assertExists()
        assertFalse(LocalPolishDownloads.isBusy(e4b.id))
    }

    @Test fun `an unavailable phone gives the reason and no way to add`() {
        device(3 * gib); show()
        compose.onNodeWithText(string(R.string.phone_unavailable_memory, gigabytes(e2b.minTotalMemBytes))).performScrollTo().assertExists()
        compose.onNodeWithTag("add-phone-step").performClick()
        compose.onNodeWithText(string(R.string.phone_dialog_unavailable_memory, gigabytes(e2b.minTotalMemBytes))).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_add)).assertDoesNotExist(); compose.onNodeWithText(string(R.string.phone_dialog_add_download)).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.phone_dialog_close)).performClick()
        assertTrue(flow().steps.isEmpty())
    }

    @Test fun `a phone of another architecture says so`() {
        device(12 * gib, abi = "x86_64"); show()
        compose.onNodeWithText(string(R.string.phone_unavailable_abi)).performScrollTo().assertExists()
    }

    @Test fun `the dialog shows the download size, and not enough storage keeps the download off`() {
        device(12 * gib, free = 1 * gib); show()
        compose.onNodeWithTag("add-phone-step").performScrollTo().performClick()
        compose.onNodeWithText(string(R.string.phone_dialog_size, sizeText(c, e4b.bytes))).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_storage, sizeText(c, e4b.bytes + LocalPolishGate.SPARE_STORAGE_BYTES))).assertExists()
        compose.onNodeWithText(string(R.string.phone_dialog_add)).assertExists(); compose.onNodeWithText(string(R.string.phone_dialog_add_download)).assertDoesNotExist()
    }

    @Test fun `a step in the flow shows its model, its state and the model section with Download`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onNodeWithText(string(R.string.phone_this_phone)).performScrollTo().assertExists()
        compose.onNodeWithText(string(R.string.phone_step_note)).assertExists()
        compose.onNodeWithTag("phone-model-section").performScrollTo().assertExists()
        compose.onNodeWithText(string(R.string.phone_model_name_size, e4b.displayName, sizeText(c, e4b.bytes))).assertExists()
        assertEquals("the row and the model section both say it", 2, compose.onAllNodesWithText(string(R.string.phone_status_needs_model), substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithTag("phone-model-download").assertIsEnabled()
        compose.onNodeWithText(string(R.string.phone_model_privacy)).assertExists()
    }

    @Test fun `the step can be reordered and removed like any other step, and removing it keeps the model`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish"))))
        show()
        compose.onNodeWithContentDescription("More for ${string(R.string.phone_this_phone)}").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertTrue(flow().steps.isEmpty()); assertFalse("polishing is switched off with no step", flow().enabled)
        assertTrue("the model file stays on the phone", File(c.filesDir, "models/polish/${e4b.fileName}").exists())
    }

    @Test fun `a download in progress shows its percentage and Cancel, and Checking at the end`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        publish(e4b.id, DownloadState.Downloading(0.42f))
        compose.waitForIdle()
        compose.onAllNodesWithText(string(R.string.phone_model_downloading, 42), substring = true)[0].performScrollTo().assertExists()
        compose.onNodeWithTag("phone-model-progress").assertExists(); compose.onNodeWithTag("phone-model-cancel").assertIsEnabled()
        publish(e4b.id, DownloadState.Downloading(1f)); compose.waitForIdle()
        compose.onAllNodesWithText(string(R.string.phone_model_checking), substring = true)[0].assertExists(); compose.onNodeWithTag("phone-model-cancel").assertIsNotEnabled()
    }

    @Test fun `a failed download says why and Download is offered again`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        publish(e4b.id, DownloadState.Error("x", DownloadFailure.NETWORK)); compose.waitForIdle()
        compose.onAllNodesWithText(string(R.string.phone_model_failed_network), substring = true)[0].performScrollTo().assertExists()
        compose.onNodeWithTag("phone-model-download").assertIsEnabled()
    }

    @Test fun `a ready model offers Check and Remove, and Remove deletes it`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onNodeWithTag("phone-model-check").performScrollTo().assertExists()
        compose.onNodeWithTag("phone-model-remove").performClick()
        assertFalse(File(c.filesDir, "models/polish/${e4b.fileName}").exists())
        compose.onNodeWithTag("phone-model-download").assertExists()
    }

    @Test fun `a restored step on a phone that cannot run the model shows why it is unavailable`() {
        device(3 * gib)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onNodeWithText(string(R.string.phone_status_unavailable), substring = true).performScrollTo().assertExists()
        compose.onNodeWithTag("phone-model-section").assertDoesNotExist()
    }

    private fun publish(id: String, state: DownloadState) = LocalPolishDownloads.publish(id, state)

    @Test fun `with polishing off, a waiting step shows a prompt and one tap turns polishing on`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, false, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onNodeWithText(string(R.string.phone_polishing_off)).assertExists()
        compose.onNodeWithTag("turn-on-polishing").performClick()
        assertTrue(flow().enabled)
        compose.onNodeWithTag("turn-on-polishing").assertDoesNotExist()
    }

    @Test fun `with polishing on or no step, there is no prompt`() {
        show(); compose.onNodeWithTag("turn-on-polishing").assertDoesNotExist()
    }

    // Polishing on and no model: the model section offers the one Download

    @Test fun `with polishing on and no model, the model section offers the only Download and it starts the download`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onAllNodesWithTag("phone-step-download").assertCountEquals(0) // the step row no longer repeats it
        compose.onNodeWithTag("phone-model-download").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("phone-model-download").performClick()
        compose.waitForIdle()
        // A metered connection (the emulated default) asks first.
        if (compose.onAllNodesWithText(string(R.string.phone_dialog_download_mobile)).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText(string(R.string.phone_dialog_download_mobile)).performClick()
        compose.waitForIdle()
        assertTrue("the tap queued the model", LocalPolishDownloads.isBusy(e4b.id))
        compose.onNodeWithTag("phone-model-download").assertDoesNotExist()
    }

    @Test fun `a step row never shows its own Download, whatever the state`() {
        fun none() = compose.onAllNodesWithTag("phone-step-download").assertCountEquals(0)
        PolishFlows.save(c, PolishFlow(1, false, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show(); none()
    }

    @Test fun `a ready model has no Download at all`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onAllNodesWithTag("phone-step-download").assertCountEquals(0)
        compose.onAllNodesWithTag("phone-model-download").assertCountEquals(0)
    }

    @Test fun `an unavailable phone has no Download`() {
        device(3 * gib)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onAllNodesWithTag("phone-step-download").assertCountEquals(0)
        compose.onAllNodesWithTag("phone-model-download").assertCountEquals(0)
    }

    @Test fun `the This phone step opens the Models screen`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        compose.onNodeWithText(string(R.string.phone_this_phone), useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(listOf(Routes.MODELS), navigated)
    }

    // Remove and Check on a busy model

    @Test fun `Remove on a busy model says it is busy and keeps the file`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        val held = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val acquire = LocalModelDownloader::class.java.getDeclaredMethod("acquire", LocalPolishModel::class.java, DownloadJob::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        var failure: Throwable? = null
        val files = c.filesDir; val cache = File(c.cacheDir, "litertlm")
        val holder = Thread {
            try {
                val hold = acquire.invoke(LocalModelDownloader(files, cache), e4b, null, false) as AutoCloseable
                held.countDown(); release.await(); hold.close()
            } catch (t: Throwable) { failure = t; held.countDown() }
        }.apply { start() }
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS)); assertNull("the holder thread: $failure", failure)
        try {
            compose.onNodeWithTag("phone-model-remove").performScrollTo().performClick()
            compose.onNodeWithText(string(R.string.phone_model_busy)).assertExists()
            assertTrue("nothing was removed", File(c.filesDir, "models/polish/${e4b.fileName}").exists())
            compose.onNodeWithTag("phone-model-remove").assertExists()
        } finally { release.countDown(); holder.join(10_000) }
    }

    @Test fun `a check that fails forgets the finished download of that model`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        publish(e4b.id, DownloadState.Done); compose.waitForIdle()
        compose.onNodeWithTag("phone-model-check").performScrollTo().performClick()
        compose.waitUntilIdling { LocalPolishDownloads.states.value[e4b.id] == null }
    }

    @Test fun `a remove that leaves files behind forgets the finished download of that model`() {
        installModel(e4b)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))); show()
        publish(e4b.id, DownloadState.Done); compose.waitForIdle()
        val dir = File(c.filesDir, "models/polish")
        File(dir, ".${e4b.id}.lock").createNewFile()
        dir.setWritable(false) // the files cannot be deleted now, so the remove ends INCOMPLETE
        try {
            compose.onNodeWithTag("phone-model-remove").performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNodeWithText(string(R.string.phone_model_remove_failed)).assertExists()
            assertNull(LocalPolishDownloads.states.value[e4b.id])
        } finally { dir.setWritable(true) }
    }
}
