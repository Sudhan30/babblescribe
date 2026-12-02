package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class FillerPassTest {
    private fun clean(text:String,language:String?="en")=FillerPass.clean(text,language)
    @Test fun removesTheSoundsThatAreNotWordsInEveryLanguage() {
        for(lang in listOf("en","de","pt","is","ta",null)) {
            for(f in listOf("uh","uhh","uhm","erm","hm","hmm","hmmm"))assertEquals("$lang $f","the plan",clean("the $f plan",lang))
            assertEquals("$lang Hmm","So the plan",clean("Hmm so the plan",lang))
        }
    }
    @Test fun umIsEnglishOnly() {
        assertEquals("the plan",clean("the um plan","en"))
        assertEquals("the plan",clean("the umm plan","en-GB"))
        assertEquals("um zehn Uhr",clean("um zehn Uhr","de"))
        assertEquals("Ich komme um zehn",clean("Ich komme um zehn","de"))
        assertEquals("Eu tenho um carro",clean("Eu tenho um carro","pt"))
        assertEquals("Ég á um það bil",clean("Ég á um það bil","is"))
        assertEquals("um carro",clean("um carro",null))
    }
    @Test fun erAndAhGoOnlyInEnglish() {
        assertEquals("the plan",clean("the er plan","en"))
        assertEquals("the plan",clean("the ah plan","en-US"))
        assertEquals("the plan",clean("the ahh plan","EN"))
        assertEquals("ich bin er",clean("ich bin er","de"))
        assertEquals("ah ja",clean("ah ja","de"))
        assertEquals("er ist da",clean("er ist da",null))
    }
    @Test fun allCapsTokensAreNeverFillers() {
        for(text in listOf("the ER is busy","an HM radio","I said UM","the UH oh","a HMM sign","UM","ER visit"))
            assertEquals(text,text,clean(text,"en"))
    }
    @Test fun aCapitalisedWordIsAFillerOnlyAtASentenceStart() {
        assertEquals("We heard Umm Kulthum sing",clean("We heard Umm Kulthum sing","en"))
        assertEquals("Tell Hmm about it",clean("Tell Hmm about it","en"))
        assertEquals("So the plan",clean("Um, so the plan","en"))
        assertEquals("Yes. So now",clean("Yes. Hmm so now","en"))
        assertEquals("So now",clean("Um Uh so now","en"))
        assertEquals("Um's",clean("Um's","en"))
    }
    @Test fun mixedCaseIsNeverAFiller() {
        for(text in listOf("the uM plan","the UmM plan","the eRm plan"))assertEquals(text,text,clean(text,"en"))
    }
    @Test fun wordsThatLookLikeFillersStay() {
        for(text in listOf("It is 5 mm wide","mm","mhm yes","she is erring","an umbrella","Hum along","user@um.edu","um.example","um-hm","the humm","ahem"))
            assertEquals(text,text,clean(text,"en"))
    }
    @Test fun eachJoinerMakesOneWordOfIt() {
        for(joiner in listOf("-","‐","‑","–","—","'","’","_","@","/",".",":")) {
            assertEquals("uh${joiner}huh","say uh${joiner}huh now",clean("say uh${joiner}huh now"))
            assertEquals("huh${joiner}uh","say huh${joiner}uh now",clean("say huh${joiner}uh now"))
        }
        assertEquals("Uh-huh, I agree.",clean("Uh-huh, I agree."))
        assertEquals("Uh–huh, I agree.",clean("Uh–huh, I agree."))
    }
    @Test fun aQuotedOrBracketedFillerIsAMentionAndStays() {
        for(text in listOf("the word (um) is a filler","He said \"um\" and left","He said “um” and left","write [uh] here","it was 'hmm' again","say <um> now"))
            assertEquals(text,text,clean(text,"en"))
    }
    @Test fun textWithoutFillersIsReturnedUnchanged() {
        val text="  Keep   my  spacing \n and Case.  "
        assertSame(text,clean(text))
    }
    @Test fun aFillerSetOffByACommaTakesOneCommaWithIt() {
        assertEquals("So, the meeting is at ten",clean("Um, so, uh, the meeting is at ten"))
        assertEquals("the meeting.",clean("the meeting, uh."))
        assertEquals("we met, then left",clean("we met, uh, then left"))
        assertEquals("I think so",clean("I think uh so"))
    }
    @Test fun anEllipsisThatSetsAFillerOffGoesWithIt() {
        assertEquals("Wait... what",clean("Wait... um... what"))
        assertEquals("Wait… what",clean("Wait… um… what"))
    }
    @Test fun spacesCollapseWhereAFillerWasAndNowhereElse() {
        assertEquals("a b",clean("a uh b"))
        assertEquals("one two   three",clean("one um two   three"))
        assertEquals("start",clean("um start"))
        assertEquals("end",clean("end um"))
        assertEquals("end.",clean("end um."))
    }
    @Test fun aPunctuationMarkLeftAtASentenceStartIsDropped() {
        assertEquals("Yes. No.",clean("Yes. Um. No."))
        assertEquals("Really",clean("Uh? Really"))
        assertEquals("Hello.",clean("Hello. Uh."))
    }
    @Test fun aCapitalisedFillerAtASentenceStartCapitalisesOnlyTheNextLetter() {
        assertEquals("So the meeting is at ten",clean("Um so the meeting is at ten"))
        assertEquals("Yes. Now we go. then stop",clean("Yes. Uh now we go. then stop"))
        assertEquals("so the plan",clean("uh so the plan"))
        assertEquals("Yes. so on",clean("Yes. uh so on"))
    }
    @Test fun capitalisationNeedsACasedScriptAndAConventionToCapitalise() {
        val tamil="அடே ஆம்"
        assertEquals(tamil,clean("Uh $tamil"))
        assertEquals("10 people",clean("Uh 10 people"))
        val georgian="კარგი დღე"
        assertEquals(georgian,clean("Uh $georgian"))
        assertEquals("Αλλά",clean("Uh αλλά","el"))
        assertEquals("Да",clean("Uh да","ru"))
    }
    @Test fun turkishAndAzeriCapitaliseIAsDottedCapitalI() {
        assertEquals("İstanbul",clean("Uh istanbul","tr"))
        assertEquals("İstanbul",clean("Uh istanbul","az-Latn"))
        assertEquals("Istanbul",clean("Uh istanbul","en"))
    }
    @Test fun aSectionOfOnlyFillersBecomesEmpty() {
        assertEquals("",clean("um uh hmm"))
        assertEquals("",clean("Um, uh..."))
    }
    @Test fun aForcedInvariantMismatchReturnsNull() {
        assertNull(FillerPass.clean("um so it works","en") {_,_,_->false})
        assertNotNull(FillerPass.clean("um so it works","en") {_,_,_->true})
    }
    @Test fun theInvariantComparesWordsWithoutCase() {
        assertTrue(FillerPass.invariantHolds("Um so it works","So it works","en"))
        assertFalse(FillerPass.invariantHolds("Um so it works","So it work","en"))
        assertFalse(FillerPass.invariantHolds("so it works","so works","en"))
        assertFalse(FillerPass.invariantHolds("so it works","so it really works","en"))
        assertFalse(FillerPass.invariantHolds("um so","um so","en"))
        assertTrue(FillerPass.invariantHolds("er so","er so","de"))
        assertTrue(FillerPass.invariantHolds("Uh istanbul","İstanbul","tr"))
    }
    @Test fun capitalisationLooksAtCodePointsSoASupplementaryLetterIsNotSkipped() {
        assertEquals("\uD801\uDC28 abc",clean("Uh \uD801\uDC28 abc"))
        assertEquals("\uD83D\uDE00 Abc",clean("Uh \uD83D\uDE00 abc"))
    }
    @Test fun manyFillersAfterALongSpaceRunStayLinear() {
        val text="x"+" ".repeat(60_000)+"um, ".repeat(60_000)+"end"
        val started=System.nanoTime()
        assertEquals("x end",clean(text)!!.replace(Regex(" +")," "))
        assertTrue("took ${(System.nanoTime()-started)/1_000_000} ms",System.nanoTime()-started<5_000_000_000L)
    }
    @Test fun longSpaceRunsStayLinear() {
        val text=("word"+" ".repeat(200)+"um"+" ".repeat(200)).repeat(500)
        val started=System.nanoTime()
        assertNotNull(clean(text))
        assertTrue("took ${(System.nanoTime()-started)/1_000_000} ms",System.nanoTime()-started<5_000_000_000L)
    }
    @Test fun theInvariantHoldsOnAThousandRandomTokenStrings() {
        val vocabulary=listOf("um","Uh","hmm","ERM","er","Ah","ahh","UM","Umm","mm","mhm","uh-huh","I","the","meeting","is","at","ten","10","don't","naïve","அடே","x_y","a@um.com",
            ",",".","...","…","?","!",";","-","\n","  ","(",")","\"")
        val random=Random(20261031)
        repeat(1000) {i->
            val text=(1..random.nextInt(1,40)).joinToString(if(random.nextBoolean())" " else "") {vocabulary[random.nextInt(vocabulary.size)]}
            for(lang in listOf("en","de","tr")) {
                assertNotNull("#$i $lang: $text",FillerPass.clean(text,lang))
            }
        }
    }
}
