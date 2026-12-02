package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ThoughtDraftTest {
    private val app get()=RuntimeEnvironment.getApplication()
    @Test fun `whole rough thought goes to one drafting call with format and tone independent`()=runBlocking {
        app.appPrefs().edit().clear().commit()
        MockWebServer().use {server->
            server.start()
            val profile=ProviderProfile(name="Writing fixture",role="text",protocol="chat",baseUrl=server.url("/v1").toString(),model="chosen-model",allowHttp=true,allowNoKey=true)
            app.saveConnection(profile,"");app.activateText(profile,false)
            val source="Here is the context, please organize these thoughts. ".repeat(100)+"Ask Ravi to move our meeting to 11."
            val output="Subject: Move our meeting\n\nHello Ravi,\n\nCould we move our meeting to 11?"
            server.enqueue(MockResponse().setBody(JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("finish_reason","stop").put("message",JSONObject().put("content",output)))).toString()))
            assertEquals(output,TranscriptRewrite.rewrite(app,source,"formal",false,"email","Keep the request clear",privateTake=false))
            assertEquals(1,server.requestCount)
            val request=server.takeRequest();val body=JSONObject(request.body.readUtf8())
            val messages=body.getJSONArray("messages")
            assertEquals(source,org.json.JSONTokener(messages.getJSONObject(1).getString("content")).nextValue())
            assertTrue(messages.getJSONObject(0).getString("content").contains("complete email"))
            assertTrue(messages.getJSONObject(0).getString("content").contains("formal tone"))
            assertEquals(8192,body.getInt("max_tokens"))
        }
    }
    @Test fun `reordering self correction and Tamil script survive validation`() {
        TranscriptRewrite.validate("First 10 then 20","Do 20 after 10")
        TranscriptRewrite.validate("Send five kilos of rice, no, six kilos of rice.", "Send six kilos of rice.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validate("At 10, no actually 11", "At 11") }
        TranscriptRewrite.validate("Call Ravi and email Priya","1. Call Ravi\n2. Email Priya")
        assertThrows(IllegalArgumentException::class.java) {TranscriptRewrite.validate("At 10","At 12")}
        assertThrows(IllegalArgumentException::class.java) {TranscriptRewrite.validate("வணக்கம்","Hello")}
        assertTrue(TranscriptRewrite.prompt("clean").contains("rewrite substantially"))
        assertFalse(TranscriptRewrite.prompt("clean").contains("minor grammar"))
    }
    @Test fun `email composer extracts subject without fabricating recipient or sending`() {
        val (subject,body)=TranscriptRewrite.emailParts("Subject: A quick update\n\nHello Ravi,\n\nHere is the update.")
        assertEquals("A quick update",subject);assertEquals("Hello Ravi,\n\nHere is the update.",body)
        val plain=TranscriptRewrite.emailParts("Hello there")
        assertEquals("",plain.first);assertEquals("Hello there",plain.second)
    }
    @Test fun `writing output budget is independent of literal dictation cleanup`() {
        val config=CleanupProviderConfig(CleanupProviderConfig.Provider.ANTHROPIC,"https://api.anthropic.com/v1","chosen-model")
        fun budget(amount:Int)=JSONObject(Buffer().also {textModelRequest("system","user","fixture-key",config,amount).body!!.writeTo(it)}.readUtf8()).getInt("max_tokens")
        assertEquals(8192,budget(8192));assertEquals(2048,budget(2048))
    }
}
