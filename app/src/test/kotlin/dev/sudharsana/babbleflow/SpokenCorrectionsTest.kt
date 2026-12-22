package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A spoken correction the negation guard excuses must also be acted on (ADR-009, 2026-12-22). */
class SpokenCorrectionsTest {
    private fun accepted(vararg cases: Pair<String, String>) = cases.forEach { (raw, out) -> assertTrue("$raw -> $out", SpokenCorrections.resolved(raw, out)) }
    private fun refused(vararg cases: Pair<String, String>) = cases.forEach { (raw, out) -> assertFalse("$raw -> $out", SpokenCorrections.resolved(raw, out)) }

    private val seen = "Um, so I wanted to, uh, check if we can move the meeting to Thursday, no, Friday at ten. I don't think Monday works."

    @Test fun `the seen answer is refused and the right one passes`() {
        val wrong = "I wanted to check if we can move the meeting to Thursday, or Friday at ten. I don't think Monday works."
        val right = "I wanted to check if we can move the meeting to Friday at ten. I don't think Monday works."
        assertEquals(seen, PolishSample.EXAMPLE)
        refused(seen to wrong)
        accepted(seen to right, seen to PolishSample.EXAMPLE)
        assertEquals(right, FaithfulCleanup.validate(seen, right))
        assertThrows(IllegalArgumentException::class.java) { FaithfulCleanup.validate(seen, wrong) }
        // A cloud reply stays trusted on spoken corrections.
        assertEquals(wrong, FaithfulCleanup.validate(seen, wrong, checkNegation = false))
    }

    @Test fun `every way of offering both days is refused, and so is keeping only the old one`() {
        val raw = "Meet on Thursday, no, Friday."
        listOf("Thursday or Friday", "Thursday, or Friday", "Thursday or on Friday", "either Thursday or maybe Friday", "Thursday and Friday", "Thursday, Friday",
            "Thursday/Friday", "Thursday to Friday", "Thursday & Friday", "Thu or Fri", "Thursday").forEach { refused(raw to "Meet on $it.") }
        listOf("Meet on Friday.", "Meet on Thursday, no, Friday.", "Meet on Thursday. No, Friday.", "Meet on Thursday, or no, Friday.", "Meet on Fri.").forEach { accepted(raw to it) }
    }

    @Test fun `months`() {
        refused("We ship in June, no, July." to "We ship in June or July.", "We ship in June, no, July." to "We ship in June.",
            "We ship in June, no sorry, July." to "We ship in June, July.")
        accepted("We ship in June, no, July." to "We ship in July.", "We ship in June, no, July." to "We ship in June, no, July.")
    }

    @Test fun `numbers, as words or digits, with units and cues`() {
        val twenty = "I need it in twenty minutes, no, thirty minutes."
        refused(twenty to "I need it in 20 or 30 minutes.", twenty to "I need it in 20 minutes or 30 minutes.", twenty to "I need it in 20 minutes.",
            "Buy 3, no, 4 apples." to "Buy 3 or 4 apples.", "Buy three, no, four apples." to "Buy 3, 4 apples.",
            "Come at five, no sorry, six." to "Come at 5 p.m. to 6.", "Come at 6pm, no, 7pm." to "Come at 6pm or 7pm.",
            "Meet at ten, no, eleven." to "Meet at 10:00 or 11:00.", "Pay twenty five, no, thirty five." to "Pay 25 and 35.",
            "Meet in 20 minutes? No, no. 10 minutes." to "Meet in 20 or 10 minutes.", "The box weighs five kilos no six kilos" to "The box weighs five or six kilos.",
            "Order two thousand, no, three thousand." to "Order 2,000/3,000.")
        accepted(twenty to "I need it in 30 minutes.", twenty to "I need it in thirty minutes.", twenty to "I need it in twenty minutes, no, thirty minutes.",
            "Buy 3, no, 4 apples." to "Buy four apples.", "Pay twenty five, no, thirty five." to "Pay 35.",
            "Meet in 20 minutes? No, no. 10 minutes." to "Can we meet in 10 minutes?", "Meet at ten, no, eleven." to "Meet at 11:00.",
            "Order two thousand, no, three thousand." to "Order 3,000.")
    }

