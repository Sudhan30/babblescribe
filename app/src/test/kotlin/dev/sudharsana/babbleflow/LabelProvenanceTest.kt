package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId

/** The line under Themes and tone that says how many notes were read and where. It is built from resources, so it reads in the phone's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LabelProvenanceTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val utc = ZoneId.of("UTC")
    private fun labels(route: String, n: Int, host: String = "") =
        (1..n).map { NoteLabel("$route$host$it", "0".repeat(64), route = route, host = host, labelledAt = 1_761_600_000_000L) }

    @Test fun `in English the line names the route and counts as it always did`() {
        assertEquals("Read 3 of 5 notes · 3 on your server · Oct 27", labelProvenance(c, labels("server", 3), 5, utc))
        assertEquals("Read 1 of 1 note · 1 on this phone · Oct 27", labelProvenance(c, labels("phone", 1), 1, utc))
        assertEquals("", labelProvenance(c, emptyList(), 5, utc))
    }

    @Test fun `routes are listed most notes first and a cloud connection is named by its host`() {
        val mixed = labels("server", 1) + labels("phone", 2) + labels("cloud", 4, host = "api.example.com")
        assertEquals("Read 7 of 9 notes · 4 with api.example.com, 2 on this phone, 1 on your server · Oct 27", labelProvenance(c, mixed, 9, utc))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the whole line is in the phone's language and the numbers survive`() {
        val line = labelProvenance(c, labels("server", 3) + labels("phone", 2), 5, utc)
        assertTrue(line, line.any { it.code > 0x2FF })
        assertFalse(line, line.contains("Read") || line.contains("notes") || line.contains("on your server") || line.contains("on this phone"))
        assertEquals(c.getString(R.string.themes_provenance_server, 3), "サーバー 3 件")
        assertTrue(line, line.contains("5 件中 5 件のノートを読み取り") && line.contains("サーバー 3 件、このスマートフォン 2 件"))
        assertTrue(line, labelProvenance(c, labels("cloud", 2, host = "api.example.com"), 4, utc).contains("api.example.com 2 件"))
        // The day and month are in the order and with the marks of the phone's language, not "27 10月".
        assertTrue(line, line.endsWith("10月27日"))
    }

    @Test @Config(qualifiers = "zh-rCN") fun `in Chinese the date is month then day with its marks`() {
        val line = labelProvenance(c, labels("server", 3), 5, utc)
        assertTrue(line, line.endsWith("10月27日"))
    }

    @Test @Config(qualifiers = "ru") fun `in Russian the date keeps the day first`() {
        val line = labelProvenance(c, labels("server", 3), 5, utc)
        assertTrue(line, line.endsWith("27 окт."))
    }

    @Test @Config(qualifiers = "ru") fun `in Russian the count takes the right plural`() {
        val one = labelProvenance(c, labels("server", 1), 1, utc)
        val few = labelProvenance(c, labels("server", 1), 2, utc)
        val many = labelProvenance(c, labels("server", 1), 5, utc)
        assertTrue(one, one.contains("из 1 заметки"))
        assertTrue(few, few.contains("из 2 заметок"))
        assertTrue(many, many.contains("из 5 заметок"))
    }
}
