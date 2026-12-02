package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/**
 * The script guard against the paired server's shared fixture. `cleanup-script-cases.json` is copied byte for byte from the server's
 * tests/fixtures, so the phone and the server never disagree about which scripts polishing may touch. Every case must give the same
 * verdict AND the same reason string as the server's script_guard.py (the differential run).
 */
class ScriptGuardTest : PolishStylesFixture() {
    private val bytes=checkNotNull(javaClass.classLoader?.getResourceAsStream("cleanup-script-cases.json")) {"Missing fixture"}.readBytes()
    private val cases=JSONObject(String(bytes,Charsets.UTF_8)).getJSONArray("cases")
    private val tamil="நேத்து மழை பெஞ்சதால பஸ் லேட்டா வந்துச்சு நான் ஆபீஸ் போறதுக்குள்ள பத்து மணி ஆயிடுச்சு"

    @Test fun `the fixture is the pinned copy of the server's`() {
        val sha=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it)}
        assertEquals("c32f76e9520d132eb2953b8bbc68f97fece9a01c7296e7564f273a1631b2889c",sha)
    }
    @Test fun `every case gets the server's verdict and reason`() {
        assertTrue(cases.length()>=50)
        val wrong=mutableListOf<String>()
        for(i in 0 until cases.length()) {
            val case=cases.getJSONObject(i)
            val reason=ScriptGuard.check(case.getString("input"),case.getString("output"))
            val expected=if(case.isNull("reason"))null else case.getString("reason")
            if(reason!=expected || (reason==null)!=case.getBoolean("accepted"))wrong+="${case.getString("name")}: $reason"
            // Rows that also pin the whole cleanup check (number folding).
            if(case.has("cleanup_accepted")) {
                val verdict=runCatching {FaithfulCleanup.validate(case.getString("input"),case.getString("output"))}.isSuccess
                if(verdict!=case.getBoolean("cleanup_accepted"))wrong+="${case.getString("name")}: cleanup $verdict"
            }
        }
        assertEquals("cases the app judges differently from the server",emptyList<String>(),wrong)
    }
    @Test fun `the guard decides FaithfulCleanup with a fixed refusal`() {
        assertEquals("$tamil.",FaithfulCleanup.validate(tamil,"$tamil."))
        val e=assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate(tamil,tamil.replace("பெஞ்சதால","பெஞ்சതால"))}
        assertEquals(ScriptGuard.REFUSAL,e.message)
        // An answer in another language is refused too (by the older "changed too much" check or by the guard, whichever speaks first).
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate(tamil,"Yesterday it rained so the bus came late and it was ten by the time I reached the office")}
        val hindi="कल बारिश हुई इसलिए बस देर से आई और मैं दफ्तर पहुंचा"
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate(hindi,"kal baarish hui isliye bus der se aayi aur main daftar pahuncha")}
    }
    @Test fun `the audit probes are refused by FaithfulCleanup`() {
        val cancel="நாளைக்கு 3 மணிக்கு மீட்டிங் இருக்கு அதை கேன்சல் பண்ணாதே"
        for((original,output) in listOf(cancel to "3","சரி" to "OK","சரி" to ".","இல்லை" to "No."))
            assertThrows(original+" -> "+output,IllegalArgumentException::class.java) {FaithfulCleanup.validate(original,output)}
    }
    @Test fun `native digits read as ascii digits`() {
        assertEquals(listOf("10","12","10","12","1000","1000"),FaithfulCleanup.digitRuns("௧௦ १२ ١٠ １２ 1,000 १,०००"))
        assertEquals("Room १२ is open.",FaithfulCleanup.validate("room 12 is open","Room १२ is open."))
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("room 12 is open","Room १३ is open.")}
    }
    @Test fun `the guard source uses no regex class that Android's ICU rejects`() {
        val source=java.io.File("src/main/kotlin/dev/sudharsana/babbleflow/ScriptGuard.kt").readText()
        assertFalse(source.contains("(?U)")||source.contains("UNICODE_CHARACTER_CLASS")||source.contains("Regex("))
    }
}
