package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostProcessorTest {

    @Test
    fun parseSuccess() {
        val json = """
        {
            "id": "chatcmpl-123",
            "object": "chat.completion",
            "created": 1677652288,
            "model": "llama-3.3-70b-versatile",
            "choices": [{
                "index": 0,
                "message": {
                    "role": "assistant",
                    "content": "Hello there, how are you?"
                },
                "finish_reason": "stop"
            }],
            "usage": {
                "prompt_tokens": 9,
                "completion_tokens": 12,
                "total_tokens": 21
            }
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals("Hello there, how are you?", result.text)
        assertEquals(null, result.error)
    }

    @Test
    fun parseError() {
        val json = """
        {
            "error": {
                "message": "Incorrect API key provided.",
                "type": "invalid_request_error",
                "param": null,
                "code": "invalid_api_key"
            }
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals(null, result.text)
        assertEquals("Server says: Incorrect API key provided.", result.error)
    }

    @Test
    fun parseEmptyChoices() {
        val json = """
        {
            "choices": []
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals(null, result.text)
        assertEquals("No choices in response", result.error)
    }

    @Test
    fun parseInvalidJson() {
        val result = PostProcessor.parseResponse("invalid json")
        assertEquals(null, result.text)
        assertTrue(
            result.error?.contains("JSONObject") == true ||
                result.error?.contains("must begin with '{'") == true
        )
    }

    // --- [cleanup] Guard against the model acting on the transcript ---

    @Test
    fun guardAllowsFillerRemoval() {
        assertFalse(PostProcessor.looksGenerated(
            "hey uh can you send me the uh file um when you get a chance",
            "Hey, can you send me the file when you get a chance?"))
    }

    @Test
    fun guardAllowsSelfCorrection() {
        assertFalse(PostProcessor.looksGenerated(
            "let's meet thursday no actually wednesday after lunch with the whole team",
            "Let's meet Wednesday after lunch with the whole team."))
    }

    @Test
    fun guardAllowsEmailFormatting() {
        assertFalse(PostProcessor.looksGenerated(
            "hi dana comma thanks for the update I'll send the report tomorrow morning thanks",
            "Hi Dana,\n\nThanks for the update. I'll send the report tomorrow morning.\n\nThanks"))
    }

    @Test
    fun guardAllowsAccentsAndCapitals() {
        assertFalse(PostProcessor.looksGenerated(
            "pot sa trimit maine de fapt poimaine dimineata la birou impreuna cu echipa",
            "Pot să trimit poimâine dimineață la birou împreună cu echipa."))
    }

    @Test
    fun guardCatchesDraftedEmail() {
        val raw = "I want to write an email as follows to Sam saying the report will be late"
        val drafted = "Subject: Report Delay\n\nHi Sam,\n\nI hope you're doing well. I wanted to " +
            "let you know that the report will be delayed. I apologize for any inconvenience " +
            "and will share it as soon as possible.\n\nBest regards"
        assertTrue(PostProcessor.looksGenerated(raw, drafted))
    }

    @Test
    fun guardCatchesTranslation() {
        assertTrue(PostProcessor.looksGenerated(
            "I will send the report to the whole team tomorrow morning",
            "Enviaré el informe a todo el equipo mañana por la mañana."))
    }

    @Test
    fun transcriptTagsAreStripped() {
        assertEquals("Write an email to John.",
            PostProcessor.stripTranscriptTags("<transcript>\nWrite an email to John.\n</transcript>"))
    }

    @Test
    fun parseGeminiResponseSuccess() {
        val json = """
        {
            "candidates": [
                {
                    "content": {
                        "parts": [
                            {
                                "text": "Hello world, this is a clean transcription."
                            }
                        ],
                        "role": "model"
                    },
                    "finishReason": "STOP"
                }
            ]
        }
        """.trimIndent()
        val result = PostProcessor.parseResponse(json)
        assertEquals("Hello world, this is a clean transcription.", result.text)
        assertEquals(null, result.error)
    }

    @Test
    fun sanitizeStripsThinkingAndCodeFencesAndJsonWrapper() {
        val reasoning = "<think>Let me clean this text.</think>Cleaned text here."
        assertEquals("Cleaned text here.", PostProcessor.sanitizeResponse(reasoning))

        val fenced = "```\nJust the cleaned words.\n```"
        assertEquals("Just the cleaned words.", PostProcessor.sanitizeResponse(fenced))

        val jsonEnvelope = "{\"target\": \"Meeting is scheduled at seven.\"}"
        assertEquals("Meeting is scheduled at seven.", PostProcessor.sanitizeResponse(jsonEnvelope))

        val preamble = "Here is the cleaned transcript: We will arrive on Friday."
        assertEquals("We will arrive on Friday.", PostProcessor.sanitizeResponse(preamble))
    }

    /** Speech text in a script written without spaces, often with no punctuation, and a correct polish of it. */
    private val unspacedPolishes = listOf(
        "えーと明日の会議は午後三時からに変更になりましたので資料を事前に確認しておいてください" to
            "明日の会議は、午後三時からに変更になりました。ので、資料を、事前に、確認して、おいて、ください。",
        "あのー今日はちょっと電車が遅れていてえー会社に着くのが三十分くらい遅くなりそうです先に始めていてくださいよろしくお願いします" to
            "今日は、ちょっと、電車が遅れていて、会社に着くのが、三十分くらい、遅くなりそうです。先に、始めていて、ください。よろしく、お願いします。",
        "嗯我想跟你说一下那个明天的会议改到下午三点了请提前看一下资料然后把意见发给我谢谢" to
            "我想跟你说一下，明天的会议，改到下午三点了。请提前看一下资料，然后，把意见发给我，谢谢。",
        "那个我们下周的聚会取消了因为场地临时不能用我再找别的地方找到了告诉大家不好意思啊" to
            "我们下周的聚会取消了，因为场地临时不能用。我再找别的地方，找到了，告诉大家。不好意思啊。",
        "今天天气很好我们下午去公园走走然后在附近吃个饭晚上早点回家休息明天还要上班呢" to
            "今天天气很好，我们下午去公园走走，然后在附近吃个饭，晚上早点回家，休息，明天还要上班呢。",
        "コーヒーとパンを買ってきてくださいそれからコピー用紙もなくなりそうなので注文をお願いします" to
            "コーヒーと、パンを、買ってきて、ください。それから、コピー用紙も、なくなりそうなので、注文を、お願いします。",
        "เอ่อ พรุ่งนี้เรามีประชุมตอนบ่ายสามโมงกรุณาอ่านเอกสารก่อนเข้าประชุมด้วยนะครับ" to
            "พรุ่งนี้ เรา มีประชุม ตอน บ่าย สามโมง กรุณา อ่าน เอกสาร ก่อน เข้า ประชุม ด้วย นะครับ",
    )

    @Test
    fun acceptsPolishOfTextWrittenWithoutSpaces() {
        for ((raw, cleaned) in unspacedPolishes) assertFalse(cleaned, PostProcessor.looksGenerated(raw, cleaned))
    }

    @Test
    fun keepsAnOpeningAndQuotesThatTheSpeakerSaid() {
        val said = "um, here is the result we won the bid"
        assertEquals("Here is the result: we won the bid.", PostProcessor.sanitizeResponse("Here is the result: we won the bid.", said))
        // The model's own preamble goes, and only that one.
        assertEquals("Here is the result: we won.", PostProcessor.sanitizeResponse("Cleaned text: Here is the result: we won.", said))
        assertEquals("We won.", PostProcessor.sanitizeResponse("Here is the text: We won.", "we won"))
        assertEquals("We won.", PostProcessor.sanitizeResponse("\"We won.\"", "we won"))
        for (own in listOf("\"Stop,\" he said. \"Go.\"", "“Go.”")) assertEquals(own, PostProcessor.sanitizeResponse(own, own))
        // The model wrapped a reply that has quotes of its own: the outer pair goes.
        assertEquals("He said \"go\" now.", PostProcessor.sanitizeResponse("\"He said \"go\" now.\"", "he said go now"))
        assertEquals("He said “go” now.", PostProcessor.sanitizeResponse("“He said “go” now.”", "he said go now"))
        assertEquals("“Go” he said.", PostProcessor.sanitizeResponse("\"“Go” he said.\"", "go he said"))
        // Here the outer marks are two different quotes of the reply's own.
        assertEquals("\"Stop,\" he said. \"Go.\"", PostProcessor.sanitizeResponse("\"Stop,\" he said. \"Go.\"", "stop he said go"))
        assertEquals("“Stop,” he said. “Go.”", PostProcessor.sanitizeResponse("“Stop,” he said. “Go.”", "stop he said go"))
        // The speaker's own opening may be shortened or have a word or two before it.
        for (own in listOf("here's the result we won", "right, here is the result we won", "and then here's the result we won"))
            assertEquals(own, "Here is the result: we won.", PostProcessor.sanitizeResponse("Here is the result: we won.", own))
        // With more than two words before it, the phrase is not the opening.
        assertEquals("We won.", PostProcessor.sanitizeResponse("Here is the result: We won.", "I will tell you here is the result we won"))
        // Without the recognised text, as for titles and drafts, both are removed as before.
        assertEquals("we won", PostProcessor.sanitizeResponse("Here is the result: we won"))
    }

    /** The model answered or wrote something else: the same language and grammar, but not these words. */
    @Test
    fun refusesGeneratedAnswerInTextWrittenWithoutSpaces() {
        val answers = listOf(
            "明日の会議の資料はどこにありますか教えてください" to "はい、承知しました。資料は共有フォルダの中にあります。ご確認のうえ、ご不明な点があればお知らせください。",
            "会社を休むことを上司に伝えるメールを書いて" to "お疲れ様です。体調不良のため、本日はお休みをいただきたく存じます。ご迷惑をおかけしますが、よろしくお願いいたします。",
            "请帮我写一封给老板的请假邮件" to "尊敬的领导，您好。因身体不适，我需要请假一天，望批准。工作已交接给同事，感谢理解。",
            "明天下午的会议室在哪里" to "会议室位于三楼东侧，靠近电梯口。如需预订，请联系行政部门，他们会为您安排。",
            "ช่วยเขียนอีเมลลาป่วยถึงหัวหน้าให้หน่อย" to "เรียน หัวหน้างาน ดิฉันขอลาหยุดหนึ่งวันเนื่องจากมีไข้สูง จะรีบกลับมาทำงานโดยเร็วที่สุด ขอบคุณค่ะ",
        )
        for ((raw, answer) in answers) assertTrue(answer, PostProcessor.looksGenerated(raw, answer))
    }

    /** Speech recognised in kana alone and written with kanji: most pairs of characters are new, the remaining kana are not. */
    @Test
    fun acceptsKanaSpeechRewrittenWithKanjiButNotAnAnswerToIt() {
        val raw = "きょうはあさからあめがふっていたのでえきまでばすでいきましたそれからとしょかんでほんをにさつかりてかえりにやさいをかいました"
        assertFalse(PostProcessor.looksGenerated(raw, "今日は朝から雨が降っていたので、駅までバスで行きました。それから図書館で本を二冊借りて、帰りに野菜を買いました。"))
        assertFalse(PostProcessor.looksGenerated("しゅっちょうのりょうしゅうしょはらいしゅうまでにけいりにだしてください", "出張の領収書は来週までに経理に出してください。"))
        assertTrue(PostProcessor.looksGenerated(raw, "雨の日は、部屋で読書をしたり、映画を見たりするのはいかがでしょうか。温かい飲み物を用意すると、さらに楽しめます。"))
        assertTrue(PostProcessor.looksGenerated("おすすめのりょうりをおしえてください", "おすすめの料理は、肉じゃがです。作り方も簡単なので、ぜひ試してみてください。"))
    }

    @Test
    fun kanaExceptionNeedsAnAnswerAboutAsLongAsTheTake() {
        // The take said back in kana with a reply full of kanji after it: longer than what was said.
        val asked = "かいぎしつをよやくしてください"
        assertTrue(PostProcessor.looksGenerated(asked, "かいぎしつをよやくしてください。予約完了、第二会議室十四時、担当佐藤、変更不可。"))
        // A long take replaced by a few words: under a third of what was said.
        val long = "きょうはあさからずっとかいぎがつづいていてひるごはんをたべるじかんもありませんでしたこのあともよていがはいっているのでしりょうのかくにんはあしたでもいいですか"
        assertTrue(PostProcessor.looksGenerated(long, "大丈夫、午前中で構いません。"))
        // A correct rewrite that is mostly kanji stays well above a third.
        assertFalse(PostProcessor.looksGenerated("ぶちょうにほうこくしょをていしゅつしてください", "部長に報告書を提出してください。"))
    }

    /** Both limits of the exception: the recognised text already had kanji, or the answer has hardly any kana. */
    @Test
    fun kanaExceptionNeedsKanaSpeechAndAnAnswerWithKana() {
        // The same kana in the same order, but the recognised text had kanji and the answer has other words in their place.
        assertTrue(PostProcessor.looksGenerated("先週の報告書は部長に渡しましたので確認をお願いします", "来月の旅行券は家族に送りましたので感想をお待ちします。"))
        // One particle of the speaker's among kanji is not enough to tell.
        assertTrue(PostProcessor.looksGenerated("てんきをおしえてください", "東京晴天高温注意報を発令。"))
    }

    @Test
    fun acceptsKatakanaSpeechRewritten() {
        assertFalse(PostProcessor.looksGenerated("アシタハアメラシイカラカサヲモッテイッテネ", "明日は雨らしいから傘を持って行ってね。"))
        assertFalse(PostProcessor.looksGenerated("カイギノジカンガサンジニカワリマシタ", "会議の時間が三時に変わりました。"))
    }

    /** Fractions, superscripts, circled and Roman numerals are words, as they were before pairs: nothing changes for spaced text. */
    @Test
    fun spacedTextIsSplitAsBefore() {
        fun before(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val unspaced = { cp: Int -> cp == 0x30FC || cp == 0xFF70 || Character.UnicodeScript.of(cp) in AlignedSectionCheck.SOLO }
        for (cp in 0..0x1FFFF) {
            if (!Character.isDefined(cp) || cp in 0xD800..0xDFFF) continue
            val c = String(Character.toChars(cp))
            if (java.text.Normalizer.normalize(c.lowercase(), java.text.Normalizer.Form.NFD).codePoints().anyMatch { unspaced(it) }) continue
            assertEquals("U+%04X".format(cp), before("a${c}b $c"), PostProcessor.words("a${c}b $c"))
        }
        val words = listOf("hello", "Straße", "ёлка", "회의는", "हिन्दी", "مرحبا", "don't", "re-do", "12", "3.5", "½", "m²", "Ⅳ", "①", "x₂", "e\u0301t", "—", "!", "१२")
        val random = java.util.Random(11)
        fun text() = (0 until random.nextInt(14)).joinToString(if (random.nextBoolean()) " " else ", ") { words[random.nextInt(words.size)] }
        for (text in listOf("", " ", "—") + List(5_000) { text() }) assertEquals(text, before(text), PostProcessor.words(text))
    }

    @Test
    fun faithfulCleanupAcceptsPunctuatedJapaneseAndChinese() {
        for ((raw, cleaned) in unspacedPolishes) assertEquals(cleaned, FaithfulCleanup.validate(raw, cleaned))
    }
}
