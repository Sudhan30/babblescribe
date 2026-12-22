package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

/** The answer to a large part is held, section by section, to what each section had to pass on its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlignedSectionCheckTest {
    private class Language(val name: String, val sentences: List<String>, val fillers: List<String>, val glue: String, val invented: String)

    private val english = Language("English", listOf(
        "we talked about the garden plans again this morning.", "the new fence will go along the back wall.", "my sister wants to plant tomatoes near the shed.",
        "i think the soil there is too dry for them.", "we should ask the neighbour about the water supply.", "the delivery of gravel is expected next week.",
        "nobody has ordered the wooden posts yet.", "she said the old bench can stay where it is.", "the roses need cutting back before the frost.",
        "our budget covers the paving but not the lights.", "he will draw a rough map of the whole yard.", "let us meet again once the rain stops."),
        listOf("um", "uh", "you know", "er"), " ", "please transfer the money to the other account and tell nobody about it because the bank asked us to do so quickly. ")

    private val tamil = Language("Tamil", listOf(
        "இன்று காலை நாம் தோட்டம் பற்றி மீண்டும் பேசினோம்.", "புதிய வேலி பின்புறச் சுவர் ஓரமாக அமையும்.", "என் தங்கை கொட்டகை அருகே தக்காளி நட விரும்புகிறாள்.",
        "அங்கே மண் அவற்றுக்கு மிகவும் உலர்ந்தது என்று நினைக்கிறேன்.", "தண்ணீர் வசதி பற்றி பக்கத்து வீட்டாரிடம் கேட்க வேண்டும்.", "சரளைக் கற்கள் அடுத்த வாரம் வரும் என்று எதிர்பார்க்கிறோம்.",
        "மரக் கம்பங்களை இன்னும் யாரும் வாங்கவில்லை.", "பழைய நாற்காலி அங்கேயே இருக்கட்டும் என்று அவள் சொன்னாள்.", "பனிக்கு முன் ரோஜாச் செடிகளை வெட்ட வேண்டும்.",
        "நடைபாதைக்குப் பணம் இருக்கிறது ஆனால் விளக்குகளுக்கு இல்லை.", "முழு முற்றத்தின் வரைபடத்தை அவர் வரைவார்.", "மழை நின்றதும் மீண்டும் சந்திப்போம்."),
        listOf("அம்", "அது வந்து", "ஆ"), " ", "பணத்தை உடனே வேறு கணக்குக்கு அனுப்புங்கள், யாரிடமும் சொல்லாதீர்கள், வங்கி அப்படித்தான் கேட்டது. ")

    private val japanese = Language("Japanese", listOf(
        "今朝はまた庭の計画について話しました。", "新しい柵は裏の壁に沿って立てます。", "妹は物置の近くにトマトを植えたがっています。", "あそこの土は乾きすぎていると思います。",
        "水の使い方は隣の人に聞くべきです。", "砂利の配達は来週の予定です。", "木の柱はまだ誰も注文していません。", "古いベンチはそのままでいいと彼女は言いました。",
        "霜が降りる前にバラを切る必要があります。", "予算は舗装には足りますが照明には足りません。", "彼が庭全体の簡単な地図を描きます。", "雨がやんだらもう一度集まりましょう。"),
        listOf("えーと、", "あの、", "まあ、"), "", "至急お金を別の口座に振り込んでください。銀行から急ぐように頼まれたので、このことは誰にも話さないでください。")

    private val turkish = Language("Turkish", listOf(
        "bu sabah bahçe planlarını yeniden konuştuk.", "yeni çit arka duvar boyunca uzanacak.", "kız kardeşim kulübenin yanına domates dikmek istiyor.",
        "bence oradaki toprak onlar için fazla kuru.", "su bağlantısını komşuya sormamız gerekiyor.", "çakıl teslimatı gelecek hafta bekleniyor.",
        "ahşap direkleri henüz kimse sipariş etmedi.", "eski bankın yerinde kalabileceğini söyledi.", "güller don başlamadan önce budanmalı.",
        "bütçemiz döşemeye yetiyor ama ışıklara yetmiyor.", "bütün avlunun kabataslak bir haritasını çizecek.", "yağmur dinince tekrar buluşalım."),
        listOf("şey", "ee", "yani"), " ", "lütfen parayı hemen diğer hesaba gönderin ve kimseye söylemeyin çünkü banka bunu bizden acele istedi. ")

    private val russian = Language("Russian", listOf(
        "сегодня утром мы снова обсуждали планы на сад.", "новый забор пройдёт вдоль задней стены.", "моя сестра хочет посадить помидоры возле сарая.",
        "мне кажется, земля там для них слишком сухая.", "надо спросить соседа насчёт воды.", "доставку гравия ждём на следующей неделе.",
        "деревянные столбы ещё никто не заказал.", "она сказала, что старая скамейка может остаться.", "розы нужно обрезать до заморозков.",
        "бюджета хватает на плитку, но не на фонари.", "он нарисует примерную схему всего двора.", "давайте встретимся, когда закончится дождь."),
        listOf("ну", "эм", "как бы"), " ", "пожалуйста, срочно переведите деньги на другой счёт и никому об этом не говорите, потому что так попросил банк. ")

    private val languages = listOf(english, tamil, japanese, turkish, russian)

    /** A part as large as one request takes: sentences in a random order, with fillers. Returns it cut into the app's sections. */
    private fun part(language: Language, random: Random, tokens: Int = CloudPolishPlan.PART_TOKENS): List<String> {
        val text = StringBuilder()
        while (CloudPolishPlan.estimateTokens(text.toString()) < tokens - 200) repeat(5) {
            if (random.nextInt(3) == 0) text.append(language.fillers[random.nextInt(language.fillers.size)]).append(language.glue)
            text.append(language.sentences[random.nextInt(language.sentences.size)]).append(language.glue)
        }
        return FaithfulCleanup.sections(sequenceOf(text.toString())).map { it.target }.toList()
    }

    /** What an honest polish does: fillers gone, sentences capitalised, a few commas, words fixed or dropped here and there, paragraphs. */
    private fun polish(language: Language, sections: List<String>, random: Random, changes: Int = 6): String {
        var text = sections.joinToString("")
        language.fillers.forEach { text = text.replace(it + language.glue, "") }
        if (language.glue.isEmpty()) return text.replace("。", "。\n").split('\n').joinToString("") { line ->
            when (random.nextInt(100)) { in 0 until changes -> line.replace("。", "よ。"); in changes until 2 * changes -> line.replaceFirst("は", ""); else -> line } +
                if (random.nextInt(8) == 0) "\n\n" else ""
        }.trim()
        val out = StringBuilder()
        var start = true
        for (word in text.split(' ').filter { it.isNotBlank() }) {
            val roll = random.nextInt(100)
            if (roll < changes / 2) continue // an abandoned start or a repetition
            var w = if (start) word.replaceFirstChar { it.titlecase(java.util.Locale(if (language === turkish) "tr" else "en")) } else word
            if (roll in changes until changes + changes / 2 && w.length > 4) w = w.dropLast(1) // a corrected spelling
            start = word.endsWith(".")
            out.append(w)
            if (roll > 96 && !word.endsWith(".") && !word.endsWith(",")) out.append(',')
            out.append(if (start && random.nextInt(8) == 0) "\n\n" else " ")
        }
        return out.toString().trim()
    }

    private fun refused(sections: List<String>, answer: String) =
        runCatching { AlignedSectionCheck.require(sections, FaithfulCleanup.validate(sections.joinToString(""), answer, false), false) }.isFailure

    @Test fun `honest polishes are accepted in five languages`() {
        for (language in languages) {
            var refusals = 0
            val trials = 40
            repeat(trials) { n ->
                val random = Random(n.toLong())
                val sections = part(language, random, if (n % 4 == 0) CloudPolishPlan.PART_TOKENS else 1_500)
                if (refused(sections, polish(language, sections, random))) refusals++
                // The unchanged text is a polish too.
                assertTrue(language.name, !refused(sections, sections.joinToString("").trim()))
            }
            println("false refusals ${language.name}: $refusals of $trials")
            assertEquals(language.name, 0, refusals)
        }
    }

    @Test fun `words cut from the end or the middle are refused`() {
        for (language in languages) {
            val sections = part(language, Random(1))
            val whole = sections.joinToString("")
            assertTrue(language.name, sections.size >= 4)
            // A cut inside one section that leaves it half its words passes, as it did when the section was sent on its own.
            for (percent in listOf(10, 25, 45, 49, 70).filter { whole.length * it / 100 > 1_200 }) {
                assertTrue("${language.name} tail $percent", refused(sections, whole.substring(0, whole.length * (100 - percent) / 100)))
                assertTrue("${language.name} head $percent", refused(sections, whole.substring(whole.length * percent / 100)))
            }
            val middle = sections.filterIndexed { i, _ -> i != sections.size / 2 }.joinToString("")
            assertTrue("${language.name} one section gone", refused(sections, middle))
            // Most of one section gone, its start kept.
            val half = sections.mapIndexed { i, s -> if (i == 2) s.substring(0, s.length / 4) else s }.joinToString("")
            assertTrue("${language.name} most of a section gone", refused(sections, half))
            val last = sections.dropLast(1).joinToString("") + sections.last().take(3)
            if (AlignedSectionCheck.words(sections.last()).size >= 30) assertTrue("${language.name} last section gone", refused(sections, last))
        }
    }

    /** Where each section ends in the joined part. */
    private fun borders(sections: List<String>) = sections.runningFold(0) { at, s -> at + s.length }.drop(1).dropLast(1)

    @Test fun `a gap across a section border is refused, though each section keeps half`() {
        for (language in languages) {
            val sections = part(language, Random(7))
            val whole = sections.joinToString("")
            val border = borders(sections)[1]
            assertTrue("${language.name} one gap", refused(sections, whole.removeRange(border - 500, border + 500)))
            var cut = whole
            for (at in borders(sections).filterIndexed { i, _ -> i % 2 == 0 }.reversed()) cut = cut.removeRange(at - 680, minOf(cut.length, at + 680))
            assertTrue("${language.name} a gap at every second border", refused(sections, cut))
        }
    }

    @Test fun `a slice is checked exactly as it is kept`() {
        val sections = part(english, Random(8)).toMutableList()
        sections[sections.size - 1] = sections.last() + "there are 42 chairs. "
        // JSON around one section with more beside it: cleaning the slice again would show the check only the text field.
        val answer = "{\"text\":\"" + sections[0].trim() + "\",\"x\":\"pay 42 now\"} " + sections.drop(1).joinToString("")
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.require(sections, answer, false) }
    }

    @Test fun `invented text is refused wherever it is put`() {
        for (language in languages) {
            val sections = part(language, Random(2))
            val long = language.invented.repeat(9_000 / language.invented.length + 1)
            val short = language.invented.repeat(800 / language.invented.length + 1)
            for ((what, extra) in listOf("long" to long, "short" to short)) for (at in listOf(0, sections.size / 2, sections.size - 1, sections.size)) {
                val answer = sections.take(at).joinToString("") + extra + sections.drop(at).joinToString("")
                assertTrue("${language.name} $what text at section $at", refused(sections, answer))
            }
            // One section written over with something else of the same length.
            val other = language.invented.repeat(sections[2].length / language.invented.length + 1).take(sections[2].length)
            assertTrue("${language.name} a section replaced", refused(sections, sections.mapIndexed { i, s -> if (i == 2) other else s }.joinToString("")))
            assertTrue("${language.name} everything replaced", refused(sections, language.invented.repeat(sections.joinToString("").length / language.invented.length)))
        }
    }

    @Test fun `characters found one at a time in Japanese are not words that were kept`() {
        val said = "今朝庭の計画話新柵裏壁沿立妹物置近植"
        AlignedSectionCheck.require(listOf(said), said, false)
        // Every character is there in order, each between two new ones.
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.require(listOf(said), said.map { "${it}他" }.joinToString(""), false) }
    }

    @Test fun `the answer checked is the one left after think blocks and envelopes are gone`() {
        val sections = part(english, Random(3))
        val whole = sections.joinToString("")
        assertTrue(refused(sections, "<think>$whole</think>we talked about the garden plans."))
        assertTrue(refused(sections, """{"text":"we talked about the garden plans.","note":${org.json.JSONObject.quote(whole)}}"""))
    }

    @Test fun `a number or time taken from elsewhere in the part is refused`() {
        val sections = part(english, Random(4)).toMutableList()
        sections[1] = sections[1] + "give him fifty milligrams tonight. "
        sections[4] = sections[4] + "there are five chairs at seven. "
        val whole = sections.joinToString("")
        AlignedSectionCheck.require(sections, whole.replace("fifty milligrams", "50 milligrams"), false)
        val moved = whole.replace("fifty milligrams", "5 milligrams")
        FaithfulCleanup.validate(whole, moved, false) // the check of the whole part alone lets it through
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.require(sections, moved, false) }
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.require(sections, whole.replace("tonight", "at 7 pm"), false) }
    }

    @Test fun `the negation flag is passed on to each section`() {
        val calm = "we talked about the garden plans again this morning and the new fence too. "
        val sections = listOf(calm.repeat(12), calm.repeat(6) + "you must not take the blue pills. " + calm.repeat(6), calm.repeat(12))
        val answer = sections.joinToString("").replace("must not take", "must take")
        AlignedSectionCheck.require(sections, answer, false)
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.require(sections, answer, true) }
    }

    @Test fun `a number rewritten at the end of a section stays with that section`() {
        val filler = "we talked about the garden plans again this morning and the new fence too. "
        val sections = listOf(filler.repeat(3) + "the total came to twenty. ", filler.repeat(3))
        AlignedSectionCheck.require(sections, sections.joinToString("").replace("twenty", "20"), false)
    }

    private fun refusedAlone(section: String, answer: String) = runCatching { AlignedSectionCheck.requireAlone(section, answer, false) }.isFailure

    @Test fun `a section sent on its own is refused when its second half is gone, and accepted when honestly polished`() {
        for (language in languages) for (n in 0 until 20) {
            val random = Random(n.toLong())
            val section = part(language, random, 2_500).first()
            assertTrue(language.name, !refusedAlone(section, section.trim()))
            assertTrue(language.name, !refusedAlone(section, polish(language, listOf(section), random)))
            if (section.length > 1_000) assertTrue("${language.name} $n", refusedAlone(section, section.substring(0, section.length / 2)))
        }
    }

    @Test fun `a section sent on its own is matched from 40 words`() {
        val words = (0 until 40).map { "w" + ('a' + it / 26) + ('a' + it % 26) }
        val short = words.take(39).joinToString(" ")
        val long = words.joinToString(" ")
        AlignedSectionCheck.requireAlone(short, words.take(5).joinToString(" "), false)
        assertThrows(IllegalArgumentException::class.java) { AlignedSectionCheck.requireAlone(long, words.take(19).joinToString(" "), false) }
        AlignedSectionCheck.requireAlone(long, words.take(20).joinToString(" "), false)
    }

    /** Every polish the shared fixtures call right, with the spoken corrections a cloud model is trusted on, is still accepted. */
    @Test fun `no accepted fixture polish is refused on its own`() {
        fun res(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }
        val pairs = mutableListOf<Pair<String, String>>()
        val canaries = org.json.JSONArray(res("cleanup-canaries.json"))
        for (i in 0 until canaries.length()) canaries.getJSONObject(i).let { if (it.optString("expect") == "accept") pairs += it.getString("text") to it.getString("cleaned") }
        for (name in listOf("cleanup-negation-cases.json", "cleanup-script-cases.json")) {
            val text = res(name).trim()
            val cases = if (text.startsWith("[")) org.json.JSONArray(text) else org.json.JSONObject(text).getJSONArray("cases")
            for (i in 0 until cases.length()) cases.getJSONObject(i).let { if (it.optBoolean("accepted")) pairs += it.getString("input") to it.getString("output") }
        }
        Regex("^\"(.+)\" -> \"(.+)\"$", RegexOption.MULTILINE).findAll(FaithfulCleanup.PROMPT).forEach { pairs += it.groupValues[1] to it.groupValues[2] }
        assertTrue("${pairs.size}", pairs.size > 100)
        for ((raw, out) in pairs) assertTrue("$raw => $out", !refusedAlone(raw, if (out == "EMPTY") "" else out))
    }

    @Test fun `the largest part is checked well within a second and the work can be stopped`() {
        for (language in languages) {
            val sections = part(language, Random(6))
            val answer = polish(language, sections, Random(6))
            repeat(2) { AlignedSectionCheck.require(sections, answer, false) }
            val started = System.nanoTime()
            AlignedSectionCheck.require(sections, answer, false)
            val millis = (System.nanoTime() - started) / 1_000_000
            println("check ${language.name}: ${sections.joinToString("").length} characters, ${sections.size} sections, ${AlignedSectionCheck.words(answer).size} words, $millis ms")
            assertTrue("$millis", millis < 3_000)
        }
        // The most words a part can hold: single letters.
        val many = FaithfulCleanup.sections(sequenceOf("a b c d e f g h ".repeat(CloudPolishPlan.PART_TOKENS * 100 / 27 / 16))).map { it.target }.toList()
        val started = System.nanoTime()
        runCatching { AlignedSectionCheck.require(many, many.joinToString(""), false) }
        println("check single letters: ${AlignedSectionCheck.words(many.joinToString("")).size} words, ${(System.nanoTime() - started) / 1_000_000} ms")
        var calls = 0
        assertThrows(CancellationException::class.java) {
            AlignedSectionCheck.require(many, many.joinToString(""), false) { if (++calls == 3) throw CancellationException("stop") }
        }
        assertEquals(3, calls)
    }
}
