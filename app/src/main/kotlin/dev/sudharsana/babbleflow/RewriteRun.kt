package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CancellationException

/** Whether a rewrite chip may run now and where it goes, or why it may not. */
sealed interface RewritePlan {
    /** [cloud] names the cloud connection the note would go to, or is null for the paired server or an address on the user's own network (see [SharedNoteSend]). */
    class Ready(val useServer:Boolean,val line:String,val model:String,val connection:String="",val cloud:String?=null):RewritePlan
    class Refused(val reason:String):RewritePlan
}

/**
 * ADR-010 H5: Make concise and Summarize on a saved note. The note's saved text goes through [TranscriptRewrite.rewrite] with the
 * existing "rewrite_use_server" choice, tone Natural and no writing instructions, so a quick action always means the same thing. The
 * route and the cloud rules are planned when the chip is drawn and again at send time, the result passes the rewrite checks plus the
 * shorter and negation rules, and nothing is stored here: the caller keeps the result through [TranscriptRepository.keepRewrite] after review.
 * The call logs one usage row with feature `rewrite`, and only totals when the session is private.
 */
object RewriteRun {
    val FORMATS=setOf(DraftFormat.CONCISE.id,DraftFormat.SUMMARY.id)
    /** What [plan] and [run] accept: the two chips plus the language tabs' polished_in, which also needs a language. */
    private val PLANNED=FORMATS+PolishedIn.FORMAT
    const val SERVER_CANNOT_POLISH="Your server cannot do this yet. Choose a writing connection to use instead."
    const val NEEDS_ROUTE="Choose a writing connection"
    const val NEEDS_SERVER="Pair a GPU server or choose a writing connection"
    const val PLAN_FAILED="Could not check where this goes. Open the note again."
    /** A seam for tests: the call a polished_in run makes (note, language code, use the server, private). */
    internal var polishedCall:suspend (Context,String,String,Boolean,Boolean)->String={c,text,code,useServer,private->
        TranscriptRewrite.rewrite(c,text,"clean",useServer,PolishedIn.FORMAT,"",private,targetLanguage=code)
    }
    /** A seam for tests: the call a run makes. */
    internal var call:suspend (Context,String,String,Boolean,Boolean)->String={c,text,format,useServer,private->
        TranscriptRewrite.rewrite(c,text,"clean",useServer,format,"",private)
    }

    private fun useServer(c:Context)=c.appPrefs().getBoolean("rewrite_use_server",WritingChoices.profile(c)==null)
    private fun privateNow(privateSession:Boolean)=TidyRun.privateNow(privateSession)

    /** Reads the choice, the keys and the server's capability, so call it off the main thread. Never prints a key or the note. */
    suspend fun plan(c:Context,format:String,privateSession:Boolean,language:String?=null,
        /** The person tapped to run it. Without a tap an http server is not asked what it can do ([UnattendedSync.pairedNeedsTap]). */
        tapped:Boolean=false):RewritePlan {
        require(format in PLANNED) {"Rewrite runs Concise, Summary or Polished in a language"}
        require((format==PolishedIn.FORMAT)==(language!=null) && (language==null || PolishedIn.language(language)!=null)) {"A language belongs to Polished in a language only"}
        val private=privateNow(privateSession)
        // Both routes below send the note somewhere: neither is allowed while On this phone only is on.
        if(PhoneOnly.isOn(c))return RewritePlan.Refused(PhoneOnly.REWRITE_PAUSED)
        val server=useServer(c)
        val target=WritingChoices.resolve(c,server) ?: return RewritePlan.Refused(if(server)NEEDS_SERVER else NEEDS_ROUTE)
        if(target is WritingChoices.Target.Paired) {
            val paired=target.config to target.key
            // The answer is also what sizes the call's time limit, so it is read for every format.
            if(tapped || !UnattendedSync.pairedNeedsTap(c)) {
                val formats=RewriteCapability.formats(c)
                if(format==DraftFormat.CONCISE.id && formats?.contains(DraftFormat.CONCISE.id)!=true)return RewritePlan.Refused(TranscriptRewrite.SERVER_CANNOT)
                if(format==PolishedIn.FORMAT && (formats?.contains(PolishedIn.FORMAT)!=true || RewriteCapability.languages(c)?.contains(language)!=true))return RewritePlan.Refused(SERVER_CANNOT_POLISH)
            }
            return RewritePlan.Ready(true,"Goes to your server (${connectionHost(paired.first.baseUrl)}).","GPU server","GPU server")
        }
        val (profile,key)=(target as WritingChoices.Target.Connection).let {it.profile to it.key}
        if(runCatching {profile.validate(key)}.isFailure)return RewritePlan.Refused(NEEDS_ROUTE)
        if(TextGate.cloudBlocked(profile,private,SpeechFlows.load(c).cloudAllowed))return RewritePlan.Refused(
            if(private)UserText.CLOUD_OFF_PRIVATE else UserText.CLOUD_OFF_PHONE_ONLY)
        val to="${profile.name.trim()} (${connectionHost(profile.baseUrl)})"
        val line=if(profile.isPrivateStep())"Sends this note to $to. It stays on your own network." else "Sends this note to $to. Their terms apply. May be charged."
        return RewritePlan.Ready(false,line,profile.model,profile.name.trim(),SharedNoteSend.cloudName(profile))
    }

    /** [expectedDestination] is the line the user saw; a route that has moved since sends nothing and shows its new line. */
    suspend fun run(c:Context,format:String,note:String,privateSession:Boolean,expectedDestination:String?=null,language:String?=null):TidyResult {
        require(format in PLANNED) {"Rewrite runs Concise, Summary or Polished in a language"}
        require((format==PolishedIn.FORMAT)==(language!=null)) {"A language belongs to Polished in a language only"}
        val text=note.trim()
        // The style a kept result is filed under: the format, or for a language tab the language's own id.
        val style=if(language!=null)PolishedIn.styleId(language) else format
        fun refused(line:String)=TidyResult(note,null,style,"","",line)
        if(text.isEmpty())return refused(TidyRun.NOTHING_TO_TIDY)
        if(text.length>TidyRun.MAX_CHARS)return refused(TidyRun.TOO_BIG)
        val plan=plan(c,format,privateSession,language,tapped=true)
        if(plan !is RewritePlan.Ready)return refused((plan as RewritePlan.Refused).reason)
        if(expectedDestination!=null && plan.line!=expectedDestination)return refused("Where this goes changed. ${plan.line} Tap again to continue.")
        val output=try {
            if(language!=null)polishedCall(c,text,language,plan.useServer,privateNow(privateSession)) else call(c,text,format,plan.useServer,privateNow(privateSession))
        } catch(e:CancellationException) {throw e}
        catch(e:Exception) {return TidyResult(text,null,style,plan.model,plan.line,e.appSentence() ?: e.userProblem(c,R.string.tdy_could_not_finish))}
        val after=output.trim()
        return when {
            after.isBlank()->TidyResult(text,null,style,plan.model,plan.line,"Nothing came back · your original is kept")
            after==text->TidyResult(text,null,style,plan.model,plan.line,"Nothing to change")
            else->TidyResult(text,after,style,plan.model,plan.line,"Accepted",keepable=true)
        }
    }
}
