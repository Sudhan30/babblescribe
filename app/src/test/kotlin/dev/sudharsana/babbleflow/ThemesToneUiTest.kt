package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemesToneUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    /** The card sits in a scrolling column like the Insights page, so lower controls can be reached. */
    private fun show(content:@androidx.compose.runtime.Composable ()->Unit)=compose.setContent {
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {content()}
    }
    private val zone=ZoneId.of("UTC")
    private val model get()=ThemesFixtures.model(Instant.ofEpochMilli(1_760_313_600_000L+30*86_400_000L),zone)

    @Test fun `flag is false in release whatever the preference says`() {
        val prefs=compose.activity.appPrefs();prefs.edit().putBoolean(DEBUG_THEMES_KEY,true).commit()
        assertTrue(themesFixturesEnabled(true,prefs));assertFalse(themesFixturesEnabled(false,prefs))
        prefs.edit().remove(DEBUG_THEMES_KEY).commit();assertFalse(themesFixturesEnabled(true,prefs))
    }
    @Test fun `before state explains the opt in and shows nothing else`() {
        show {ThemesToneCard(null)}
        compose.onNodeWithText("THEMES AND TONE").assertExists()
        compose.onNodeWithText("See the topics you talk about most",substring=true).assertExists()
        compose.onNodeWithText("Nothing is read until you tap",substring=true).assertExists()
        compose.onAllNodesWithTag("theme-row").assertCountEquals(0)
    }
    @Test fun `rows read as one sentence for TalkBack`() {
        val m=model;assertTrue(m.themes.rows.size in 1..8)
        show {ThemesToneCard(m)}
        val rows=compose.onAllNodesWithTag("theme-row")
        rows.assertCountEquals(m.themes.rows.size)
        m.themes.rows.forEachIndexed {i,row->
            val description=rows[i].fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString(" ")
            assertEquals(themeSentence(org.robolectric.RuntimeEnvironment.getApplication(),row,m.previousLabel),description)
            assertTrue(description.endsWith("Double tap to see the notes."))
            assertTrue(description.contains("percent of analysed words"))
        }
    }
    @Test fun `sentence wording for trends and singular notes`() {
        val row=ThemeRow("School fees","money",listOf("a"),0.12,12,false,ThemeTrend.UP)
        assertEquals("School fees, about 12 percent of analysed words, 1 note, up from September. Double tap to see the notes.",themeSentence(org.robolectric.RuntimeEnvironment.getApplication(),row,"September"))
        assertTrue(themeSentence(org.robolectric.RuntimeEnvironment.getApplication(),row.copy(trend=ThemeTrend.DOWN,noteIds=listOf("a","b")),"September").contains("2 notes, down from September"))
        assertFalse(themeSentence(org.robolectric.RuntimeEnvironment.getApplication(),row.copy(trend=null),"September").contains("from"))
    }
    @Test fun `finding sentence the disclaimer and the list toggle`() {
        val m=model
        show {ThemesToneCard(m)}
        compose.onNodeWithTag("tone-finding").assertTextEquals(m.tone.finding)
        compose.onNodeWithText("A reading of the words in your notes, not your voice. It can be wrong.").assertExists()
        compose.onAllNodesWithText("Week",substring=true).assertCountEquals(0)
        compose.onNodeWithTag("tone-list-toggle").performScrollTo().assertHasClickAction().performClick()
        assertTrue(compose.onAllNodesWithText("Week",substring=true).fetchSemanticsNodes().size==m.tone.weeks.size)
        compose.onNodeWithText("Hide list").assertExists()
    }
    @Test fun `every tone in the legend is named in text`() {
        val m=model
        show {ThemesToneCard(m)}
        m.tone.totals.forEach {(tone,n)->compose.onNodeWithText(toneLabel(tone)).assertExists();assertTrue(n>0)}
    }
    @Test fun `no mood words in the card`() {
        show {ThemesToneCard(model)}
        listOf("mood","emotion","feeling","stress","wellbeing","AI insight","we noticed").forEach {compose.onAllNodesWithText(it,substring=true,ignoreCase=true).assertCountEquals(0)}
    }
    @Test fun `forget asks first and then calls back`() {
        var forgot=0
        show {ThemesToneCard(model,onForget={forgot++})}
        compose.onNodeWithTag("themes-forget").performScrollTo().assertHasClickAction().performClick()
        compose.onNodeWithText("Remove all themes and tone from this phone? Your notes stay. You can run it again.").assertExists()
        assertEquals(0,forgot)
        compose.onNodeWithText("Cancel").performClick();assertEquals(0,forgot)
        compose.onNodeWithTag("themes-forget").performScrollTo().performClick();compose.onNodeWithText("Forget").performClick();assertEquals(1,forgot)
    }
    @Test fun `tapping a row hands over its note ids`() {
        var opened=emptyList<String>();val m=model
        show {ThemesToneCard(m,onOpenNotes={opened=it})}
        compose.onAllNodesWithTag("theme-row")[0].performScrollTo().performClick()
        assertEquals(m.themes.rows[0].noteIds,opened)
    }
}
