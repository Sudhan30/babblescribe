package dev.sudharsana.babbleflow

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Robolectric test that pins an Android version other than 35 and runs in the default legacy graphics mode opens the shared native runtime
 * jar and never closes it. The next native graphics test in the same test JVM then fails in Robolectric's font copy with
 * FileSystemAlreadyExistsException, and every native graphics test after it fails with UnsatisfiedLinkError. Which JVM a class lands in depends on
 * how many classes exist (forkEvery in app/build.gradle.kts), so adding an unrelated test class can expose it. Declaring native graphics on
 * such a class avoids the legacy path.
 */
class RobolectricGraphicsModeGuardTest {
    private val sdkList = Regex("""sdk\s*=\s*\[([^\]]*)]""")

    private fun roots(): List<File> {
        val app = listOf(File("src"), File("app/src")).first { it.isDirectory && File(it, "main").isDirectory }
        return app.listFiles { f -> f.isDirectory && f.name.startsWith("test") }!!.toList()
    }

    /** The test files that name an Android version other than 35 inside an sdk list and do not declare native graphics. */
    internal fun offenders(files: List<File>): List<String> = files.filter { it.extension == "kt" && it.name != "RobolectricGraphicsModeGuardTest.kt" }
        .filter { f ->
            val text = f.readText()
            val pinsOther = sdkList.findAll(text).any { m -> m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.any { it != "35" } }
            pinsOther && !text.contains("@GraphicsMode(GraphicsMode.Mode.NATIVE)")
        }.map { it.name }

    @Test fun `a test that pins an Android version other than 35 declares native graphics`() {
        val files = roots().flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
        val bad = offenders(files)
        assertTrue("These tests pin another Android version in legacy graphics mode; add @GraphicsMode(GraphicsMode.Mode.NATIVE): $bad", bad.isEmpty())
    }

    @Test fun `the check finds a legacy test that pins version 34 and passes a native one`() {
        val dir = File.createTempFile("graphics-guard", "").apply { delete(); mkdirs() }
        try {
            val legacy = File(dir, "Legacy.kt").apply { writeText("@Config(sdk = [34, 35])\nclass Legacy") }
            val native = File(dir, "Native.kt").apply { writeText("@GraphicsMode(GraphicsMode.Mode.NATIVE)\n@Config(sdk = [34])\nclass Native") }
            val plain = File(dir, "Plain.kt").apply { writeText("@Config(sdk = [35])\nclass Plain") }
            assertTrue(offenders(listOf(legacy, native, plain)) == listOf("Legacy.kt"))
        } finally { dir.deleteRecursively() }
    }
}
