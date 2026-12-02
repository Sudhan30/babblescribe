package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The space the models use: speech model folders, the speaker pack folder and the polishing files, counted once each. */
class ModelStorageTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun file(parent: File, name: String, bytes: Int) = File(parent, name).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }

    @Test fun `a folder counts every file under it, nested ones too, and a missing folder counts nothing`() {
        val dir = tmp.newFolder("whisper")
        file(dir, "encoder.onnx", 1_000); file(dir, "sub/tokens.txt", 24)
        assertEquals(1_024L, ModelStorage.dirBytes(dir))
        assertEquals(0L, ModelStorage.dirBytes(File(tmp.root, "not-there")))
    }

    @Test fun `the total adds speech folders, the speaker pack and the polishing files, and leaves out what is not installed`() {
        val a = tmp.newFolder("a"); val b = tmp.newFolder("b"); val pack = tmp.newFolder("pack")
        file(a, "x", 100); file(b, "y", 200); file(pack, "z", 30)
        val polish = file(tmp.newFolder("polish"), "gemma.litertlm", 4_000)
        assertEquals(4_330L, ModelStorage.total(listOf(a, b), pack, listOf(polish)))
        assertEquals("no pack installed", 4_300L, ModelStorage.total(listOf(a, b), null, listOf(polish)))
        assertEquals("a polishing file that is gone counts nothing", 300L, ModelStorage.total(listOf(a, b), null, listOf(File(tmp.root, "gone.litertlm"))))
        assertEquals(0L, ModelStorage.total(emptyList(), null, emptyList()))
    }
}