    @Test fun `the same values elsewhere in the note do not count against the answer`() {
        val raw = "Thursday or Friday would suit Ana. Book Thursday, no, Friday."
        accepted(raw to "Thursday or Friday would suit Ana. Book Friday.")
        refused(raw to "Thursday or Friday would suit Ana. Book Thursday or Friday.")
        accepted("Friday is busy. Book Thursday, no, Friday." to "Friday is busy. Book Friday.")
        refused("Friday is busy. Book Thursday, no, Friday." to "Friday is busy. Book Thursday.")
        // Kept as spoken, with a repeat of the new day dropped elsewhere.
        accepted("Friday it is. Thursday, no, Friday." to "Thursday, no, Friday.")
        accepted("The fee is 5 to 6 dollars. Room 5, no, 7." to "The fee is 5 to 6 dollars. Room 7.")
    }

    @Test fun `several corrections in one text are each held`() {
        val raw = "Meet Monday, no, Tuesday. Pay 5, no, 6 dollars."
        accepted(raw to "Meet Tuesday. Pay 6 dollars.")
        refused(raw to "Meet Tuesday. Pay 5 or 6 dollars.", raw to "Meet Monday or Tuesday. Pay 6 dollars.")
        val chain = "Come Monday, no, Tuesday, no, Wednesday."
        accepted(chain to "Come Wednesday.")
        refused(chain to "Come Monday or Wednesday.")
        val twice = "Seat 5, no, 6. Row 5, no, 7."
        accepted(twice to "Seat 6. Row 7.")
        refused(twice to "Seat 6. Row 5 or 7.")
    }

    @Test fun `a no that is an answer, and text with no correction, is never refused`() {
        accepted("Is it Thursday? No, Friday." to "Is it Thursday or Friday?", "Did you buy 5? No, 6." to "Did you buy 5 or 6?",
            "We have 2, no one, 3 came." to "We have 2 or 3.", "Thursday, no meeting. Friday." to "Thursday or Friday.",
            "I have five, no more than that. Six would be a stretch." to "I have five or six.", "No, Friday is fine, not Thursday." to "Thursday or Friday.",
            "Thursday or Friday." to "Thursday or Friday.", "Come on Thursday." to "Come on Thursday or Friday.", "" to "")
    }

    @Test fun `p m at the very start of either text is read`() {
        accepted("p.m. works, I know that." to "p.m. works, I know that.", "a.m. or not" to "a.m. or not", "No, not now." to "p.m. No.",
            "p.m. is fine. Come at 5, no, 6." to "p.m. is fine. Come at 6.")
        refused("p.m. is fine. Come at 5, no, 6." to "p.m. is fine. Come at 5 or 6.", "Come at 5, no, 6." to "p.m. 5 or 6.")
        assertEquals("p.m. works, I know that.", FaithfulCleanup.validate("p.m. works, I know that.", "p.m. works, I know that."))
    }

    @Test fun `keeping only the old clock time is refused`() {
        val digits = "Meet at 10:30, no, 11:30."
        refused(digits to "Meet at 10:30.", digits to "Meet at 10:30 or 11:30.")
        accepted(digits to "Meet at 11:30.", digits to digits)
        val words = "Meet at ten thirty, no, eleven thirty."
        refused(words to "Meet at 10:30.", words to "Meet at ten thirty.")
        accepted(words to "Meet at 11:30.", words to "Meet at eleven thirty.")
    }

    @Test fun `a clock time kept as spoken passes when the new hour is dropped elsewhere`() {
        accepted("Call at 10:30, no, 11:30. The 11 o'clock slot is gone." to "Call at 10:30, no, 11:30. That slot is gone.")
    }

    @Test fun `a cue needs no comma before the new value`() {
        refused("Thursday, no sorry Friday." to "Thursday or Friday.")
    }

    @Test fun `only the hour of the same clock time is retracted with its minutes`() {
        // A number further back is not the hour of the retracted value.
        accepted("Rooms 4, 5, no, 6." to "Rooms 4, 6.")
        // An hour that the new time shares is not retracted.
        accepted("Call at 10:30, no, 10:45." to "Call in the 10 to 10:45 window.")
    }

    @Test fun `a kept no no counts as one kept correction`() {
        refused("Book Thursday, no no, Friday. Pay Thursday, no, Friday." to "Book Thursday, no no, Friday. Pay Thursday or Friday.")
    }

