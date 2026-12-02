package dev.sudharsana.babbleflow

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

/** A provider that counts every call, so a test can prove a refused share touched nothing. */
class CountingAudioProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        calls.incrementAndGet()
        val columns = projection ?: arrayOf("_size")
        return MatrixCursor(columns).apply { addRow(columns.map { if (it == "_size") file?.length() else if (it == "duration") 60_000L else null }.toTypedArray()) }
    }
    override fun getType(uri: Uri): String { calls.incrementAndGet(); return "audio/ogg" }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        calls.incrementAndGet(); opens.incrementAndGet()
        return ParcelFileDescriptor.open(file!!, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    companion object {
        val calls = AtomicInteger()
        /** Only the calls that open the file's bytes. */
        val opens = AtomicInteger()
        @Volatile var file: File? = null
    }
}

/**
 * The share entry takes untrusted input from any app on the phone (design share-audio-in, sections 1 and 9). Every refusal is proven twice: the pure
 * check names the refusal, and the activity built on a hostile intent touches no provider, stages nothing and adds no job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareAudioActivitySecurityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val pkg get() = app.packageName
    private val good = Uri.parse("content://test.audio/voice")
    private val tmp = File(RuntimeEnvironment.getApplication().cacheDir, "share-activity-test-${UUID.randomUUID()}")

    @Before fun setUp() {
        ShareJobs.resetForTest(); ShareAudioActivity.intakeFactory = null; ShareAudioActivity.factsFactory = null
        CountingAudioProvider.calls.set(0); CountingAudioProvider.opens.set(0)
        tmp.mkdirs()
        CountingAudioProvider.file = File(tmp, "voice.bin").also { it.writeBytes(ByteArray(4_000).also { b -> Random(3).nextBytes(b) }) }
        Robolectric.buildContentProvider(CountingAudioProvider::class.java).create("test.audio")
        Robolectric.buildContentProvider(CountingAudioProvider::class.java).create("$pkg.fileprovider")
    }

    @After fun tearDown() { ShareJobs.resetForTest(); ShareAudioActivity.intakeFactory = null; ShareAudioActivity.factsFactory = null; tmp.deleteRecursively() }

    private fun send(vararg uris: Uri?): Intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).setType("audio/ogg").putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).setType("audio/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.filterNotNull()))

    private fun check(uris: List<Uri>?, historyOn: Boolean = true, open: Int = 0) = ShareEntry.check(uris, pkg, historyOn, open)
    private fun refusal(c: ShareEntry.Checked) = (c as? ShareEntry.Checked.Refused)?.reason

    // ---- the pure checks, one per refusal ----

    @Test fun `a file link is refused`() {
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(check(listOf(Uri.parse("file:///sdcard/voice.opus")))))
    }

    @Test fun `links of every other scheme are refused`() {
        for (u in listOf("http://example.com/a.mp3", "https://example.com/a.mp3", "android.resource://x/1", "intent://x", "data:audio/ogg;base64,AAAA", "javascript:1", "CONTENT://test.audio/x", "")) {
            assertEquals(u, ShareRefusal.NOT_CONTENT, refusal(check(listOf(Uri.parse(u)))))
        }
    }

    @Test fun `nothing shared, or a malformed list, is refused`() {
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(check(null)))
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(check(emptyList())))
    }

    @Test fun `one bad link refuses the whole share`() {
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(check(listOf(good, Uri.parse("file:///x")))))
        assertEquals(ShareRefusal.OWN_AUTHORITY, refusal(check(listOf(good, Uri.parse("content://$pkg.fileprovider/x")))))
    }

    @Test fun `the apps own provider is refused however the authority is written`() {
        for (u in listOf(
            "content://$pkg.fileprovider/recordings/a", "content://${pkg.uppercase()}.FILEPROVIDER/a", "content://0@$pkg.fileprovider/a",
            "content://user@$pkg.fileprovider:80/a", "content://$pkg.fileprovider@elsewhere/a", "content://${pkg.uppercase()}@elsewhere/a", "content://$pkg/a", "content://$pkg.other/a", "content://%${"%02x".format(pkg[0].code)}${pkg.drop(1)}.fileprovider/a",
        )) assertEquals(u, ShareRefusal.OWN_AUTHORITY, refusal(check(listOf(Uri.parse(u)))))
    }

    @Test fun `another apps provider is accepted`() {
        for (u in listOf("content://media/external/audio/media/1", "content://com.whatsapp.provider.media/item/1", "content://test.audio/voice")) {
            assertTrue(u, check(listOf(Uri.parse(u))) is ShareEntry.Checked.Ok)
        }
    }

    @Test fun `history off is refused with the history reason`() {
        assertEquals(ShareRefusal.HISTORY_OFF, refusal(check(listOf(good), historyOn = false)))
    }

    @Test fun `a full queue is refused`() {
        assertEquals(ShareRefusal.QUEUE_FULL, refusal(check(listOf(good), open = ShareJobs.MAX_OPEN)))
        assertTrue(check(listOf(good), open = ShareJobs.MAX_OPEN - 1) is ShareEntry.Checked.Ok)
    }

    @Test fun `the refusals come in the order of the design`() {
        val own = Uri.parse("content://$pkg.fileprovider/a")
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(check(listOf(Uri.parse("file:///x"), own), historyOn = false, open = 10)))
        assertEquals(ShareRefusal.OWN_AUTHORITY, refusal(check(listOf(own), historyOn = false, open = 10)))
        assertEquals(ShareRefusal.HISTORY_OFF, refusal(check(listOf(good), historyOn = false, open = 10)))
    }

    @Test fun `several files take only the room the queue has and the rest are counted`() {
        val many = (1..8).map { Uri.parse("content://test.audio/$it") }
        val ok = check(many, open = 7) as ShareEntry.Checked.Ok
        assertEquals(3, ok.accepted.size); assertEquals(5, ok.notFitting)
        assertEquals(many.take(3), ok.accepted)
    }

    @Test fun `every refusal has a fixed sentence and a code with no name in it`() {
        for (r in ShareRefusal.entries) {
            val text = app.getString(r.message)
            assertTrue(r.code.matches(Regex("SHARE_[A-Z_]+"))); assertFalse(text.contains("%"))
        }
        assertEquals(setOf("SHARE_NOT_CONTENT", "SHARE_OWN_AUTHORITY", "SHARE_HISTORY_OFF", "SHARE_QUEUE_FULL"), ShareRefusal.entries.map { it.code }.toSet())
    }

    // ---- the extras of the intent ----

    @Test fun `streams reads one link, or many`() {
        assertEquals(listOf(good), ShareEntry.streams(send(good)))
        val two = Uri.parse("content://test.audio/two")
        assertEquals(listOf(good, two), ShareEntry.streams(send(good, two)))
    }

    @Test fun `streams gives null for the wrong action, the wrong type, or a mixed list`() {
        assertNull(ShareEntry.streams(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_STREAM, good)))
        assertNull(ShareEntry.streams(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, "content://test.audio/voice")))
        assertNull(ShareEntry.streams(Intent(Intent.ACTION_SEND)))
        assertNull(ShareEntry.streams(Intent(Intent.ACTION_SEND_MULTIPLE).putStringArrayListExtra(Intent.EXTRA_STREAM, arrayListOf("a", "b"))))
        assertNull(ShareEntry.streams(Intent(Intent.ACTION_SEND_MULTIPLE)))
    }

    @Test fun `a huge list is cut before it is used`() {
        val huge = (1..(ShareEntry.MAX_READ + 50)).map { Uri.parse("content://test.audio/$it") }
        assertEquals(ShareEntry.MAX_READ, ShareEntry.streams(send(*huge.toTypedArray()))!!.size)
    }

    // ---- the activity on a hostile intent: nothing is touched ----

    private fun assertUntouched() {
        assertEquals("no provider call", 0, CountingAudioProvider.calls.get())
        assertEquals("no job", 0, ShareJobs.get(app).all().size)
        assertFalse("no staging folder", File(app.filesDir, "import-staging").exists())
    }

    private fun open(intent: Intent) {
        val controller = Robolectric.buildActivity(ShareAudioActivity::class.java, intent).create().start().resume().visible()
        shadowOf(Looper.getMainLooper()).idle()
        try { assertUntouched() } finally { controller.pause().stop().destroy() }
    }

    @Test fun `the activity refuses a file link and touches nothing`() = open(send(Uri.fromFile(File(app.filesDir, "secret.bin"))))

    @Test fun `the activity refuses its own provider and touches nothing`() = open(send(Uri.parse("content://$pkg.fileprovider/recordings/x")))

    @Test fun `the activity refuses a share with no stream and touches nothing`() = open(Intent(Intent.ACTION_SEND).setType("audio/ogg"))

    @Test fun `the activity refuses while Save notes in history is off and touches nothing`() {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        open(send(good))
    }

    @Test fun `the activity refuses a full queue and touches nothing`() {
        repeat(ShareJobs.MAX_OPEN) { ShareJobs.get(app).add(ShareJob("full-$it", ShareDestination.FLOW, "", it.toLong())) }
        val controller = Robolectric.buildActivity(ShareAudioActivity::class.java, send(good)).create().start().resume().visible()
        shadowOf(Looper.getMainLooper()).idle()
        try {
            assertEquals(0, CountingAudioProvider.calls.get())
            assertEquals(ShareJobs.MAX_OPEN, ShareJobs.get(app).all().size)
            assertFalse(File(app.filesDir, "import-staging").exists())
        } finally { controller.pause().stop().destroy() }
    }

    // ---- logs and the alias ----

    @Test fun `no name and no link is ever logged`() {
        ShadowLog.clear()
        val named = Uri.parse("content://test.audio/SECRET-VOICE-NAME.opus")
        for (intent in listOf(send(named), send(Uri.parse("file:///sdcard/SECRET-VOICE-NAME.opus")), send(Uri.parse("content://$pkg.fileprovider/SECRET-VOICE-NAME"))))
            Robolectric.buildActivity(ShareAudioActivity::class.java, intent).create().start().resume().visible().also { shadowOf(Looper.getMainLooper()).idle() }.pause().stop().destroy()
        assertTrue("nothing logged at all by the share entry", ShadowLog.getLogs().none { it.msg.contains("SECRET-VOICE-NAME") || (it.throwable?.toString()?.contains("SECRET-VOICE-NAME") == true) })
        assertTrue(ShadowLog.getLogs().none { it.tag.contains("Share", ignoreCase = true) })
    }

    @Test fun `the share sources never log`() {
        for (name in listOf("ShareAudioActivity.kt", "ShareIntake.kt", "ShareSheet.kt")) {
            val text = File("src/main/kotlin/dev/sudharsana/babbleflow/$name").readText()
            assertFalse("$name uses Log", Regex("""\bLog\.[a-z]\(|println\(|Timber|printStackTrace""").containsMatchIn(text))
        }
    }

    @Test fun `the alias is off in release resources and on only in the debug and spike source sets`() {
        val src = File("src")
        // Every values folder of every source set, not just values/: a release, flavor or qualified override would turn the entry on too.
        val found = src.walkTopDown().filter { it.isFile && it.extension == "xml" && it.parentFile.name.startsWith("values") && it.readText().contains("share_audio_enabled") }
            .map { it.relativeTo(src).path }.sorted().toList()
        assertEquals("only main, debug and spike (the installable test build) define the switch", listOf("debug/res/values/bools.xml", "main/res/values/bools.xml", "spike/res/values/bools.xml"), found)
        fun value(set: String) = Regex("""<bool name="share_audio_enabled">(\w+)</bool>""").find(File(src, "$set/res/values/bools.xml").readText())!!.groupValues[1]
        assertEquals("false", value("main")); assertEquals("true", value("debug")); assertEquals("true", value("spike"))
    }

    @Test fun `no source set asks for broad storage or media read permission`() {
        for (m in File("src").walkTopDown().filter { it.name == "AndroidManifest.xml" }) {
            val text = m.readText()
            assertFalse("${m.path} READ_MEDIA_AUDIO", text.contains("READ_MEDIA_AUDIO"))
            assertFalse("${m.path} READ_EXTERNAL_STORAGE", text.contains("READ_EXTERNAL_STORAGE"))
            assertFalse("${m.path} MANAGE_EXTERNAL_STORAGE", text.contains("MANAGE_EXTERNAL_STORAGE"))
        }
    }

    @Test fun `a link the sending app cannot read itself is refused`() {
        val other = Uri.parse("content://test.audio/other")
        assertEquals(ShareRefusal.NOT_CONTENT, refusal(ShareEntry.check(listOf(good, other), pkg, true, 0) { it != other }))
        assertTrue(ShareEntry.check(listOf(good), pkg, true, 0) { true } is ShareEntry.Checked.Ok)
    }

    @Test fun `the window ignores taps while another window covers it`() {
        val controller = Robolectric.buildActivity(ShareAudioActivity::class.java, send(good)).create()
        try { assertTrue(controller.get().window.decorView.filterTouchesWhenObscured) } finally { controller.destroy() }
    }

    @Test fun `the manifest declares a private activity and one exported alias for audio only`() {
        val xml = File("src/main/AndroidManifest.xml").readText()
        val activity = Regex("""<activity\s[^>]*android:name="\.ShareAudioActivity"[^>]*/?>""").find(xml)!!.value
        assertTrue(activity, activity.contains("""android:exported="false""""))
        val alias = Regex("""<activity-alias\s[^>]*android:name="\.ShareAudioEntry".*?</activity-alias>""", RegexOption.DOT_MATCHES_ALL).find(xml)!!.value
        assertTrue(alias.contains("""android:exported="true"""")); assertTrue(alias.contains("""android:enabled="@bool/share_audio_enabled""""))
        assertTrue(alias.contains("""android:targetActivity=".ShareAudioActivity""""))
        assertEquals(setOf("audio/*"), Regex("""android:mimeType="([^"]+)"""").findAll(alias).map { it.groupValues[1] }.toSet())
        assertEquals(setOf("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"), Regex("""<action android:name="([^"]+)"""").findAll(alias).map { it.groupValues[1] }.toSet())
        assertFalse("no video type", alias.contains("video"))
        assertEquals("only the alias is exported among the share parts", 1, Regex("""android:name="\.ShareAudio\w+"[^>]*android:exported="true"""").findAll(xml).count())
    }

    // ---- Start, end to end, with the encrypted staging replaced by a test key ----

    @Test fun `Start copies the file, adds its job, starts the service and confirms on screen`() {
        // A fresh phone has no runnable speech step, so the real facts would grey every row: this test is about Start, not about that.
        ShareAudioActivity.factsFactory = { FakeShareFacts() }
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val hmac = KeyGenerator.getInstance("HmacSHA256").generateKey()
        val staging = ImportStaging(File(tmp, "stg"), AesHistoryCipher { aes }, { hmac }, { Long.MAX_VALUE / 2 })
        val jobs = ShareJobs.get(app)
        ShareAudioActivity.intakeFactory = {
            ShareIntake(staging, jobs, ImportDuplicates(File(tmp, "dup.json")), { app.contentResolver.openInputStream(it) }, { app.contentResolver.getType(it) }, { false }, { 3L })
        }
        ActivityScenario.launch<ShareAudioActivity>(send(good)).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("nothing is opened before Start (only the size and length are asked)", 0, CountingAudioProvider.opens.get())
            assertTrue("no staged file before Start", staging.stagedIds().isEmpty()); assertEquals(0, jobs.all().size)
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { jobs.all().size == 1 }
            val job = jobs.all().single()
            assertEquals(ShareState.STAGED, job.state); assertEquals(3L, job.historyEpoch)
            assertTrue(staging.exists(job.id))
            assertEquals("the file was opened once, after Start", 1, CountingAudioProvider.opens.get())
            compose.waitUntilIdling { ShadowToast.getTextOfLatestToast() != null }
            assertEquals(app.getString(R.string.share_confirm), ShadowToast.getTextOfLatestToast())
            val started = shadowOf(app).nextStartedService
            assertNotNull(started); assertEquals(ShareImportService::class.java.name, started.component!!.className)
            // The choice is remembered for the next share.
            assertEquals(job.destination, ShareChoices.destination(app.appPrefs()))
        }
    }

    @Test fun `closing the sheet stores nothing and starts nothing`() {
        ActivityScenario.launch<ShareAudioActivity>(send(good)).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            // The scrim tap reaches the sheet's own dismiss, the same path as a swipe or Back.
            compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntilIdling { var finishing = false; scenario.onActivity { finishing = it.isFinishing }; finishing }
        }
        assertEquals(0, ShareJobs.get(app).all().size)
        assertFalse(File(app.filesDir, "import-staging").exists())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun `Start refuses a destination that a switch blocked after the sheet was shown`() {
        val facts = FakeShareFacts()
        ShareAudioActivity.factsFactory = { facts }
        val boom = ShareIntake(ImportStaging(File(tmp, "stg"), AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }, { KeyGenerator.getInstance("HmacSHA256").generateKey() }), ShareJobs.get(app),
            ImportDuplicates(File(tmp, "dup.json")), { app.contentResolver.openInputStream(it) }, { null }, { false }, { 0L })
        ShareAudioActivity.intakeFactory = { boom }
        app.appPrefs().edit().putString(ShareChoices.DESTINATION_KEY, ShareDestination.FLOW.wire).commit()
        ActivityScenario.launch<ShareAudioActivity>(send(good)).use {
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(1_000)
            facts.phoneOnly = true
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isEmpty() }
        }
        assertEquals(0, CountingAudioProvider.opens.get()); assertEquals(0, ShareJobs.get(app).all().size)
    }

    @Test fun `an error while copying shows a refusal and does not crash or leave a job`() {
        ShareAudioActivity.factsFactory = { FakeShareFacts() }
        ShareAudioActivity.intakeFactory = { error("disk exploded") }
        ActivityScenario.launch<ShareAudioActivity>(send(good)).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isEmpty() }
            var finishing = true; scenario.onActivity { finishing = it.isFinishing }
            assertFalse("the screen stays up with a message", finishing)
        }
        assertEquals(0, ShareJobs.get(app).all().size)
    }
}
