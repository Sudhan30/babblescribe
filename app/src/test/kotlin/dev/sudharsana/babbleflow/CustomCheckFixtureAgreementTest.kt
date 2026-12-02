package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The paired server runs the same file (copied byte for byte) against `validate_custom` and its prompt rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CustomCheckFixtureAgreementTest {
    private val fixture:JSONObject by lazy {
        val stream=checkNotNull(javaClass.classLoader?.getResourceAsStream("cleanup-custom-canaries.json")) {"Missing cleanup-custom-canaries.json test resource"}
        JSONObject(stream.bufferedReader().use {it.readText()})
    }
    @Test fun checkAgreesWithEveryFixtureVerdict() {
        val cases=fixture.getJSONArray("checks");val seen=HashSet<String>()
        for(i in 0 until cases.length()) {
            val case=cases.getJSONObject(i);val name=case.getString("name");val verdict=case.getString("verdict")
            val result=CustomCheck.validate(case.getString("input"),case.getString("output"))
            val actual=when {
                result.accepted && result.text=="" ->"accept_empty"
                result.accepted->"accept"
                else->"reject_"+result.rejection!!.name.lowercase()
            }
            assertEquals(name,verdict,actual)
            if(verdict=="accept")assertEquals(name,case.getString("text"),result.text)
            seen.add(verdict)
        }
        assertTrue(cases.length()>=170)
        assertEquals(setOf("accept","accept_empty","reject_empty","reject_too_long","reject_assistant"),seen)
    }
    @Test fun promptRulesAgreeWithEveryFixtureCase() {
        val cases=fixture.getJSONArray("prompts");val problems=HashSet<String>()
        for(i in 0 until cases.length()) {
            val case=cases.getJSONObject(i);val name=case.getString("name");val prompt=case.getString("prompt")
            val normalized=CustomPrompt.normalize(prompt);val actual=CustomPrompt.problem(normalized)
            assertEquals(name,if(case.isNull("problem"))null else case.getString("problem"),actual?.name?.lowercase())
            if(actual==null)assertEquals(name,case.getString("normalized"),normalized) else problems.add(actual.name)
        }
        assertEquals(CustomPrompt.Problem.entries.map {it.name}.toSet(),problems)
    }
    private fun ranges(name:String):List<List<Int>> {
        val array=fixture.getJSONObject("ranges").getJSONArray(name)
        return (0 until array.length()).map {i->array.getJSONArray(i).let {listOf(it.getInt(0),it.getInt(1))}}
    }
    private fun List<IntRange>.pairs()=map {listOf(it.first,it.last)}
    @Test fun codePointListsMatchTheFixtureSoTheServerUsesTheSameOnes() {
        assertEquals(ranges("blank"),CustomPrompt.BLANK.pairs())
        assertEquals(ranges("control"),CustomPrompt.CONTROL.pairs())
        assertEquals(ranges("default_ignorable"),CustomPrompt.DEFAULT_IGNORABLE.pairs())
        assertEquals(ranges("line_and_paragraph_separators"),CustomPrompt.LINE_AND_PARAGRAPH_SEPARATORS.pairs())
        assertEquals(ranges("private_use"),CustomPrompt.PRIVATE_USE.pairs())
        assertEquals(ranges("unassigned"),CustomPrompt.UNASSIGNED.pairs())
        assertEquals(ranges("joiner_scripts"),CustomPrompt.JOINER_SCRIPTS.pairs())
        assertEquals(ranges("format"),CustomPrompt.FORMAT.pairs())
        assertEquals(ranges("emoji_modifiers"),CustomPrompt.EMOJI_MODIFIERS.pairs())
        assertEquals(ranges("kept_format"),CustomPrompt.KEPT_FORMAT.pairs())
        assertEquals(ranges("emoji_variation_selectors"),CustomPrompt.EMOJI_VARIATION_SELECTORS.pairs())
        assertEquals(ranges("emoji_base"),CustomPrompt.EMOJI_BASE.pairs())
        val trimmed=fixture.getJSONObject("ranges").getJSONArray("trimmed")
        assertEquals((0 until trimmed.length()).map {trimmed.getInt(it).toChar()}.toSet(),CustomPrompt.TRIMMED.toSet())
    }
    @Test fun fixtureDescribesItself() {
        assertTrue(fixture.getString("description").contains("byte for byte"))
        assertTrue(fixture.getJSONObject("format").has("checks") && fixture.getJSONObject("format").has("prompts") && fixture.getJSONObject("format").has("ranges"))
    }
}
