package dev.sudharsana.babbleflow

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The floating mic step of the first run: the disclosure comes first, Not now sticks, and the restricted settings help is for non Play installs only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FloatingMicStepTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val whisper = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    private val prefs get() = compose.activity.appPrefs()
    private val originalInstaller = FloatingMicSetup.installer
    private var finished = 0

    @Before fun reset() {
        prefs.edit().clear().commit()
        Settings.Secure.putString(compose.activity.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        File(compose.activity.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(compose.activity, it) }
        DictationOverlayService.instance = null
    }

    @After fun restore() { FloatingMicSetup.installer = originalInstaller }

    private fun studio(): StudioViewModel {
        val c = compose.activity
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "floating-ui-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        return StudioViewModel(c, repo, { StudioViewModelTest.FakeMic() }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { StudioRoute(true, whisper.archive, "This phone") }, { true })
    }

    /** Walks the real first run to its last step: phone choice, an installed model, a granted microphone, skipped practice. */
    private fun walkToFloatingStep() {
        ModelDownloader.modelDir(compose.activity, whisper).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("e"); File(this, "base-decoder.int8.onnx").writeText("d")
        }
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val vm = studio()
        val setup = ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }
        val studioState = vm.state.value // read outside composition (lint StateFlowValueCalledInComposition)
        compose.setContent { BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, studioState, { }, { finished++ }, setup) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Choose a different model").performClick()
        compose.onNodeWithText("Whisper Base (multilingual)").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Polishing").assertIsDisplayed() // the polishing step sits between the model and the microphone
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Try your first dictation").assertIsDisplayed()
        compose.onNodeWithText("Skip practice").performClick()
    }

    private fun resume() = compose.activityRule.scenario.let { s ->
        s.moveToState(Lifecycle.State.STARTED); s.moveToState(Lifecycle.State.RESUMED); compose.waitForIdle()
    }

    private fun enableService() {
        val ours = ComponentName(compose.activity.packageName, DictationOverlayService::class.java.name).flattenToString()
        Settings.Secure.putString(compose.activity.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, ours)
    }

    @Test fun theStepIsPartOfTheFirstRunAfterPractice() {
        walkToFloatingStep()
        compose.onNodeWithText("Dictate in other apps").assertIsDisplayed()
        compose.onNodeWithText("Step 6 of 6", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Tap it to dictate into the field you are in.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Find BabbleScribe in the list and switch it on.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Turn on floating mic").assertIsDisplayed()
        compose.onNodeWithText("Not now").assertIsDisplayed()
        assertEquals(0, finished) // setup is not over until this step is answered
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun theDisclosureShowsBeforeAnySettingsIntentAndDecliningStartsNothing() {
        walkToFloatingStep()
        compose.onNodeWithText("Turn on floating mic").performClick()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.TITLE)).assertExists()
        AccessibilityDisclosure.paragraphs(compose.activity).forEach { compose.onNodeWithText(it).assertExists() }
        assertNull(shadowOf(compose.activity).nextStartedActivity) // nothing opened yet
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.DECLINE)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.TITLE)).assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION)) // declining records nothing and nothing nags
        compose.onNodeWithText("Dictate in other apps").assertIsDisplayed()
        assertEquals(0, finished)
    }

    @Test fun agreeingOpensThisServicesPageOnApi33AndNewer() {
        walkToFloatingStep()
        compose.onNodeWithText("Turn on floating mic").performClick()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.AGREE)).performClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals("android.settings.ACCESSIBILITY_DETAILS_SETTINGS", intent.action)
        val component = ComponentName.unflattenFromString(intent.getStringExtra(Intent.EXTRA_COMPONENT_NAME)!!)!!
        assertEquals(compose.activity.packageName, component.packageName)
        assertEquals("dev.sudharsana.babbleflow.DictationOverlayService", component.className)
        assertEquals(AccessibilityDisclosure.VERSION, prefs.getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0))
    }

    @Test fun olderAndroidGetsThePlainListAndAMissingDetailsPageFallsBackToIt() {
        val c = compose.activity
        assertNull(AccessibilityDisclosure.detailsIntent(c, sdk = 32))
        assertEquals("android.settings.ACCESSIBILITY_DETAILS_SETTINGS", AccessibilityDisclosure.detailsIntent(c, sdk = 33)!!.action)
        // The details page is missing on this device: only the plain list can be started.
        val app = shadowOf(c.application)
        app.checkActivities(true)
        shadowOf(c.packageManager).addResolveInfoForIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply { packageName = "com.android.settings"; name = "Plain" }
        })
        AccessibilityDisclosure.agree(c, direct = true)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(c).nextStartedActivity.action)
    }

    @Test fun notNowSkipsPersistsAndEndsSetup() {
        walkToFloatingStep()
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, finished)
        assertTrue(FloatingMicSetup.skipped(prefs))
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
    }

    @Test fun comingBackWithTheServiceStillOffKeepsTheStepAndOnShowsSuccess() {
        walkToFloatingStep()
        compose.onNodeWithText("Turn on floating mic").performClick()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.AGREE)).performClick()
        resume() // back from settings, switch still off
        compose.onNodeWithText("Floating mic is still off", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Not now").assertIsDisplayed()
        compose.onNodeWithText("Floating mic is on.").assertDoesNotExist()
        assertEquals(0, finished)
        enableService()
        resume()
        compose.onNodeWithText("Floating mic is on.").assertIsDisplayed()
        compose.onNodeWithText("Not now").assertDoesNotExist()
        assertEquals(0, finished)
        compose.onNodeWithText("Finish setup").performClick()
        assertEquals(1, finished)
        assertFalse(FloatingMicSetup.skipped(prefs))
    }

    @Test fun restrictedSettingsHelpShowsForNonPlayInstallsOnly() {
        FloatingMicSetup.installer = { "org.example.store" }
        walkToFloatingStep()
        compose.onNodeWithText("If the switch is greyed out").assertDoesNotExist() // not before a first try
        compose.onNodeWithText("Turn on floating mic").performClick()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.AGREE)).performClick()
        shadowOf(compose.activity).nextStartedActivity
        resume()
        compose.onNodeWithText("If the switch is greyed out").assertIsDisplayed()
        compose.onNodeWithText("Allow restricted settings", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Open App info").performClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${compose.activity.packageName}", intent.dataString)
    }

    @Test fun anInstallWithNoRecordedInstallerAlsoGetsTheHelp() {
        FloatingMicSetup.installer = { null }
        assertTrue(FloatingMicSetup.restrictedHelpApplies(compose.activity, sdk = 33))
        assertFalse(FloatingMicSetup.restrictedHelpApplies(compose.activity, sdk = 32)) // restricted settings begin at Android 13
    }

    @Test fun aGooglePlayInstallNeverSeesTheRestrictedSettingsHelp() {
        FloatingMicSetup.installer = { "com.android.vending" }
        assertFalse(FloatingMicSetup.restrictedHelpApplies(compose.activity, sdk = 35))
        walkToFloatingStep()
        compose.onNodeWithText("Turn on floating mic").performClick()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.AGREE)).performClick()
        resume()
        compose.onNodeWithText("Floating mic is still off", substring = true).assertIsDisplayed()
        compose.onNodeWithText("If the switch is greyed out").assertDoesNotExist()
        compose.onNodeWithText("Open App info").assertDoesNotExist()
    }

    @Test fun backReturnsToPracticeAndAnAlreadyOnServiceShowsSuccessAtOnce() {
        enableService()
        walkToFloatingStep()
        compose.onNodeWithText("Floating mic is on.").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Try your first dictation").assertIsDisplayed()
    }

    @Test fun theRealInstallerLookupReadsTheInstallSource() {
        val c = compose.activity
        val pm = shadowOf(c.packageManager)
        fun installedBy(name: String?) {
            pm.setInstallSourceInfo(c.packageName, null, name)
        }
        installedBy("com.android.vending")
        assertFalse(FloatingMicSetup.restrictedHelpApplies(c, sdk = 35))
        installedBy("org.example.store")
        assertTrue(FloatingMicSetup.restrictedHelpApplies(c, sdk = 35))
    }
}
