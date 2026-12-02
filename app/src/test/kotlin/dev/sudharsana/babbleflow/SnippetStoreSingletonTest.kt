package dev.sudharsana.babbleflow

import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One store per process, so the lock of `@Synchronized` is the only lock on the file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnippetStoreSingletonTest {
    @Test fun `get returns the same store every time`() {
        val app = RuntimeEnvironment.getApplication()
        assertSame(SnippetStore.get(app), SnippetStore.get(app))
        assertSame(SnippetStore.get(app), SnippetStore.get(app.applicationContext))
    }
}
