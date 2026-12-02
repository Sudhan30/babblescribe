package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkingTextTest {
    @Test fun `empty text stays empty`() = assertEquals("", ThinkingText.strip(""))
    @Test fun `text without a block is only trimmed`() = assertEquals("Hello there.", ThinkingText.strip("  Hello there.\n"))
    @Test fun `a reply that is only a think block becomes empty`() = assertEquals("", ThinkingText.strip("<think>working it out</think>"))
    @Test fun `an empty think pair before the answer is removed`() = assertEquals("Answer.", ThinkingText.strip("<think>\n\n</think>\n\nAnswer."))
    @Test fun `a think block before the answer is removed`() = assertEquals("The cleaned words.", ThinkingText.strip("<think>\nlet me see\nmore lines\n</think>\nThe cleaned words."))
    @Test fun `more than one block is removed`() = assertEquals("AB", ThinkingText.strip("<think>x</think>A<think>y</think>B"))
    @Test fun `an unclosed leading block removes everything`() = assertEquals("", ThinkingText.strip("  <think>never finished and no answer"))
    @Test fun `a closed block in the middle is removed`() = assertEquals("Before  after", ThinkingText.strip("Before <think>x</think> after"))
    @Test fun `tags match in any case`() = assertEquals("Ok", ThinkingText.strip("<THINK>x</Think>Ok"))
    @Test fun `a close tag with no opener fails closed`() = assertEquals("", ThinkingText.strip("reasoning</think>Answer"))
    @Test fun `nested blocks fail closed`() = assertEquals("", ThinkingText.strip("<think><think>a</think>b</think>Answer"))
    @Test fun `an open tag in the middle fails closed`() = assertEquals("", ThinkingText.strip("Answer.<think>tail"))
    @Test fun `a stray tag in any case fails closed`() = assertEquals("", ThinkingText.strip("ok </THINK> ok"))
}
