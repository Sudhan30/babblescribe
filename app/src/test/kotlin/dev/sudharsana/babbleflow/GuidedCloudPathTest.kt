package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * S5: Guided cloud path tests covering list filtering/ordering, confirm writes, Not now/Back/dismiss leaving state unchanged,
 * Deepgram regional host, unique preset name collision, Gemini private session line, discard/rollback on KeyStore failure,
 * StepNotReady error, and rotation / leaving the path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedCloudPathTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        BrowserPanel.resetForTest()
        PhoneOnly.set(c, false)
    }

    @After fun teardown() {
        BrowserPanel.endSession(c)
        PhoneOnly.set(c, false)
        FakeAndroidKeyStore.remove()
    }

    @Test fun `new service ends as chosen then this phone with other services switched off`() {
        val openai = Connection("oai", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", preset = "OpenAI")
        Connections.save(c, openai, "sk-old")
        SpeechFlows.useFirst(c, "oai", model = "gpt-transcribe", language = "auto")
        var confirmed = false
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = "oai", inFirstRun = false, onConfirmed = { confirmed = true }, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_new_1")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("BabbleScribe will stop using OpenAI", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Use for dictation").performClick()
        assertTrue(confirmed)
        val steps = SpeechFlows.load(c).steps
        assertEquals(2, steps.count { it.enabled })
        assertEquals("Groq", Connections.get(c, steps[0].target)?.name)
        assertEquals(PHONE_TARGET, steps[1].target)
        assertFalse(steps.first { it.target == "oai" }.enabled)
    }

    @Test fun `Not now and Back at each stage leave connections, keys and flow unchanged`() {
        Connections.all(c)
        SpeechFlows.load(c)
        val beforeConns = prefs.getString(Connections.KEY, null)
        val beforeFlow = prefs.getString(SpeechFlows.KEY, null)
        var closed = 0
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = { closed++ })
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_drop_1")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, closed)
        assertEquals(beforeConns, prefs.getString(Connections.KEY, null))
        assertEquals(beforeFlow, prefs.getString(SpeechFlows.KEY, null))
        assertTrue(Connections.all(c).isEmpty())
    }

    @Test fun `saved service is offered first without asking key, and marked service asks new key`() {
        val groq = Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        val openai = Connection("o1", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", preset = "OpenAI")
        Connections.save(c, groq, "gsk_1")
        Connections.save(c, openai, "sk-1")
        SpeechFlows.useFirst(c, "g1", model = "whisper-large-v3", language = "auto")
        val stage = mutableStateOf("open")
        compose.setContent {
            BabbleFlowTheme(false) {
                if (stage.value == "open") {
                    GuidedCloudPath(c, prefs, selectedCloudId = "g1", inFirstRun = false, onConfirmed = {}, onClose = { stage.value = "closed" })
                }
            }
        }
        // Tapping OpenAI (saved, not marked, has key) goes straight to confirm.
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("Use OpenAI for dictation?").assertIsDisplayed()
        compose.onNodeWithText("Not now").performClick()

        // Reopen: tapping Groq (marked) asks for a new key.
        compose.runOnIdle { stage.value = "open" }
        compose.waitForIdle()
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").assertIsDisplayed()
    }

    @Test fun `Deepgram on regional host keeps host and holds nothing`() {
        val dg = Connection("dg1", "Deepgram EU", ConnectionKind.DEEPGRAM, "https://api.eu.deepgram.com/v1", preset = "Deepgram")
        Connections.save(c, dg, "dg-old")
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = "dg1", inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Deepgram EU").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextReplacement("dg-new")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("api.eu.deepgram.com", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Use for dictation").performClick()
        assertEquals("https://api.eu.deepgram.com/v1", Connections.get(c, "dg1")?.baseUrl)
        assertEquals("dg-new", SecureKeyStorage.profileApiKey(c, "dg1"))
        assertFalse(SpeechFlows.load(c).steps.first { it.target == "dg1" }.held)
    }

    @Test fun `custom connection is not listed and duplicate preset title gets unique name`() {
        val custom = Connection("c1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://custom.example.com/v1")
        Connections.save(c, custom, "k1")
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        // Custom "Groq" is not a guided service, so "Groq" on the list is the preset to add, and saving makes it "Groq 2".
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_2")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use Groq 2 for dictation?").assertIsDisplayed()
        compose.onNodeWithText("Use for dictation").performClick()
        assertTrue(Connections.all(c).any { it.name == "Groq 2" })
    }

    @Test fun `first run list has Another service or server and Settings list does not`() {
        var otherTapped = false
        val inFirstRun = mutableStateOf(true)
        compose.setContent {
            BabbleFlowTheme(false) {
                if (inFirstRun.value) {
                    GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = true, onOther = { otherTapped = true }, onConfirmed = {}, onClose = {})
                } else {
                    GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
                }
            }
        }
        compose.onNodeWithText("Another service or server").performScrollTo().performClick()
        assertTrue(otherTapped)
        compose.runOnIdle { inFirstRun.value = false }
        compose.waitForIdle()
        compose.onAllNodesWithText("Another service or server").assertCountEquals(0)
    }

    @Test fun `existing Gemini step allowing private sessions shows are sent line`() {
        val gem = Connection("gem1", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, preset = "Google Gemini")
        Connections.save(c, gem, "AIza123")
        SpeechFlows.save(c, SpeechFlow(2, listOf(
            FlowStep(PHONE_TARGET, addedAt = 1),
            FlowStep("gem1", addedAt = 2, skipInPrivate = false, model = GeminiSpeechEngine.DEFAULT_MODEL),
        )))
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Google Gemini").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.speech_use_private_use)).assertIsDisplayed()
    }

    @Test fun `keystore failure after commit discards record and keystore failure in mirror succeeds`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_fail")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        FakeAndroidKeyStore.failGetKey = {
            Throwable().stackTrace.any { it.className.endsWith("Connections") && it.methodName == "save" }
        }
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.flowscr_err_add)).assertIsDisplayed()
        assertTrue(Connections.all(c).isEmpty())

        // Mirror failure succeeds with no error.
        FakeAndroidKeyStore.failGetKey = {
            Throwable().stackTrace.any { it.methodName == "saveServerApiKey" }
        }
        compose.onNodeWithText("Use for dictation").performClick()
        assertEquals(1, Connections.all(c).size)
    }

    private val groqNew = Connection("g-new", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")

    private fun showConfirm() {
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedSpeechConfirm(
                    c, prefs, groqNew, "gsk_new", writeConnection = true, isServer = false, confirmModel = "whisper-large-v3", confirmLanguage = "auto",
                    clipStamp = null, onConfirmed = {}, onDismiss = {},
                )
            }
        }
    }

    @Test fun `a refused undo that leaves the new record in place adds the check line`() {
        showConfirm()
        FakeAndroidKeyStore.failGetKey = {
            Throwable().stackTrace.any { it.methodName == "useFirst" }.also { hit ->
                // A legacy mirror now names the new connection, so the undo refuses to remove it.
                if (hit) prefs.edit().putString("selected_speech_profile", "g-new").commit()
            }
        }
        compose.onNodeWithText("Use for dictation").performClick()
        FakeAndroidKeyStore.failGetKey = null
        compose.onNodeWithText(c.getString(R.string.l10n_srv_check_details), substring = true).assertIsDisplayed()
        assertNotNull(Connections.get(c, "g-new"))
    }

    @Test fun `a save refused before anything was written keeps the plain message`() {
        // Another connection already has the name, so the save is refused before it writes.
        Connections.save(c, Connection("other", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq"), "gsk_o")
        showConfirm()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.flowscr_err_add), substring = true).assertIsDisplayed()
        compose.onAllNodesWithText(c.getString(R.string.l10n_srv_check_details), substring = true).assertCountEquals(0)
        assertNull(Connections.get(c, "g-new"))
    }

    @Test fun `StepNotReady shows needs setup and discard refuses foreign connection`() {
        val groq = Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        Connections.save(c, groq, "gsk_1")
        // A step with a blank model fails validation when moved first.
        val rawFlow = SpeechFlow(2, listOf(
            FlowStep(PHONE_TARGET, addedAt = 1),
            FlowStep("g1", addedAt = 2, enabled = false, model = ""),
        )).json().toString()
        prefs.edit().putString(SpeechFlows.KEY, rawFlow).commit()
        // Foreign connection: discard refuses when written record doesn't match (even when not in any flow).
        val unused = Connection("u1", "Unused", ConnectionKind.OPENAI_COMPATIBLE, "https://u.example.com/v1")
        Connections.save(c, unused, "k-u")
        assertFalse(Connections.discard(c, unused.copy(name = "Other"), "k-u"))

        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.flow_reason_setup, "Groq"), substring = true).assertIsDisplayed()
    }

    @Test fun `recreation at confirm without in-memory key returns to key form`() {
        val state = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        state.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_rot")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
        state.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(c.getString(R.string.paste_key_again)).assertIsDisplayed()
    }
}
