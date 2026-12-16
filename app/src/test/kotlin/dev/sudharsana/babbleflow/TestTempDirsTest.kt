package dev.sudharsana.babbleflow

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestTempDirsTest {
    @Test fun `cleanup removes a directory that holds files and subdirectories`() {
        val dir = TestTempDirs.create("temp-dirs-test")
        File(dir, "sub/deeper").mkdirs()
        File(dir, "a.bin").writeText("x")
        File(dir, "sub/deeper/b.bin").writeText("y")
        assertTrue(dir.exists())
        TestTempDirs.cleanup()
        assertFalse("a non empty directory must be gone", dir.exists())
    }

    @Test fun `cleanup can run twice`() {
        val dir = TestTempDirs.create("temp-dirs-twice")
        TestTempDirs.cleanup()
        TestTempDirs.cleanup()
        assertFalse(dir.exists())
    }
}
