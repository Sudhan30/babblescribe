package dev.sudharsana.babbleflow

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The finished look for Settings (docs/designs/finished-look.md, 4a): each board row carries its own badge once, the step pages carry
 * none and repeat no page title, and every string these screens show comes from resources in the phone's language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class SettingsFinishedLookTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private lateinit var history: TranscriptRepository

    @Before fun reset() {
        c.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "finished-look-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun show(step: String) = compose.setContent {
        BabbleFlowTheme(false) {
            when (step) {
                Routes.SETTINGS -> SettingsScreen(c, c.appPrefs(), 0) {}
                Routes.SPEECH -> SpeechSettingsScreen(c, c.appPrefs(), 0) {}
                Routes.POLISHING -> PolishingSettingsScreen(c, c.appPrefs(), 0) {}
                Routes.WRITING -> WritingSettingsScreen(c, c.appPrefs(), 0)
                Routes.TYPING -> TypingSettingsScreen(c, c.appPrefs(), 0) {}
                Routes.ADVANCED -> AdvancedSettingsScreen(c, c.appPrefs(), 0) {}
                else -> MoreSettingsScreen(c, c.appPrefs(), 0, history, emptyList()) {}
            }
        }
    }

    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    @Test fun `each board row has its own badge and the page has only the Privacy badge besides`() {
        show(Routes.SETTINGS)
        for (step in SettingsBoard.steps) compose.onNodeWithTag("settings-badge-$step", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("one badge per row", SettingsBoard.steps.size, SettingsBoard.steps.map { SettingsBoard.badge(it).second }.toSet().size)
        compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun `Speech has one heading and Polishing and Writing repeat no page title and carry no badge`() {
        show(Routes.SPEECH)
        compose.onAllNodes(isHeading).assertCountEquals(1)
        compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(0)
        compose.activityRule.scenario.recreate()
        for (step in listOf(Routes.POLISHING, Routes.WRITING)) {
            show(step)
            // The Polishing page has two headed groups (Polishing style, Try it on a sample) with their Writing badges, and repeats no page title.
            val expected = if (step == Routes.POLISHING) 2 else 0
            compose.onAllNodes(isHeading).assertCountEquals(expected)
            compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(expected)
            compose.activityRule.scenario.recreate()
        }
    }

    @Test fun `Typing has three headed groups and no repeated mic badge`() {
        show(Routes.TYPING)
        compose.onAllNodes(isHeading).assertCountEquals(3)
        compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `More draws no section badge, so no section looks singled out`() {
        show(Routes.MORE)
        compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("settings-appearance").assertIsDisplayed()
    }

    @Test fun `the six Settings screens hold no readable English literals in Kotlin`() {
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }
        // A capitalised phrase of two or more words is wording for a person; the code and comments around it are not.
        val phrase = Regex(""""[A-Z][^"$\\]*[a-z] [a-z][^"]*"""")
        val hits = listOf("SettingsScreen", "SpeechSettingsScreen", "PolishingSettingsScreen", "WritingSettingsScreen", "TypingSettingsScreen", "MoreSettingsScreen", "AdvancedSettingsScreen")
            .flatMap { name ->
                File(dir, "$name.kt").readLines().withIndex()
                    .filter { (_, line) -> !line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/**") } }
                    .filter { (_, line) -> phrase.containsMatchIn(line.substringBefore(" // ")) }
                    .map { (i, line) -> "$name.kt:${i + 1}: ${line.trim()}" }
            }
        assertTrue("move these into values*/strings.xml:\n${hits.joinToString("\n")}", hits.isEmpty())
    }
}

/** In Russian, none of the Settings screens may show an English string from the settings_ resources. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-w412dp-h892dp-xhdpi")
class SettingsLocalisedScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    private fun english(): List<String> {
        val en = c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.ENGLISH) })
        return R.string::class.java.fields.filter { it.name.startsWith("settings_") }
            .map { en.getString(it.getInt(null)) }
            .filter { v -> !v.contains('%') && v.count { it.isLetter() } >= 6 }
    }

    private fun shownText(): List<String> = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    @Before fun reset() { c.appPrefs().edit().clear().commit() }

    @Test fun `the board and the step pages show Russian, never the English wording`() {
        val english = english()
        assertTrue(english.size > 40)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "ru-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        for (step in listOf(Routes.SETTINGS, Routes.SPEECH, Routes.POLISHING, Routes.WRITING, Routes.TYPING, Routes.MORE, Routes.ADVANCED)) {
            compose.setContent {
                BabbleFlowTheme(false) {
                    when (step) {
                        Routes.SETTINGS -> SettingsScreen(c, c.appPrefs(), 0) {}
                        Routes.SPEECH -> SpeechSettingsScreen(c, c.appPrefs(), 0) {}
                        Routes.POLISHING -> PolishingSettingsScreen(c, c.appPrefs(), 0) {}
                        Routes.WRITING -> WritingSettingsScreen(c, c.appPrefs(), 0)
                        Routes.TYPING -> TypingSettingsScreen(c, c.appPrefs(), 0) {}
                        Routes.ADVANCED -> AdvancedSettingsScreen(c, c.appPrefs(), 0) {}
                        else -> MoreSettingsScreen(c, c.appPrefs(), 0, history, emptyList()) {}
                    }
                }
            }
            compose.waitForIdle()
            val shown = shownText()
            assertTrue("$step shows no text", shown.isNotEmpty())
            for (text in shown) for (word in english) {
                assertTrue("$step shows English \"$word\" in \"$text\"", !text.contains(word, ignoreCase = false))
            }
            compose.activityRule.scenario.recreate()
        }
    }

    @Test fun `every settings string differs from English in every language, except proper words that are spelled alike`() {
        val same = setOf(
            "fr" to "settings_more_version", "fr" to "settings_more_licences_title", "fr" to "settings_typing_position_centre",
            "it" to "settings_board_privacy_title", "it" to "settings_more_privacy_title",
        )
        val base = c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.ENGLISH) })
        val fields = R.string::class.java.fields.filter { it.name.startsWith("settings_") }
        for (tag in listOf("es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")) {
            val ctx = c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
            for (f in fields) {
                val en = base.getString(f.getInt(null))
                if (en.replace(Regex("%(?:\\d+\\$)?[sd]|%%"), "").count { it.isLetter() } == 0) continue
                if (tag.substringBefore('-') to f.name in same) continue
                assertTrue("$tag ${f.name} is still English: $en", ctx.getString(f.getInt(null)) != en)
            }
        }
    }
}