    @Test fun `the two offered in reverse or as a range are refused`() {
        val raw = "Meet on Thursday, no, Friday."
        listOf("Friday or Thursday", "Friday, Thursday", "Thursday-Friday", "Thursday–Friday", "Thursday — Friday").forEach { refused(raw to "Meet on $it.") }
        refused("Wait 20, no, 30 minutes." to "Wait 20-30 minutes.")
    }

    @Test fun `numbered items are not corrections`() {
        accepted("Read No. 5, No. 6 and No. 7, but do not skip." to "Read numbers 5, 6 and 7, but do not skip.",
            "Flat 5, No. 6 Elm Street" to "Flat 5, #6 Elm Street")
    }

    @Test fun `one kept correction does not excuse a second one that is wrong`() {
        val raw = "Book Thursday, no, Friday. Pay Thursday, no, Friday."
        refused(raw to "Book Thursday, no, Friday. Pay Thursday or Friday.", raw to "Book Thursday, no, Friday. Pay Thursday.")
        accepted(raw to "Book Thursday, no, Friday. Pay Friday.", raw to raw)
    }

    @Test fun `a value the answer rejects with not is not offered`() {
        accepted("I don't think Monday works. Meet Thursday, no, Friday." to "I don't think Monday works. Meet not Thursday, Friday.")
    }

    @Test fun `what the original already offers, or splits into sentences, does not count`() {
        accepted("Thursday or Friday suits Ana. Thursday was booked. Book Thursday, no, Friday." to "Thursday or Friday suits Ana. Thursday was booked. On Thursday, book Friday.",
            "Meet on Thursday, no, Friday." to "Cancel Thursday. And Friday works.")
    }

    @Test fun `what is not a correction is not held to one`() {
        accepted(
            // A day needs a comma after the "no" unless a cue follows.
            "Thursday, no Friday delivery." to "Thursday or Friday delivery.",
            // A number needs a pause after the "no" unless the unit repeats.
            "Of the 5, no 6 year old may enter." to "Of the 5 or 6 year olds none may enter.",
            "We rang 2, no, one answered." to "We rang 2, 1 answered.",
            // Words before the "no" must repeat or end the clause.
            "Two votes no, three people abstained." to "2 or 3 people abstained.")
    }

    @Test fun `no input makes the check throw anything but a refusal`() {
        val pieces = listOf("p.m.", "a.m", "P.", "no", "No", "not", "sorry", "I", "mean", "Thursday", "Fri", "may", "ten", "thirty", "hundred", "thousand", "one", "and", "or",
            "5", "10:30", "2,000", "2.5", "999999999999999999999", "௫", "１", "𝟝", "😀", "நாளை", "’", "'", ".", ",", ":", "-", "—", "/", "&", "?", "\n", " ", " ", " ", "m", "a", "p")
        val random = kotlin.random.Random(20261222)
        fun text() = buildString { repeat(random.nextInt(24)) { if (random.nextInt(12) == 0) append(random.nextInt(0x10000).toChar()) else append(pieces.random(random)) } }
        repeat(20_000) {
            val raw = text(); val out = if (random.nextBoolean()) text() else raw
            try {
                SpokenCorrections.resolved(raw, out)
                FaithfulCleanup.validate(raw, out)
            } catch (_: IllegalArgumentException) {
            } catch (e: Throwable) {
                throw AssertionError("$raw -> $out", e)
            }
        }
    }

    @Test(timeout = 60_000) fun `long text takes linear time`() {
        fun millis(raw: String, out: String): Long {
            val start = System.nanoTime()
            SpokenCorrections.resolved(raw, out)
            return (System.nanoTime() - start) / 1_000_000
        }
        val corrections = "Meet on Thursday, no, Friday, or in 5, no, 6 days ".repeat(20_000)
        val numbers = "one two three 4 5 and or , ".repeat(40_000) + "no, 6"
        val plain = "we talked about the plan and nobody minded ".repeat(25_000)
        val noes = "no, ".repeat(250_000)
        millis(corrections.take(50_000), corrections.take(50_000))
        // A resolved answer passes, so every one of the 40,000 corrections is looked at. A kept one would skip that work.
        val resolved = "Meet on Friday, or in 6 days ".repeat(20_000)
        assertTrue(SpokenCorrections.resolved(corrections, resolved))
        for ((text, out) in listOf(corrections to resolved, corrections to corrections, numbers to numbers, plain to plain, noes to noes)) {
            val took = millis(text, out)
            assertTrue("$took ms for ${text.length} characters", took < 10_000)
        }
    }
}
