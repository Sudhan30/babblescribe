package dev.sudharsana.babbleflow

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Native window regression. Run only on an emulator without configured connections. */
class TranscriptWindowScrollTestRunner : Instrumentation() {
    private data class Frame(val view:View,val visible:Rect,val footer:androidx.compose.ui.geometry.Rect,val scroll:Float,val maximum:Float,val endVisible:Boolean,val sheet:Boolean)
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    override fun onStart() {
        val runId=UUID.randomUUID().toString()
        val status=Bundle().apply {putString("runId",runId);putString("class",TranscriptWindowScrollTestRunner::class.java.name);putString("test","noteWindowAndScrollEnd");putInt("current",1);putInt("numtests",1)}
        sendStatus(1,status)
        val c=targetContext
        var activity:ComponentActivity?=null
        var repo:TranscriptRepository?=null
        var store:VoiceRecordingStore?=null
        var fixtureId:String?=null
        val prefs=c.appPrefs()
        val keys=listOf("provider_profiles_migrated","save_history")
        val old=keys.associateWith {prefs.all[it]}
        var changed=false
        var failure:Throwable?=null
        var result=""
        try {
            stage("guards")
            check(Build.HARDWARE in setOf("ranchu","goldfish")) {"Run this regression on an emulator"}
            check(BuildConfig.DEBUG) {"Use a debug APK"}
            check(c.appPrefs().getString("server_url","").isNullOrBlank()&&Connections.all(c).isEmpty()) {"Use an emulator without configured connections"}
            check(old.values.all {it==null||it is Boolean}) {"Unexpected preference type"}
            stage("fixture preferences")
            prefs.edit().putBoolean("provider_profiles_migrated",true).putBoolean("save_history",true).commit();changed=true
            val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
            val stableCipher=AesHistoryCipher {key}
            stage("fixture repository")
            repo=TranscriptRepository.get(c)
            store=VoiceRecordingStore.get(c)
            check(runBlocking {repo.entries().isEmpty()}) {"Use an empty emulator app for the native regression"}
            check(store.root.listFiles().isNullOrEmpty()) {"Use an emulator without saved recordings"}
            val id=UUID.randomUUID().toString();fixtureId=id
            store.create(id,16000);store.append(id,ByteArray(32000));store.update(store.get(id).copy(status="complete"))
            val text=(1..80).joinToString("\n") {"Recorded thought $it stays in the note."}
            val note=TranscriptEntry(id=id,text=text,original=text,recordingId=id,provider="END OF NOTE",title="Native scroll fixture")
            stage("saving fixture")
            runBlocking {check(repo.save(note,repo.policy()))}
            OpenNote.request(id)
            stage("opening host")
            val monitor=addMonitor(MainActivity::class.java.name,null,false)
            c.startActivity(Intent(c,MainActivity::class.java).putExtra("screen","history").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            activity=monitor.waitForActivityWithTimeout(10000) as? ComponentActivity
            val host=checkNotNull(activity) {"The native host did not open"}
            removeMonitor(monitor)
            runOnMainSync {host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}
            stage("content attached; host lifecycle="+host.lifecycle.currentState)
            var frame:Frame?=null
            val deadline=SystemClock.uptimeMillis()+120000
            while(frame==null&&SystemClock.uptimeMillis()<deadline) {runOnMainSync {frame=frame()};if(frame==null)SystemClock.sleep(100)}
            var current=checkNotNull(frame) {"The note action did not appear"}
            check(current.view.height<=current.visible.height()+1) {"Note window is clipped: measured=${current.view.height}, visible=${current.visible.height()}"}
            check(current.footer.bottom<=current.visible.bottom+1) {"The note action is outside the visible window"}
            var swipes=0
            while(current.scroll<current.maximum-1&&swipes<24) {
                swipe(current.view,current.visible,if(swipes%2==0)4f else current.visible.centerX().toFloat())
                SystemClock.sleep(250)
                runOnMainSync {current=checkNotNull(frame())}
                swipes++
            }
            check(current.scroll>=current.maximum-1) {"The page stopped at ${current.scroll}/${current.maximum}"}
            check(current.endVisible) {"The last recognition control is not visible"}
            check(current.footer.height>0&&current.footer.bottom<=current.visible.bottom+1) {"The action is clipped at the page end"}
            val down=SystemClock.uptimeMillis()
            touch(current.view,MotionEvent.ACTION_DOWN,current.footer.center.x,current.footer.center.y,down)
            SystemClock.sleep(40)
            touch(current.view,MotionEvent.ACTION_UP,current.footer.center.x,current.footer.center.y,down)
            SystemClock.sleep(400)
            var opened=false
            runOnMainSync {opened=frame()?.sheet==true}
            check(opened) {"Touching the action did not open its confirmation sheet"}
            check(runBlocking {repo.entry(id)}?.text==text) {"Opening the sheet changed the saved text"}
            val report=JSONObject().put("runId",runId).put("measuredHeight",current.view.height).put("visibleHeight",current.visible.height()).put("footerBottom",current.footer.bottom).put("scroll",current.scroll).put("maximum",current.maximum).put("swipes",swipes).put("recognitionVisible",current.endVisible).put("sheetOpened",opened)
            File(c.cacheDir,"native-scroll-regression.json").writeText(report.toString(2))
            result=report.toString()
        } catch(t:Throwable) {
            failure=t
        } finally {
            try {
            runOnMainSync {activity?.finish()}
            fixtureId?.let {id->runBlocking {repo?.delete(id)};store?.let {if(it.exists(id))it.delete(id)}}
            if(changed)prefs.edit().apply {keys.forEach {k->if(old[k]==null)remove(k) else putBoolean(k,old[k] as Boolean)}}.commit()
            } catch(cleanup:Throwable) {if(failure==null)failure=cleanup}
        }
        val error=failure
        if(error==null) {
            status.putString("stream",result+"\n");sendStatus(0,status)
            finish(Activity.RESULT_OK,Bundle().apply {putString("stream","OK (1 native scroll test)\n")})
        } else {
            status.putString("stack",error.stackTraceToString());sendStatus(-2,status)
            finish(Activity.RESULT_CANCELED,Bundle().apply {putString("stream",error.stackTraceToString())})
        }
    }
    private fun stage(name:String) {sendStatus(2,Bundle().apply {putString("stream","Native stage: "+name+"\n")})}
    private fun frame():Frame? {
        val views=WindowInspector.getGlobalWindowViews().filter {it.isShown}
        var footer:androidx.compose.ui.geometry.Rect?=null
        var scroll=0f;var maximum=0f;var end=false;var sheet=false;var noteView:View?=null
        val tags=mutableListOf<String>()
        fun node(n:SemanticsNode,view:View) {
            val c=n.config
            val tag=if(c.contains(SemanticsProperties.TestTag))c[SemanticsProperties.TestTag] else ""
            if(tag.isNotEmpty())tags+=tag
            val text=if(c.contains(SemanticsProperties.Text))c[SemanticsProperties.Text].joinToString(" "){it.text} else ""
            if(tag=="transcribe-again"&&n.boundsInWindow.height>0){footer=n.boundsInWindow;noteView=view}
            if(tag=="transcribe-again-sheet")sheet=true
            if(text=="Show original"&&n.boundsInWindow.height>0)end=true
            if(c.contains(SemanticsProperties.VerticalScrollAxisRange)) {
                val range=c[SemanticsProperties.VerticalScrollAxisRange]
                if(range.maxValue()>maximum){maximum=range.maxValue();scroll=range.value()}
            }
            n.children.forEach {node(it,view)}
        }
        fun view(v:View,root:View) {
            val getter=v.javaClass.methods.firstOrNull {it.name=="getSemanticsOwner"&&it.parameterCount==0}
            (getter?.invoke(v) as? SemanticsOwner)?.let {node(it.rootSemanticsNode,root)}
            if(v is ViewGroup)for(i in 0 until v.childCount)view(v.getChildAt(i),root)
        }
        views.forEach {view(it,it)}
        val root=noteView?:run {
            File(targetContext.cacheDir,"native-scroll-pending.txt").writeText("tags="+tags.toString()+"\nviews="+views.joinToString {"${it.javaClass.simpleName}:${it.width}x${it.height}"})
            return null
        }
        val visible=Rect();root.getLocalVisibleRect(visible)
        check(root.layoutParams is WindowManager.LayoutParams && ((root.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE)==0) {"The note window must allow screenshots"}
        return Frame(root,visible,footer?:return null,scroll,maximum,end,sheet)
    }
    private fun touch(view:View,action:Int,x:Float,y:Float,down:Long) {
        val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0).apply {source=InputDevice.SOURCE_TOUCHSCREEN}
        runOnMainSync {view.dispatchTouchEvent(event)};event.recycle()
    }
    private fun swipe(view:View,visible:Rect,x:Float) {
        val down=SystemClock.uptimeMillis();val start=visible.top+visible.height()*.8f;val end=visible.top+visible.height()*.2f
        touch(view,MotionEvent.ACTION_DOWN,x,start,down)
        for(i in 1..15){SystemClock.sleep(15);touch(view,MotionEvent.ACTION_MOVE,x,start+(end-start)*i/15f,down)}
        touch(view,MotionEvent.ACTION_UP,x,end,down)
    }
}
