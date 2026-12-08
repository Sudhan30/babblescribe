package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A cued spoken correction ("Thursday, no sorry, Friday") excuses its "no" only when the output resolves it. The shared vectors are in cleanup-negation-cases.json. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NegationCuedCorrectionTest {
    @Test fun `the reported on phone case is accepted by the cleanup check and the meaning check`() {
        val input="Um so tomorrow, uh, I think we should move the review to Thursday, no sorry, Friday morning, and uh send the draft to Priya before that."
        val output="So tomorrow, I think we should move the review to Friday morning, and send the draft to Priya before that."
        assertEquals(output,FaithfulCleanup.validate(input,output))
        assertTrue(TextMeaning.preserved(input,output))
    }
    @Test fun `a cued correction needs the output to resolve it`() {
        val text="move the review to Thursday, no sorry, Friday morning"
        assertTrue(NegationRules.hasNegation(text)) // no output given: nothing is excused
        assertFalse(NegationRules.hasNegation(text,"Move the review to Friday morning."))
        assertTrue(NegationRules.hasNegation(text,"Move the review to Thursday morning."))
        assertTrue(NegationRules.hasNegation(text,"Move the review to Thursday or Friday morning."))
        assertTrue(NegationRules.hasNegation("send it to Priya, no sorry, Ravi","Send it to Priya and Ravi."))
        assertFalse(NegationRules.hasNegation("send it to Priya, no sorry, Ravi","Send it to Ravi."))
        assertTrue(NegationRules.hasNegation("is it Priya, no, Ravi will come","Ravi will come.")) // a name needs the cue
    }
    @Test fun `the review attacks stay refused`() {
        val attacks=listOf(
            "Can Priya join the call? Priya, no sorry, Ravi can." to "Priya and Ravi can join the call.",
            "Can you do Thursday? Thursday, no sorry, Friday I can." to "I can do Thursday and Friday.",
            "Ship on Friday, no wait, Friday is bad" to "Ship on Friday.",
            "Delete the files? Delete, no wait, Keep them." to "Delete the files and keep them.",
            "you may, no sorry, may go" to "You may go.",
            "Do we ship in May? May, no wait, June." to "We ship in May and June.")
        for((input,output) in attacks)assertThrows(input,IllegalArgumentException::class.java) {FaithfulCleanup.validate(input,output)}
    }
    @Test fun `other forms of the retracted word and fillers stay refused`() {
        val attacks=listOf(
            "Can you do Thursdays? Thursday, no sorry, Friday." to "I can do Thursdays and Friday.",
            "Can you do Thurs? Thursday, no sorry, Friday." to "I can do Thurs and Friday.",
            "Do we launch in Sept? September, no sorry, October." to "We launch in Sept and October.",
            "Is it Priya's turn? Hmm, Priya, no sorry, Ravi." to "It is Priya's turn, then Ravi.",
            "Are the Patels coming? So, Patel, no sorry, Shah." to "The Patels and Shah are coming.",
            "Can she join? I mean, Priya, no sorry, Ravi." to "She can join, Ravi too.",
            "Um, Priya, no sorry, Ravi." to "Ravi.",
            "Did you say yes? Move the review to Thursday, no sorry, Friday." to "Did you say yes? Move the review to Friday.")
        for((input,output) in attacks)assertThrows(input,IllegalArgumentException::class.java) {FaithfulCleanup.validate(input,output)}
        assertEquals("Send it to Ravi.",FaithfulCleanup.validate("Um, send it to Priya, no sorry, Ravi.","Send it to Ravi."))
    }
    @Test fun `a flip of a plain clause is still refused`() {
        for((input,output) in listOf("do not send it, no sorry, send it" to "Send it.","do not send it to Priya, no sorry, Ravi" to "Send it to Ravi.","I can't do Thursday, no sorry, Friday" to "I can do Friday."))
            assertThrows(input,IllegalArgumentException::class.java) {FaithfulCleanup.validate(input,output)}
    }
    @Test fun `cued corrections stay linear on long hostile input`() {
        // CPU time of this thread, run once and cold: only a rule that turns quadratic takes 30 seconds of it.
        val (_,ms)=cpuMillisOf(warmUps=0) {
            for(text in listOf("Priya, no sorry, ".repeat(20000),"Monday, no sorry, ".repeat(20000),"A".repeat(100000)+", no sorry, B".repeat(5000)))NegationRules.hasNegation(text,"Ravi")
        }
        assertTrue("took $ms ms of CPU",ms<30_000)
    }
}
