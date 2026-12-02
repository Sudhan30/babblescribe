package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** The Custom style's answer goes through the script guard on the phone's own check (the play flavor refuses plain HTTP, so this runs in oss only). */
class ScriptGuardCustomHttpTest : PolishStylesFixture() {
    private val tamil="நேத்து மழை பெஞ்சதால பஸ் லேட்டா வந்துச்சு நான் ஆபீஸ் போறதுக்குள்ள பத்து மணி ஆயிடுச்சு"

    @Test fun `a custom answer in another script is refused and the original words are kept`() {
        val server=MockWebServer()
        server.dispatcher=Echo {"Yesterday it rained so the bus came late and it was ten by the time I reached the office"}
        server.start()
        try {
            style(PolishStyles.CUSTOM,"Make it shorter")
            val result=clean(route(server),tamil)
            assertEquals("raw_fallback",result.outcome); assertEquals(tamil,result.text)
            assertEquals("Your custom style changed the script of your words · original words kept",result.warning)
        } finally {server.shutdown()}
    }
    @Test fun `a custom answer that keeps the script is accepted`() {
        val server=MockWebServer()
        server.dispatcher=Echo {"$it."}
        server.start()
        try {
            style(PolishStyles.CUSTOM,"Make it shorter")
            val result=clean(route(server),tamil)
            assertEquals("cleaned",result.outcome); assertEquals("$tamil.",result.text)
        } finally {server.shutdown()}
    }
}
