package dev.sudharsana.babbleflow

import android.app.Application
import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** E-001: starting the app must not load the native speech engine unless a phone model is installed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeWarmStartupTest {
    private val runs = AtomicInteger()
    private val oldLoader = NativeEngine.loader
    private val oldAbis = NativeEngine.deviceAbis

    @Before fun setUp() {
        NativeEngine.deviceAbis = { listOf("arm64-v8a") }
        NativeEngine.loader = { runs.incrementAndGet() }
        NativeEngine.resetForTest()
    }
    @After fun tearDown() { NativeEngine.loader = oldLoader; NativeEngine.deviceAbis = oldAbis; NativeEngine.resetForTest() }

    private fun start(installed: Boolean = false): BabbleFlowApplication {
        val base = RuntimeEnvironment.getApplication()
        val app = object : BabbleFlowApplication() { override fun processNameOf() = base.packageName; override fun phoneModelInstalled() = installed }
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        app.onCreate()
        for (t in listOfNotNull(app.newestStampThread, app.nativeWarmThread)) { t.join(WAIT_MILLIS); assertFalse("startup thread ${t.name} still running after $WAIT_MILLIS ms", t.isAlive) }
        return app
    }

    @Test fun `startup with no phone model installed loads no native library`() {
        File(RuntimeEnvironment.getApplication().filesDir, "models").deleteRecursively()
        start()
        Thread.sleep(200) // a load would run on its own worker thread
        assertEquals(0, runs.get())
    }

    @Test fun `startup with a phone model installed warms the engine off the main thread`() {
        start(installed = true)
        assertTrue(NativeEngine.available)
        assertEquals(1, runs.get())
    }

    @Test fun `the real model check finds nothing in an empty files folder`() {
        File(RuntimeEnvironment.getApplication().filesDir, "models").deleteRecursively()
        val app = object : BabbleFlowApplication() { override fun processNameOf() = packageName }
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }.invoke(app, RuntimeEnvironment.getApplication())
        assertFalse("no onCreate here, so no startup threads of its own", app.phoneModelInstalled())
    }
}
