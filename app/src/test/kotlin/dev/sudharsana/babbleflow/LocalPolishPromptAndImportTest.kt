package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Guards for the on phone polishing runtime (design onphone-polishing sections 1 and 8). */
class LocalPolishPromptAndImportTest {
    private fun sha256(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {"%02x".format(it)}

    @Test fun phoneSuffixIsPinnedAndNeverTouchesTheSharedLightPrompt() {
        assertEquals(249,PolishPrompts.PHONE_SUFFIX.length)
        assertEquals("dcc74e85d94997577f73350a05fdaa9ea8e369f5a08f654452f24e9c9d4eb127",sha256(PolishPrompts.PHONE_SUFFIX))
        assertEquals("phone-prompt-v2",PolishPrompts.PHONE_VERSION)
        // The shared prompt stays byte for byte (the server pins it): the phone adds a line after it.
        assertEquals(FaithfulCleanup.PROMPT+"\n"+PolishPrompts.PHONE_SUFFIX+"\n"+PolishPrompts.PHONE_CORRECTIONS,PolishPrompts.phone())
        assertTrue(PolishPrompts.phone().startsWith(FaithfulCleanup.PROMPT))
        assertEquals(FaithfulCleanup.PROMPT,PolishPrompts.forStyle(PolishStyle(PolishStyles.LIGHT)))
    }

    /** The correction rule is the exact text of the phone lab E4B and E2B runs (UTF-8, 550 bytes, one line, no trailing newline). */
    @Test fun phoneCorrectionRuleIsPinnedByteForByte() {
        val bytes=PolishPrompts.PHONE_CORRECTIONS.toByteArray(Charsets.UTF_8)
        assertEquals(550,bytes.size)
        assertEquals("b1f16f07423261db1407204eaf7d2c6036e3e75bf19456bd62dfdd335654ef37",sha256(PolishPrompts.PHONE_CORRECTIONS))
        assertFalse(PolishPrompts.PHONE_CORRECTIONS.contains("\n")); assertFalse(PolishPrompts.PHONE_CORRECTIONS.endsWith("\n"))
        assertTrue(PolishPrompts.PHONE_CORRECTIONS.startsWith("Spoken corrections:")); assertTrue(PolishPrompts.PHONE_CORRECTIONS.contains("Never translate."))
        // Never sent to the server and never part of the other styles.
        assertFalse(PolishPrompts.LIGHT.contains("Spoken corrections:")); assertFalse(PolishPrompts.POLISHED.contains("Spoken corrections:"))
    }

    /** Every call sits behind LocalPolishEngine so the runtime can be swapped: one file may import it. */
    @Test fun onlyLiteRtLocalPolishImportsTheRuntime() {
        val root=listOf(File("src"),File("app/src")).first {it.isDirectory && File(it,"main").isDirectory}
        val files=root.walkTopDown().filter {it.isFile && (it.extension=="kt" || it.extension=="java")}.toList()
        assertTrue(files.size>100)
        val importers=files.filter {f->f.readLines().any {it.trimStart().startsWith("import com.google.ai.edge.litertlm")}}.map {it.name}
        assertEquals(listOf("LiteRtLocalPolish.kt"),importers)
    }

    /** The runtime cannot load on the JVM, so its log limit is checked in the source: set before the engine is made. */
    @Test fun theRuntimeLogsErrorsOnlyFromBeforeTheEngineExists() {
        val root=listOf(File("src"),File("app/src")).first {it.isDirectory && File(it,"main").isDirectory}
        val source=File(root,"main/kotlin/dev/sudharsana/babbleflow/LiteRtLocalPolish.kt").readText()
        val limit=source.indexOf("Engine.setNativeMinLogSeverity(LogSeverity.ERROR)")
        assertTrue(limit>=0 && limit<source.indexOf("Engine(EngineConfig("))
    }

    @Test fun theRuntimeVersionInBuildConfigIsThePinnedOne() {
        assertTrue(BuildConfig.LITERTLM_VERSION.matches(Regex("""\d+\.\d+\.\d+""")))
        val gradle=File(listOf(File("build.gradle.kts"),File("app/build.gradle.kts")).first {it.isFile}.path).readText()
        assertTrue(gradle.contains("""val litertlmVersion = "${BuildConfig.LITERTLM_VERSION}""""))
        assertTrue(gradle.contains("litertlm-android:\$litertlmVersion"))
    }
}
