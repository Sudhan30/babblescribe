package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * No test installs or clears the recording store by reflection on its singleton field.
 *
 * Robolectric builds a new application for every test, and its startup thread calls `VoiceRecordingStore.get`, which writes the field under the
 * companion lock. A reflective write takes no lock, so that thread can overwrite the test's store a moment after the test installed it, and the test
 * then runs against the real, empty store. `VoiceRecordingStore.createForTest` and `resetForTest` take the lock, so the test's write always wins.
 */
class StoreSingletonScanTest {
    /** Singletons a test may still set by reflection on a field named `instance`: the application's start up threads never create them. */
    private val ALLOWED_INSTANCE_RECEIVERS = listOf("MeetingRuntime")

    private fun testRoots(): List<File> {
        val src = listOf(File("src"), File("app/src")).first { it.isDirectory && File(it, "main").isDirectory }
        return src.listFiles().orEmpty().filter { it.isDirectory && (it.name == "test" || it.name.startsWith("test")) }
    }

    /** What is wrong in [text], one entry per line: any class literal of the store that is not just a method list, or the store looked up by name. */
    internal fun violations(text: String): List<String> = text.lines().mapIndexedNotNull { i, line ->
        val literal = Regex("""VoiceRecordingStore(?:\.Companion)?::class""")
        val reflective = literal.findAll(line).any { !line.substring(it.range.last + 1).startsWith(".java.methods") }
        val byName = Regex("""forName\(\s*"[^"]*VoiceRecordingStore""").containsMatchIn(line)
        // The store's field is `instance`. Reaching it through an object (`store.javaClass`, `local::class.java`) names no class literal, so any
        // reflection on a field called `instance` is flagged unless its receiver is a class literal on the allow list.
        val instance = Regex("""getDeclaredField\(\s*"instance"\s*\)""").find(line)
        val receiver = instance?.let { line.substring(0, it.range.first).trimEnd() }.orEmpty()
        val byInstance = instance != null && ALLOWED_INSTANCE_RECEIVERS.none { receiver.endsWith("$it::class.java.") }
        if (reflective || byName || byInstance) "${i + 1}: ${line.trim()}" else null
    }

    @Test fun `no test file reflects on the recording store's class`() {
        val files = testRoots().flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "StoreSingletonScanTest.kt" }.toList() }
        assertTrue("the scan must see the test sources", files.size > 100)
        val bad = files.flatMap { f -> violations(f.readText()).map { "${f.name}:$it" } }
        assertEquals("install the store with VoiceRecordingStore.createForTest and clear it with resetForTest, which take the lock:\n${bad.joinToString("\n")}", emptyList<String>(), bad)
    }

    @Test fun `the scan finds the reflective write it exists to stop`() {
        val old = """VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, store)"""
        assertEquals(1, violations("val a = 1\n$old").size)
        assertEquals(1, violations("""val f = VoiceRecordingStore.Companion::class.java.getDeclaredField("x")""").size)
        assertEquals(1, violations("""Class.forName("dev.sudharsana.babbleflow.VoiceRecordingStore").getDeclaredField("instance")""").size)
        assertEquals("through an instance", 1, violations("""store.javaClass.getDeclaredField("instance").apply { isAccessible = true }.set(null, store)""").size)
        assertEquals("through a local's class", 1, violations("""local::class.java.getDeclaredField( "instance" ).apply { isAccessible = true }""").size)
        assertEquals("a receiver on the line before", 1, violations("""    .getDeclaredField("instance")""").size)
        assertEquals("the allow listed meeting singleton", 0, violations("""val f = MeetingRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }""").size)
        assertEquals("a method list is read only and stays allowed", 0, violations("assertTrue(VoiceRecordingStore::class.java.methods.none { it.name == \"staging\" })").size)
        assertEquals(0, violations("VoiceRecordingStore.createForTest(root, cipher)").size)
    }
}
