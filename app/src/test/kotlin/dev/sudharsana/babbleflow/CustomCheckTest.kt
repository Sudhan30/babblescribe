package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CustomCheckTest {
    private val raw="tell the team that the plan is ready and we ship on friday"
    private fun accepted(raw:String,output:String)=CustomCheck.validate(raw,output).also {assertTrue("$output -> ${it.rejection}",it.accepted)}.text
    private fun rejection(raw:String,output:String)=CustomCheck.validate(raw,output).also {assertFalse(output,it.accepted)}.rejection
    @Test fun bulletsAndEmailsAreAccepted() {
        assertEquals("- Plan is ready\n- Ship on Friday",accepted(raw,"- Plan is ready\n- Ship on Friday\n"))
        assertEquals("Hi team,\n\nThe plan is ready and we ship on Friday.\n\nThanks",accepted(raw,"Hi team,\n\nThe plan is ready and we ship on Friday.\n\nThanks"))
    }
    @Test fun outputIsSanitizedBeforeTheChecks() {
        assertEquals("- a",accepted("a","```\n- a\n```"))
        assertEquals("Buy milk.",accepted("buy milk","Here is the cleaned text: Buy milk."))
    }
    @Test fun lengthBoundaryIsTwiceTheInputPlusTwoHundred() {
        assertEquals(204,accepted("ok","a".repeat(204))!!.length)
        assertEquals(CustomCheck.Rejection.TOO_LONG,rejection("ok","a".repeat(205)))
        assertNotNull(accepted("😀".repeat(10),"😀".repeat(220)))
        assertEquals(CustomCheck.Rejection.TOO_LONG,rejection("😀".repeat(10),"😀".repeat(221)))
    }
    @Test fun everyRefusalAndAssistantOpenerIsRejected() {
        val openers=listOf("i'm sorry","i am sorry","sorry, but","i apologise","i apologize","i can't","i cannot","i can not","i won't","i will not","i'm unable","i am unable",
            "i'm not able","i am not able","i'm afraid","sorry, i","my apologies","unfortunately, i","as an ai","as a language model","as an assistant","sure,","sure!","sure.","sure thing","certainly","of course",
            "absolutely","okay, here","ok, here","here you go","happy to help","got it","here is","here's","here are","below is","the following is")+
            listOf("rewritten","reformatted","formatted","cleaned","polished","converted","summarized","summarised","edited").flatMap {listOf("i've $it","i have $it")}
        for(o in openers) {
            assertEquals(o,CustomCheck.Rejection.ASSISTANT,rejection(raw,o.replaceFirstChar {it.uppercase()}+" the plan is ready."))
        }
    }
    @Test fun openersAreFoundThroughMarkdownCurlyApostrophesBracketsBulletsAndHiddenCharacters() {
        for(reply in listOf("> I\u2019m sorry, but I can\u2019t.","- # I'm   sorry,\nbut no.","\u201CI'm sorry, but no.\u201D","(I'm sorry, but no.)","\u2022 I'm sorry, but no.","\u200BI'm\u200B sorry, but no."))
            assertEquals(reply,CustomCheck.Rejection.ASSISTANT,rejection(raw,reply))
    }
    @Test fun aRefusalIsNeverStrippedEvenWhenTextFollows() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"I can't help with that.\n- Plan is ready"))
    }
    @Test fun aPreambleLineIsStrippedWhenTextFollows() {
        assertEquals("- Buy milk",accepted("buy milk","Okay, here is the rewritten text:\n- Buy milk"))
        assertEquals("- Buy milk",accepted("buy milk","I've rewritten the text:\n- Buy milk"))
        assertEquals("- Buy milk\n- Call the bank",accepted("first buy milk second call the bank","Here are the bullet points:\n- Buy milk\n- Call the bank"))
        assertEquals("Hi Anna,\n\nThe meeting moves to Friday.",accepted("tell anna the meeting moves to friday","Sure! Here is your email:\n\nHi Anna,\n\nThe meeting moves to Friday."))
        assertEquals("- Buy milk",accepted("buy milk","Sure!\n- Buy milk"))
        assertEquals("- Buy milk",accepted("buy milk","Of course.\n- Buy milk"))
        assertEquals("- Buy milk",accepted("buy milk","Here you go.\n- Buy milk"))
    }
    @Test fun aColonLineWithContentIsRejectedNotStripped() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("the options are friday or monday","Certainly not Friday, the options are:\n- Friday\n- Monday"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("the plan for friday is ready","Here's the plan for Friday:\n- Ready"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"**Sure, here is the text**\n- ready"))
    }
    @Test fun aSentenceOfGenericWordsIsRejectedNotStripped() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("I have it","Of course I have it.\nThe plan is ready."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk","Here you go to the shop.\n- Milk"))
    }
    @Test fun aCloserWithOnlyASignOffLeftIsRejected() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk","I hope this helps!\nBest,"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk","I hope this helps!\n\nBest,\nAnna"))
        assertNotNull(accepted("thanks","Thanks"))
    }
    @Test fun aCloserAboveALongNameOrNameAndTitleIsStripped() {
        assertEquals("- Milk\n- Eggs\nBest,\nAnna Katherine Maria Louise de la Cruz y Fernandez",accepted("buy milk and eggs","- Milk\n- Eggs\nI hope this helps!\nBest,\nAnna Katherine Maria Louise de la Cruz y Fernandez"))
        assertEquals("- Milk\n- Eggs\nBest,\nAnna\nTeam lead",accepted("buy milk and eggs","- Milk\n- Eggs\nI hope this helps!\nBest,\nAnna\nTeam lead"))
    }
    @Test fun aPreambleWithNothingAfterItIsAChatReply() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk and eggs","Here is your email:"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk and eggs","Sure, here you go:\nI hope this helps."))
    }
    @Test fun aPreambleIsKeptWhenTheSpeakerStartsWithIt() {
        val text="Here is the plan for Friday and the budget.\n- Budget approved"
        assertEquals(text,accepted("here is the plan for friday and the budget",text))
    }
    @Test fun anOpenerBeyondTheFirst160CharactersIsFine() {
        assertNotNull(accepted("a","x".repeat(170)+" I'm sorry"))
    }
    @Test fun aBareCloserThatAddressesTheRewriteIsStripped() {
        val list="- Plan is ready\n- Ship on Friday"
        for(c in listOf("I hope this helps!","Hope this helps.","I hope this helps you.","Is there anything else I can do for you?","Is there anything else you need?","Would you like me to change it?",
            "Let me know if you need anything else.","Let me know if you want any changes!","Let me know if you want me to change anything.","Let me know if you need further adjustments.","Let me know if you'd like any changes."))
            assertEquals(c,list,accepted(raw,"$list\n\n$c"))
    }
    @Test fun aLongerCloserLikeLineIsRejectedNotDeleted() {
        for(c in listOf("Is there anything else you need from me before Friday?","I hope this helps you plan the trip.","Hope this helps with the budget.","Let me know if you want any changes to the date, Friday works.","Would you like me to change it back to Monday?"))
            assertEquals(c,CustomCheck.Rejection.ASSISTANT,rejection(raw,"- Plan is ready\n- Ship on Friday\n\n$c"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("tell ana the flight is booked","Hi Ana,\n\nIs there anything else you need from me before Friday?"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("tell ana the flight is booked","I hope this helps you plan the trip."))
        assertNotNull(accepted("tell ana is there anything else you need from me before friday","Hi Ana,\n\nIs there anything else you need from me before Friday?"))
    }
    @Test fun aCloserAboveASignOffIsStrippedAndTheSignOffStays() {
        assertEquals("- Milk\n- Eggs\n\nBest,\nAnna",accepted("buy milk and eggs","- Milk\n- Eggs\n\nI hope this helps!\n\nBest,\nAnna"))
        assertEquals("- Milk\n- Eggs\nCheers,",accepted("buy milk and eggs","- Milk\n- Eggs\nLet me know if you want any changes.\nCheers,"))
    }
    @Test fun aCloserThatCouldBeTheUsersOwnTextIsKept() {
        val email="Hi Anna,\n\nThe meeting moves to Friday. Let me know if that works."
        assertEquals(email,accepted("tell anna the meeting moves to friday",email))
        assertEquals("Let me know if that works.",accepted("tell anna the meeting moves","Let me know if that works."))
        assertEquals("Hi Anna,\nThe meeting moves.\nLet me know if anything changes.",accepted("tell anna the meeting moves","Hi Anna,\nThe meeting moves.\nLet me know if anything changes."))
        assertEquals("Hi Anna,\nThe meeting moves.\nLet me know if that works.\nBest,\nAnna",accepted("tell anna the meeting moves","Hi Anna,\nThe meeting moves.\nLet me know if that works.\nBest,\nAnna"))
        assertEquals("Hope this helps is a phrase.\n- Plan is ready",accepted(raw,"Hope this helps is a phrase.\n- Plan is ready"))
    }
    @Test fun aQuestionOrInvitationToTheReaderIsRejectedNotDeleted() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("tell john I will bring the slides","Hi John,\n\nDo you want me to bring the slides?"))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("tell john I will be late","Hi John,\n\nI will be late.\nFeel free to call me if anything changes."))
        assertNotNull(accepted("tell john feel free to call me if anything changes","Hi John,\n\nFeel free to call me if anything changes."))
    }
    @Test fun aPreambleDoesNotHideARefusal() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"Sure!\nI'm sorry, but I can't help with that."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"Here is your text:\nI cannot do that."))
    }
    @Test fun anOpenerInsideRealContentIsRejectedNotStripped() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("no meetings on friday the plan is ready","Absolutely no meetings on Friday.\nThe plan is ready."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("the plan is ready","Certainly, the plan is ready.\n- Ship on Friday"))
        assertNotNull(accepted("absolutely no meetings on friday the plan is ready","Absolutely no meetings on Friday.\nThe plan is ready."))
    }
    @Test fun aSecondPreambleLineIsRejected() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("buy milk","Here is the list:\nSure, here is more:\n- Milk"))
    }
    @Test fun leadingFillerWordsInTheRawTextDoNotDefeatTheSpeakerException() {
        assertEquals("Sure, I'll be there at seven.\nBring the slides.",accepted("uh sure I'll be there at seven bring the slides","Sure, I'll be there at seven.\nBring the slides."))
        val plan="Here is the plan:\n- Budget approved\n- Ship Friday"
        assertEquals(plan,accepted("um so here is the plan budget is approved and we ship friday",plan))
        assertNotNull(accepted("um I'm sorry I'm late","I'm sorry I'm late."))
        assertNotNull(accepted("so I can't make it tomorrow","I can't make it tomorrow."))
        assertNotNull(accepted("uh sure let's do it","Sure, let's do it."))
        assertNotNull(accepted("hmm sure let's do it","Sure, let's do it."))
        assertNotNull(accepted("umm sure let's do it","Sure, let's do it."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("surely we can do it","Sure, we can do it."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("uh sure let's do it","Of course, let's do it.\n- Done"))
    }
    @Test fun lengthIsCountedAfterStripping() {
        assertEquals("a".repeat(204),accepted("ok","Here is the list:\n"+"a".repeat(204)))
        assertEquals("a".repeat(204),accepted("ok","a".repeat(204)+"\nI hope this helps."))
        assertEquals(CustomCheck.Rejection.TOO_LONG,rejection("ok","Here is the list:\n"+"a".repeat(205)))
    }
    @Test fun emptyIsCheckedAfterStrippingToo() {
        val ok=CustomCheck.validate("um uh","Sure!\nEMPTY");assertTrue(ok.accepted);assertEquals("",ok.text)
        assertEquals(CustomCheck.Rejection.EMPTY,rejection("the meeting is at ten","Sure!\nEMPTY"))
    }
    @Test fun anEnvelopeValueThatIsNotAStringIsRejected() {
        for(reply in listOf("""{"target": null}""","""{"target": 5}""","""{"text": true}""","""{"target": null, "text": "Plan is ready."}"""))
            assertEquals(reply,CustomCheck.Rejection.ASSISTANT,rejection(raw,reply))
    }
    @Test fun aCloserTheSpeakerSaidIsKept() {
        assertEquals("Do you want me to bring the slides?",accepted("do you want me to bring the slides","Do you want me to bring the slides?"))
        assertEquals("Send it.\nHope this helps.",accepted("send it and hope this helps","Send it.\nHope this helps."))
    }
    @Test fun aCloserAloneIsAChatReply() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"I hope this helps!"))
    }
    @Test fun aSpeakerWhoSaysSorryOrLetMeKnowIsAccepted() {
        assertNotNull(accepted("I'm sorry I missed your call","I'm sorry I missed your call."))
        assertNotNull(accepted("I’m sorry I missed your call","I'm sorry I missed your call."))
        assertNotNull(accepted("here is the plan for friday","Here is the plan for Friday."))
        assertNotNull(accepted("send the notes and let me know when you land","Send the notes.\nLet me know when you land."))
    }
    @Test fun theSpeakerExceptionNeedsTheRawTextToStartWithThePhrase() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("um I said I'm sorry I missed your call","I'm sorry I missed your call."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("x ".repeat(100)+"i'm sorry I missed your call","I'm sorry I missed your call."))
    }
    @Test fun theSpeakerExceptionDoesNotExcuseADifferentPhrase() {
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection("I'm sorry I missed your call","Sure, I'm sorry I missed your call."))
    }
    @Test fun echoedRequestFieldsAndMarkersAreRejected() {
        for(echo in listOf("""{"before_context": "", "after_context": "", "language": "en", "dictionary": []}""","Ship on Friday. \"dictionary\": []","Ship on Friday. \"dictionary\" : []",
            "STYLE INSTRUCTIONS START\nmake it short","Plan is ready.\nSTYLE INSTRUCTIONS END","style instructions start\nmake it short",
            """{"target": "Plan is ready.", "before_context": "", "after_context": "", "language": "en", "dictionary": []}"""))
            assertEquals(echo,CustomCheck.Rejection.ASSISTANT,rejection(raw,echo))
    }
    @Test fun anArrayOrObjectAnswerIsNotAcceptedAsItsJsonText() {
        for(reply in listOf("""{"target": ["Plan is ready."]}""","""{"target": {"a": 1}}""","""{"text": ["a"]}""","```json\n{\"target\": [\"a\"]}\n```"))
            assertEquals(reply,CustomCheck.Rejection.ASSISTANT,rejection(raw,reply))
        assertEquals("Plan is ready.",accepted(raw,"""{"target": "Plan is ready."}"""))
    }
    @Test fun envelopeKeysAreUnwrappedAndABlankTargetFallsBackToText() {
        for(key in listOf("target","cleaned","text","result"))assertEquals("Plan is ready.",accepted(raw,"""{"$key": "Plan is ready."}"""))
        assertEquals("Plan is ready.",accepted(raw,"""{"target": " ", "text": "Plan is ready."}"""))
    }
    @Test fun thinkBlocksAreRemovedWhenClosedAndRejectedWhenNot() {
        assertEquals("Plan is ready.",accepted(raw,"<think>plan</think>\nPlan is ready."))
        assertEquals(CustomCheck.Rejection.ASSISTANT,rejection(raw,"<think>let me work this out\nPlan is ready."))
    }
    @Test fun wrappingQuotesAndTranscriptTagsAreRemoved() {
        assertEquals("Plan is ready.",accepted(raw,"\"Plan is ready.\""))
        assertEquals("Plan is ready.",accepted(raw,"\u201CPlan is ready.\u201D"))
        assertEquals("Plan is ready.",accepted(raw,"<transcript>Plan is ready.</transcript>"))
    }
    @Test fun emptyIsAcceptedOnlyForFillerOnlyInput() {
        val ok=CustomCheck.validate("um uh ah","EMPTY")
        assertTrue(ok.accepted);assertEquals("",ok.text)
        assertEquals(CustomCheck.Rejection.EMPTY,rejection("the meeting is at ten","EMPTY"))
        assertEquals(CustomCheck.Rejection.EMPTY,rejection("um uh ah","  "))
        assertEquals(CustomCheck.Rejection.EMPTY,rejection(raw,"\"\""))
        assertEquals(CustomCheck.Rejection.EMPTY,rejection("the word um appears here","EMPTY"))
    }
}
