package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

/**
 * The paired server's negation fixtures, copied byte for byte from its tests/fixtures. The app's [NegationRules] is a port of the server's
 * negation.py, so every case must get the server's verdict from FaithfulCleanup and from the rewrite checks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CleanupNegationFixtureTest {
    private fun bytes(name:String)=checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) {"Missing $name"}.readBytes()
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it)}

    @Test fun `the fixtures are the pinned copies of the server's`() {
        assertEquals("c6b9a896527275a0a98ccb82869444c60a3ce230b08f353252c2e2b915f1fc63",sha(bytes("cleanup-negation-cases.json")))
        assertEquals("bd520a7e5990b0752d2e26ed162a6c07ab8372a55eb86be60d2ad94b2ce9cac9",sha(bytes("cleanup-canaries.json")))
    }

    @Test fun `every negation case gets the server's verdict from FaithfulCleanup`() {
        val cases=JSONObject(String(bytes("cleanup-negation-cases.json"),Charsets.UTF_8)).getJSONArray("cases")
        assertTrue(cases.length()>=100)
        val wrong=mutableListOf<String>()
        for(i in 0 until cases.length()) {
            val case=cases.getJSONObject(i)
            val accepted=runCatching {FaithfulCleanup.validate(case.getString("input"),case.getString("output"))}.isSuccess
            if(accepted!=case.getBoolean("accepted"))wrong+=case.getString("name")
        }
        assertEquals("cases the app judges differently from the server",emptyList<String>(),wrong)
    }

    @Test fun `ten thousand random inputs build no pattern and keep no cache`() {
        val fields=NegationRules::class.java.declaredFields.filter {!it.isSynthetic}
        fields.forEach {it.isAccessible=true}
        // Every field is a fixed constant: a pattern, a string or an immutable set. A map or list would be a cache.
        assertTrue(fields.all {java.lang.reflect.Modifier.isFinal(it.modifiers) && !Map::class.java.isAssignableFrom(it.type)})
        val before=fields.map {System.identityHashCode(it.get(NegationRules))}
        val rng=java.util.Random(7)
        val vocab=listOf("no","five","10","kilos","rice","sorry","send","it","not","minutes","wait","கிலோ","Friday",",",".","?","I'll","x")
        repeat(10_000) {i->
            val text=(0 until 3+rng.nextInt(12)).joinToString(" ") {vocab[rng.nextInt(vocab.size)]+if(rng.nextInt(10)<3)"$i" else ""}
            NegationRules.hasNegation(text);NegationRules.swappedForYes(text,text.lowercase())
            runCatching {FaithfulCleanup.validate(text,text.lowercase())}
        }
        assertEquals(before,fields.map {System.identityHashCode(it.get(NegationRules))})
    }
}
