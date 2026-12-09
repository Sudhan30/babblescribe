package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * The service and the connector around it, inside Robolectric (no second process, no native code). What is checked: a late message after the app has
 * unbound starts nothing, a pass answers with the token it was sent, and a second connection sends no second run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val replies = mutableListOf<Message>()
    private val sink = Messenger(object : Handler(Looper.getMainLooper()) { override fun handleMessage(msg: Message) { replies += Message.obtain(msg) } })

    @Before fun setUp() {
        val dir = File(app.filesDir, "models/${SpeakerPack.ARCHIVE}").apply { deleteRecursively(); mkdirs() }
        for (f in SpeakerPack.FILES) RandomAccessFile(File(dir, f.name), "rw").use { it.setLength(f.bytes) }   // right sizes, wrong bytes: the hash check will refuse
    }
    @After fun tearDown() { File(app.filesDir, "models").deleteRecursively() }

    private fun pfd() = ParcelFileDescriptor.open(File.createTempFile("pcm", ".bin", app.cacheDir), ParcelFileDescriptor.MODE_READ_ONLY)
    private fun runMessage(token: Int) = Message.obtain(null, SpeakerProtocol.MSG_RUN).apply {
        data = SpeakerProtocol.runBundle(SpeakerProtocol.Request(File(app.filesDir, "models/${SpeakerPack.ARCHIVE}"), 60_000, null, token), pfd()); replyTo = sink
    }
    /** Waits for the run's last word, a failure or an answer, which the service posts (from a worker thread for a real run) to the paused main looper. */
    private fun awaitEnd() = awaitIdling("the speaker service's MSG_FAILED or MSG_RESULT", seen = { "replies ${replies.map { it.what }}" }) {
        replies.any { it.what == SpeakerProtocol.MSG_FAILED || it.what == SpeakerProtocol.MSG_RESULT }
    }

    @Test fun `a run is answered with its own token, started first and then a failure because the files are not the pinned bytes`() {
        val service = Robolectric.buildService(SpeakerService::class.java).create().get()
        Messenger(service.onBind(Intent())).send(runMessage(41)); awaitEnd()
        assertEquals(SpeakerProtocol.MSG_STARTED, replies.first().what)
        assertTrue("every reply carries the token", replies.all { SpeakerProtocol.tokenOf(it.data) == 41 })
        assertEquals("the pack is hashed before anything loads, so this ends in a failure", SpeakerProtocol.MSG_FAILED, replies.last().what)
        assertTrue("no model was built and no answer was made", replies.none { it.what == SpeakerProtocol.MSG_RESULT })
    }

    @Test fun `a run that arrives after the app unbound starts nothing`() {
        val service = Robolectric.buildService(SpeakerService::class.java).create().get()
        val binder = service.onBind(Intent())
        service.onUnbind(Intent())
        Messenger(binder).send(runMessage(42)); awaitEnd()
        assertEquals(listOf(SpeakerProtocol.MSG_FAILED), replies.map { it.what })
        assertEquals(42, SpeakerProtocol.tokenOf(replies.single().data))
    }

    @Test fun `a run that arrives after the service was destroyed starts nothing`() {
        val controller = Robolectric.buildService(SpeakerService::class.java).create()
        val binder = controller.get().onBind(Intent())
        controller.destroy()
        Messenger(binder).send(runMessage(43)); awaitEnd()
        assertEquals(listOf(SpeakerProtocol.MSG_FAILED), replies.map { it.what })
    }

    @Test fun `a run with no token or a bad request is refused`() {
        val service = Robolectric.buildService(SpeakerService::class.java).create().get()
        val binder = service.onBind(Intent())
        Messenger(binder).send(runMessage(0)); awaitEnd()
        assertEquals(listOf(SpeakerProtocol.MSG_FAILED), replies.map { it.what })
    }

    // ---- the connector: only the first connection sends ----
    @Test fun `a restarted service that connects again is sent no second run`() {
        val received = mutableListOf<Message>()
        val fake = Messenger(object : Handler(Looper.getMainLooper()) { override fun handleMessage(msg: Message) { received += Message.obtain(msg) } })
        val name = ComponentName(app, SpeakerService::class.java)
        shadowOf(app).setComponentNameAndServiceForBindService(name, fake.binder)
        val events = mutableListOf<String>()
        val listener = object : SpeakerListener {
            override fun started(pid: Int) {}; override fun progress(percent: Int) {}; override fun result(data: android.os.Bundle) {}; override fun failed() {}
            override fun died() { events += "died" }
        }
        val session = ServiceSpeakerConnector(app).open(SpeakerProtocol.Request(File(app.filesDir, "models/${SpeakerPack.ARCHIVE}"), 60_000, null, 9), pfd(), listener)
        shadowOf(Looper.getMainLooper()).idle()
        val connection = shadowOf(app).boundServiceConnections.single()
        connection.onServiceConnected(name, fake.binder)   // the restart: Android connects again
        connection.onServiceConnected(name, fake.binder)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("one run, however many times the service connected", 1, received.count { it.what == SpeakerProtocol.MSG_RUN })
        assertTrue("nothing failed", events.isEmpty())
        session.close()
    }

    @Test fun `a session closed before the service connected sends nothing when it connects later`() {
        val received = mutableListOf<Message>()
        val fake = Messenger(object : Handler(Looper.getMainLooper()) { override fun handleMessage(msg: Message) { received += Message.obtain(msg) } })
        val name = ComponentName(app, SpeakerService::class.java)
        shadowOf(app).setComponentNameAndServiceForBindService(name, fake.binder)   // Robolectric connects on the next loop turn
        val listener = object : SpeakerListener {
            override fun started(pid: Int) {}; override fun progress(percent: Int) {}; override fun result(data: android.os.Bundle) {}; override fun failed() {}; override fun died() {}
        }
        val p = pfd()
        val session = ServiceSpeakerConnector(app).open(SpeakerProtocol.Request(File(app.filesDir, "models/${SpeakerPack.ARCHIVE}"), 60_000, null, 9), p, listener)
        session.close()
        assertTrue("the read end was closed by the session", runCatching { p.fileDescriptor.valid() }.getOrDefault(false).not())
        shadowOf(app).boundServiceConnections.forEach { it.onServiceConnected(name, fake.binder) }   // a connection that still arrives
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(received.isEmpty())
    }
}
