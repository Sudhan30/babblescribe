package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app and any compatible server share one guard contract: the app must agree with every fixture case. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CleanupFixtureAgreementTest {
    @Test fun kotlinGuardsAgreeWithTheSharedCanaryFixture() {
        val stream=checkNotNull(javaClass.classLoader?.getResourceAsStream("cleanup-canaries.json")) {"Missing cleanup-canaries.json test resource"}
        val cases=JSONArray(stream.bufferedReader().use {it.readText()});var checked=0
        for(i in 0 until cases.length()) {
            val case=cases.getJSONObject(i);val expect=case.optString("expect");if(expect.isEmpty())continue
            val raw=case.getString("text");val cleaned=case.getString("cleaned");val name=case.getString("name")
            if(expect=="accept")assertEquals(name,cleaned,FaithfulCleanup.validate(raw,cleaned))
            else assertThrows(name,IllegalArgumentException::class.java) {FaithfulCleanup.validate(raw,cleaned)}
            checked++
        }
        assertTrue(checked>=16)
    }
}
