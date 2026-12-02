package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread

/**
 * `pendingWork()` listed the repository's running jobs with Kotlin's `toList()`, which reads the size of a copy on write list and then its first element.
 * A job finishing in between emptied the list and threw ArrayIndexOutOfBoundsException (seen on the runner in SuggestedTitleTest). It must be a snapshot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PendingWorkRaceTest {
    @Test fun `listing the running jobs while they finish never throws`() {
        val app=RuntimeEnvironment.getApplication()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"pw-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        val failure=AtomicReference<Throwable?>(null)
        val running=java.util.concurrent.atomic.AtomicBoolean(true)
        val reader=thread {
            try {while(running.get()) {repo.pendingWork().size}} catch(t:Throwable) {failure.set(t)}
        }
        try {
            repeat(30_000) {if(failure.get()==null) repo.background {}}
            runBlocking {repo.pendingWork().forEach {it.join()}}
        } finally {running.set(false);reader.join()}
        assertNull("pendingWork threw ${failure.get()}",failure.get())
    }
}
