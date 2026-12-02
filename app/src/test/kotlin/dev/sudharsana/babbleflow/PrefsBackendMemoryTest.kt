package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The remembered backend and the GPU first timeout count live together, per app build and driver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrefsBackendMemoryTest {
    private val c get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { c.getSharedPreferences("local_polish_backend", 0).edit().clear().commit() }

    @Test fun `the count survives a new instance, which is a new process, and the choice with it`() {
        val a = PrefsBackendMemory(c, "build-1")
        assertNull(a.preferred()); assertEquals(0, a.gpuFirstTimeouts())
        assertEquals(1, a.addGpuFirstTimeout())
        val b = PrefsBackendMemory(c, "build-1")
        assertEquals(1, b.gpuFirstTimeouts()); assertEquals(2, b.addGpuFirstTimeout())
        b.remember(LocalPolishBackend.CPU)
        val d = PrefsBackendMemory(c, "build-1")
        assertEquals(LocalPolishBackend.CPU, d.preferred()); assertEquals("remember rewrites the file, so the count is gone", 0, d.gpuFirstTimeouts())
    }

    @Test fun `a new build or driver starts with no choice and a zero count`() {
        val old = PrefsBackendMemory(c, "build-1"); old.remember(LocalPolishBackend.CPU); old.addGpuFirstTimeout()
        val updated = PrefsBackendMemory(c, "build-2")
        assertNull("a fresh GPU try after an update", updated.preferred()); assertEquals(0, updated.gpuFirstTimeouts())
        assertEquals(1, updated.addGpuFirstTimeout())
        updated.remember(LocalPolishBackend.GPU)
        assertEquals(LocalPolishBackend.GPU, updated.preferred()); assertEquals(0, updated.gpuFirstTimeouts())
        // The old build's key is gone with the rewrite: nothing of it can come back.
        assertNull(PrefsBackendMemory(c, "build-1").preferred())
    }

    @Test fun `the count is written before the call returns, because the process ends right after`() {
        PrefsBackendMemory(c, "b").addGpuFirstTimeout()
        // A second reader of the same file, without waiting for a background write, sees it.
        assertEquals(1, c.getSharedPreferences("local_polish_backend", 0).getInt("b#gpu_first_timeouts", 0))
    }
}
