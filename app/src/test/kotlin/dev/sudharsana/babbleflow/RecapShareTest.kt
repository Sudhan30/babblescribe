package dev.sudharsana.babbleflow

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.test.core.app.ApplicationProvider
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The recap picture: what it may say, how it is shared and what happens when sharing fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2000dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecapShareTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val zone = ZoneOffset.UTC
    private val now = LocalDateTime.parse("2026-11-18T12:00:00").toInstant(zone)

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        File(app.cacheDir, RECAP_PICTURE_DIR).deleteRecursively()
        forgetProviderRoots()
    }

    /** FileProvider keeps the folders of each authority for the life of the JVM, and every Robolectric test has a new cache folder. */
    private fun forgetProviderRoots() {
        val cache = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (cache.get(null) as MutableMap<*, *>).clear()
    }

    private val entries = (5..9).map {
        val text = "Zanzibar quokka told Priyanka about Whatsapp".repeat(3)
        TranscriptEntry(id = "n$it", createdAt = LocalDateTime.parse("2026-10-0${it}T09:00:00").toInstant(zone).toEpochMilli(),
            text = text, original = text, title = "Xylophone budget", durationMs = 4_000, source = "keyboard", provider = "Acmespeech", model = "acme-model")
    }

    private fun figures(): RecapFigures {
        val period = PeriodRecaps.periods(entries, now, zone).months.single()
        return PeriodRecaps.figures(entries, period, now, zone, 36)
    }

    @Test fun nothingFromANoteReachesThePictureText() {
        val text = recapPictureText(app, figures())
        val all = text.description.lowercase()
        for (secret in listOf("zanzibar", "quokka", "priyanka", "whatsapp", "xylophone", "budget", "acme", "keyboard")) assertFalse(secret, secret in all)
        assertEquals("BabbleScribe", text.appName)
        assertEquals("October 2026", text.period)
        assertTrue(text.lines.containsAll(listOf("Days with dictation: 5 days", "Longest streak: 5 days")))
        // The whole picture source holds only words the app itself ships and figures.
        assertEquals(listOf("words", "days", "streak", "longest", "busiest"), text.rows.map { it.tag })
    }

    @Test fun theTimeSavedIsTheLargeFigureAndWordsTakeItsPlaceWithoutIt() {
        val timed = recapPictureText(app, figures())
        assertEquals("Time saved", timed.hero!!.label)
        assertEquals("Estimate, compared with typing at 36 words a minute.", timed.hero!!.note)
        val untimed = recapPictureText(app, figures().copy(savedMs = null))
        assertEquals(RecapHero(timed.rows.first().value, "Words", null), untimed.hero)
        assertEquals(listOf("days", "streak", "longest", "busiest"), untimed.rows.map { it.tag })
    }

    @Test fun theChartHoldsTheDaysOfTheMonthAndIsSaidInWords() {
        val text = recapPictureText(app, figures())
        assertEquals(31, text.bars.size)
        assertEquals(5, text.bars.count { it > 0 })
        assertEquals("Chart of words day by day. The highest: October 9, 16 words.", text.chart)
        assertTrue(text.chart!! in text.description)
    }

    @Test fun aYearChartsItsMonths() {
        val later = LocalDateTime.parse("2027-01-10T12:00:00").toInstant(zone)
        val spread = listOf("2026-03-05", "2026-04-05", "2026-10-05").mapIndexed { i, day ->
            entries.first().copy(id = "y$i", createdAt = LocalDateTime.parse("${day}T09:00:00").toInstant(zone).toEpochMilli())
        }
        val year = PeriodRecaps.periods(spread, later, zone).years.single()
        val text = recapPictureText(app, PeriodRecaps.figures(spread, year, later, zone, 36))
        assertEquals(12, text.bars.size)
        assertEquals("Chart of words month by month. The highest: October, 16 words.", text.chart)
    }

    @Test fun aChartOfFewerThanThreeBarsIsLeftOut() {
        val two = recapPictureText(app, figures().copy(activity = listOf(0, 5, 0, 7)))
        assertTrue(two.bars.isEmpty())
        assertNull(two.chart)
        assertEquals(4, recapPictureText(app, figures().copy(activity = listOf(1, 5, 0, 7))).bars.size)
    }

    @Test fun thePictureComparesOnlyWhenTheWordsWentUp() {
        val up = recapPictureText(app, figures().copy(change = 30))
        assertEquals("+30 words compared with September 2026.", up.change)
        assertTrue(up.change!! in up.description)
        for (change in listOf(-30L, 0L, null)) {
            val text = recapPictureText(app, figures().copy(change = change))
            assertNull("$change", text.change)
            assertFalse("$change", "compared with September" in text.description)
        }
        // The page still says it.
        assertEquals("-30 words compared with September 2026.", recapChangeLine(app, figures().copy(change = -30)))
    }

    @Test @Config(qualifiers = "zh-rCN-w412dp-h2000dp-xhdpi") fun theChineseBusiestTimeUsesAFullWidthComma() {
        val busiest = recapPictureText(app, figures().copy(busiest = 2 to 5)).rows.single { it.tag == "busiest" }.value
        assertTrue(busiest, "\uFF0C" in busiest)
        assertFalse(busiest, "," in busiest)
    }

    @Test fun theChartSaysWhatItsBarsCount() {
        val month = recapPictureText(app, figures())
        assertEquals("Words per day", month.chartCaption)
        assertEquals("Words per month", recapPictureText(app, figures().copy(period = RecapPeriod(InsightGrain.YEAR, java.time.LocalDate.of(2026, 1, 1), 0, true))).chartCaption)
        assertNull(recapPictureText(app, figures().copy(activity = null)).chartCaption)
        // Two captions of one line take the same room, so only the drawn words can tell the pictures apart.
        assertFalse(drawRecapPicture(app, month, LightColorScheme).sameAs(drawRecapPicture(app, month.copy(chartCaption = "Words per week"), LightColorScheme)))
    }

    @Test fun onATieTheChartNamesTheLatestDayAsInsightsDoes() {
        val text = recapPictureText(app, figures().copy(activity = listOf(5L, 9L, 0L, 9L, 1L)))
        assertEquals("Chart of words day by day. The highest: October 4, 9 words.", text.chart)
    }

    private fun comparison(change: Long, soFar: Boolean): String = recapChangeLine(
        compose.activity,
        figures().copy(change = change, period = RecapPeriod(InsightGrain.YEAR, java.time.LocalDate.of(2026, 1, 1), 0, soFar)),
    )!!

    @Test @Config(qualifiers = "zh-rCN-w412dp-h2000dp-xhdpi") fun aFallInChineseUsesTheMinusSign() {
        for (soFar in listOf(true, false)) {
            val line = comparison(-30, soFar)
            assertTrue(line, "\u221230" in line)
            assertFalse(line, "-" in line)
        }
        assertTrue("+30" in comparison(30, true))
    }

    @Test @Config(qualifiers = "ja-w412dp-h2000dp-xhdpi") fun aFallInJapaneseUsesTheMinusSign() {
        for (soFar in listOf(true, false)) {
            val line = comparison(-30, soFar)
            assertTrue(line, "\u221230" in line)
            assertFalse(line, "-" in line)
        }
    }

    /** True when some pixel in the chart's colour sits on a row that holds many separate runs of it, which only bars do. */
    private fun bars(picture: Bitmap): Int {
        val primary = LightColorScheme.primary.value.toLong().ushr(32).toInt()
        return (0 until picture.height).maxOf { y ->
            var runs = 0
            var inside = false
            for (x in 0 until picture.width) {
                val on = picture.getPixel(x, y) == primary
                if (on && !inside) runs++
                inside = on
            }
            runs
        }
    }

    @Test fun theChartIsDrawnAsOneBarForEachDay() {
        val every = figures().copy(activity = List(12) { 100L })
        val without = figures().copy(activity = null)
        val word = bars(drawRecapPicture(app, recapPictureText(app, without).copy(hero = null, rows = emptyList(), change = null, appName = ""), LightColorScheme))
        val chart = bars(drawRecapPicture(app, recapPictureText(app, every).copy(hero = null, rows = emptyList(), change = null, appName = ""), LightColorScheme))
        assertTrue("$chart over $word", chart >= 12)
    }

    @Test fun thePictureIsPortraitOpaqueAndFollowsTheTheme() {
        val text = recapPictureText(app, figures())
        val light = drawRecapPicture(app, text, LightColorScheme)
        val dark = drawRecapPicture(app, text, DarkColorScheme)
        assertEquals(RECAP_PICTURE_WIDTH to RECAP_PICTURE_HEIGHT, light.width to light.height)
        assertEquals(LightColorScheme.background.value.toLong().ushr(32).toInt(), light.getPixel(2, 2))
        assertEquals(DarkColorScheme.background.value.toLong().ushr(32).toInt(), dark.getPixel(2, 2))
        assertFalse(light.sameAs(dark))
    }

    @Test fun theShareIntentSendsOnePngWithReadPermissionForIt() {
        val uri = Uri.parse("content://${app.packageName}.fileprovider/recap_pictures/a.png")
        val intent = recapShareIntent(uri)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("image/png", intent.type)
        assertEquals(uri, intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
        assertNull(intent.getStringExtra(Intent.EXTRA_TEXT))
    }

    private val dot = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    private fun pictures() = File(app.cacheDir, RECAP_PICTURE_DIR).listFiles().orEmpty().toSet()

    @Test fun theFileIsServedByOurProvider() {
        val file = writeRecapPicture(app, dot)!!
        assertEquals(File(app.cacheDir, RECAP_PICTURE_DIR), file.parentFile)
        val uri = recapPictureUri(app, file)
        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.fileprovider", uri.authority)
    }

    @Test fun aNewShareRemovesOnlyPicturesOlderThanTenMinutes() {
        val now = System.currentTimeMillis()
        val old = writeRecapPicture(app, dot)!!.also { it.setLastModified(now - RECAP_PICTURE_KEEP_MS - 60_000) }
        val recent = writeRecapPicture(app, dot)!!.also { it.setLastModified(now - RECAP_PICTURE_KEEP_MS + 60_000) }
        val new = writeRecapPicture(app, dot, now = now)!!
        assertFalse(old.exists())
        assertEquals(setOf(recent, new), pictures())
    }

    @Test fun theFileNameIsRandomAndSaysNothingOfTheTime() {
        val names = List(3) { writeRecapPicture(app, dot)!!.name }
        assertEquals(3, names.toSet().size)
        for (name in names) assertTrue(name, name.matches(Regex("BabbleScribe-recap-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}\\.png")))
    }

    private fun repo(): TranscriptRepository {
        TranscriptRepository.resetForTest()
        return TranscriptRepository.createForTest(app, AesHistoryCipher({ javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }))
    }

    @Test fun deleteAllNotesRemovesThePicturesAndARefusedOneKeepsThem() = runBlocking {
        val repo = repo()
        writeRecapPicture(app, dot)
        assertNotNull(NoteDeletion.deleteAll(app, { StudioState(phase = StudioPhase.PROCESSING) }, repo))
        assertEquals(1, pictures().size)
        assertNull(NoteDeletion.deleteAll(app, { null }, repo))
        assertEquals(emptySet<File>(), pictures())
        TranscriptRepository.resetForTest()
    }

    @Test fun aShareStillBeingWrittenWhenTheNotesAreDeletedLeavesNoFile() = runBlocking {
        val repo = repo()
        val drawnAt = recapEpoch(app)
        repo.clear()
        assertNull(writeRecapPicture(app, dot, epoch = drawnAt))
        assertFalse(shareRecapPicture(app, dot, "Share picture", drawnAt))
        assertEquals(emptySet<File>(), pictures())
        TranscriptRepository.resetForTest()
    }

    @Test fun theStartOfTheAppRemovesOnlyPicturesOlderThanAnHour() {
        val old = writeRecapPicture(app, dot)!!
        val fresh = writeRecapPicture(app, dot)!!
        old.setLastModified(System.currentTimeMillis() - 3_700_000)
        fresh.setLastModified(System.currentTimeMillis() - 3_500_000)
        (app as BabbleFlowApplication).onCreate()
        awaitStartupStamp(app)
        assertEquals(setOf(fresh), pictures())
    }

    @Test fun aShareThatCannotStartSaysSo() = runBlocking {
        val closed = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
        }
        assertFalse(shareRecapPicture(closed, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), "Share picture"))
    }

    private fun show(c: Context, draw: (Context, RecapPictureText, androidx.compose.material3.ColorScheme) -> Bitmap = ::drawRecapPicture) {
        compose.setContent {
            BabbleFlowTheme(false) {
                Surface(color = MaterialTheme.colorScheme.background) { RecapScreen(c, c.appPrefs(), entries, false, "", now = now, zone = zone, draw = draw) }
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("recap-share").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("recap-picture").fetchSemanticsNodes().isNotEmpty() || exists("recap-share-failed") }
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test fun thePreviewIsDescribedInFullAndIsTheFileThatIsShared() {
        show(compose.activity)
        val description = compose.onNodeWithTag("recap-picture").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertEquals(recapPictureText(compose.activity, figures()).description, description)
        compose.onNodeWithTag("recap-share").performScrollTo().assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f)).performClick()
        val started = shadowOf(compose.activity.application)
        var chooser: Intent? = null
        compose.waitUntilIdling { chooser = chooser ?: started.nextStartedActivity; chooser != null }
        assertEquals(Intent.ACTION_CHOOSER, chooser!!.action)
        assertTrue(chooser!!.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val file = File(compose.activity.cacheDir, RECAP_PICTURE_DIR).listFiles()!!.single()
        val sent = BitmapFactory.decodeFile(file.path)
        val expected = drawRecapPicture(compose.activity, recapPictureText(compose.activity, figures()), LightColorScheme)
        assertTrue(sent.sameAs(expected))
        compose.onAllNodesWithTag("recap-share-failed").assertCountEquals(0)
    }

    @Test fun aFailedShareShowsAPlainMessage() {
        val activity = compose.activity
        show(object : ContextWrapper(activity) {
            override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
        })
        compose.onNodeWithTag("recap-share").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("recap-share-failed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The picture could not be shared. Try again.").assertExists()
    }

    @Test fun afterAPictureThatCouldNotBeDrawnTheButtonDrawsItAgain() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        show(compose.activity) { c, text, scheme -> if (calls.incrementAndGet() == 1) throw OutOfMemoryError("no room") else drawRecapPicture(c, text, scheme) }
        compose.onNodeWithTag("recap-share-failed").assertExists()
        compose.onNodeWithTag("recap-share").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntilIdling { exists("recap-picture") }
        compose.onAllNodesWithTag("recap-share-failed").assertCountEquals(0)
        assertEquals(2, calls.get())
    }

    @Test fun aPictureOfNotesClearedSinceTheyWereLoadedIsNeverWritten() {
        val loaded = recapEpoch(app)
        // History is cleared after the notes were read and before the picture is drawn.
        app.appPrefs().edit().putLong("history_epoch", loaded + 1).commit()
        val activity = compose.activity
        compose.setContent {
            BabbleFlowTheme(false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    RecapScreen(activity, activity.appPrefs(), entries, false, "", now = now, zone = zone, loadedEpoch = loaded)
                }
            }
        }
        compose.waitUntilIdling { exists("recap-picture") }
        compose.onNodeWithTag("recap-share").performScrollTo().performClick()
        compose.waitUntilIdling { exists("recap-share-failed") }
        assertEquals(emptySet<File>(), pictures())
        assertNull(shadowOf(activity.application).nextStartedActivity)
    }
}
