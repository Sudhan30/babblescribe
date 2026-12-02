package dev.sudharsana.babbleflow

/**
 * Day words: a note that says "tomorrow" or "Friday" must come back saying the same day, in whatever language it is written. The same tables
 * as the server's `polished_days.py` (the vectors in `polished-in-cases.json` run on both sides). Each covered language maps its day words to a
 * canonical id (TODAY, TOMORROW, YESTERDAY, DAY_AFTER, DAY_BEFORE, MON to SUN). An item can be ambiguous ("A|B": Hindi "kal" is yesterday or
 * tomorrow) and then any of its ids is compatible. Repeated mentions collapse. Covered: en, es, fr, de, pt, it, ru, nl, hi, ta, zh, ja, ko, ar;
 * the other allowlist languages are not checked for days.
 */
object PolishedDays {
    /** [substr]: match pieces of the text (scripts without spaces, and Tamil and Korean where the word is inside the verb); else whole words and phrases. */
    private class Table(
        val substr:Boolean,val words:Map<String,String>,val notAfter:Map<String,List<String>>,val notBefore:Map<String,List<String>>,
        val lowerOnly:List<String>,val noteSkip:List<String>,val nameLike:List<String>,val clitic:String,
        val requireBefore:Map<String,List<String>>,val pieceNotAfter:Map<String,List<String>>,
    ) {
        val max=if(substr)1 else words.keys.maxOf {it.split(" ").size}
        val first=words.keys.map {it.split(" ")[0]}.toSet()
        /** A week word (周 or 週) is not one after 每, 一, 两, 几 ("every week", "one week") and not before 次 ("once a week"). */
        private fun piece(w:String)=if(w.startsWith("周") || w.startsWith("週"))"(?<![每一两几兩幾])"+Regex.escape(w)+"(?!次)"
            // Tamil "that day" (from நாள்) is not tomorrow: a word is not read right after the listed words.
            else pieceNotAfter[w].orEmpty().joinToString("") {"(?<!"+Regex.escape(it)+" )"}+Regex.escape(w)
        val regex=if(substr)Regex(words.keys.sortedWith(compareBy({-it.length},{it})).joinToString("|") {piece(it)}) else null
    }
    private val TABLES:Map<String,Table> = mapOf(
        "en" to Table(false,mapOf(
            "today" to "TODAY",
            "tonight" to "TODAY",
            "this morning" to "TODAY",
            "this evening" to "TODAY",
            "this afternoon" to "TODAY",
            "this night" to "TODAY",
            "last night" to "YESTERDAY",
            "tomorrow" to "TOMORROW",
            "yesterday" to "YESTERDAY",
            "day after tomorrow" to "DAY_AFTER",
            "day before yesterday" to "DAY_BEFORE",
            "monday" to "MON",
            "mondays" to "MON",
            "tuesday" to "TUE",
            "tuesdays" to "TUE",
            "wednesday" to "WED",
            "wednesdays" to "WED",
            "thursday" to "THU",
            "thursdays" to "THU",
            "friday" to "FRI",
            "fridays" to "FRI",
            "saturday" to "SAT",
            "saturdays" to "SAT",
            "sunday" to "SUN",
            "sundays" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "es" to Table(false,mapOf(
            "hoy" to "TODAY",
            "esta mañana" to "TODAY",
            "esta tarde" to "TODAY",
            "esta noche" to "TODAY",
            "mañana" to "TOMORROW",
            "ayer" to "YESTERDAY",
            "pasado mañana" to "DAY_AFTER",
            "anteayer" to "DAY_BEFORE",
            "antes de ayer" to "DAY_BEFORE",
            "lunes" to "MON",
            "martes" to "TUE",
            "miércoles" to "WED",
            "miercoles" to "WED",
            "jueves" to "THU",
            "viernes" to "FRI",
            "sábado" to "SAT",
            "sabado" to "SAT",
            "domingo" to "SUN"),
            mapOf("mañana" to listOf("la","esta","una","cada","toda","mi","tu","su","esa","aquella","otra")),emptyMap(),emptyList(),emptyList(),listOf("domingo"),"",emptyMap(),emptyMap()),
        "fr" to Table(false,mapOf(
            "aujourd hui" to "TODAY",
            "ce soir" to "TODAY",
            "ce matin" to "TODAY",
            "cet après midi" to "TODAY",
            "demain" to "TOMORROW",
            "hier" to "YESTERDAY",
            "après demain" to "DAY_AFTER",
            "avant hier" to "DAY_BEFORE",
            "lundi" to "MON",
            "mardi" to "TUE",
            "mercredi" to "WED",
            "jeudi" to "THU",
            "vendredi" to "FRI",
            "samedi" to "SAT",
            "dimanche" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),listOf("hier"),emptyList(),"",emptyMap(),emptyMap()),
        "de" to Table(false,mapOf(
            "heute" to "TODAY",
            "heute abend" to "TODAY",
            "heute morgen" to "TODAY",
            "heute nacht" to "TODAY",
            "morgen" to "TOMORROW",
            "morgen früh" to "TOMORROW",
            "gestern" to "YESTERDAY",
            "gestern abend" to "YESTERDAY",
            "gestern morgen" to "YESTERDAY",
            "übermorgen" to "DAY_AFTER",
            "vorgestern" to "DAY_BEFORE",
            "montag" to "MON",
            "dienstag" to "TUE",
            "mittwoch" to "WED",
            "donnerstag" to "THU",
            "freitag" to "FRI",
            "samstag" to "SAT",
            "sonnabend" to "SAT",
            "sonntag" to "SUN"),
            emptyMap(),emptyMap(),listOf("morgen","morgen früh"),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "pt" to Table(false,mapOf(
            "hoje" to "TODAY",
            "esta manhã" to "TODAY",
            "esta tarde" to "TODAY",
            "esta noite" to "TODAY",
            "hoje à noite" to "TODAY",
            "amanhã" to "TOMORROW",
            "amanha" to "TOMORROW",
            "ontem" to "YESTERDAY",
            "depois de amanhã" to "DAY_AFTER",
            "depois de amanha" to "DAY_AFTER",
            "anteontem" to "DAY_BEFORE",
            "antes de ontem" to "DAY_BEFORE",
            "segunda feira" to "MON",
            "terça feira" to "TUE",
            "terca feira" to "TUE",
            "quarta feira" to "WED",
            "quinta feira" to "THU",
            "sexta feira" to "FRI",
            "sábado" to "SAT",
            "sabado" to "SAT",
            "domingo" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),listOf("domingo"),"",emptyMap(),emptyMap()),
        "it" to Table(false,mapOf(
            "oggi" to "TODAY",
            "stasera" to "TODAY",
            "stanotte" to "TODAY",
            "stamattina" to "TODAY",
            "stamani" to "TODAY",
            "domani" to "TOMORROW",
            "ieri" to "YESTERDAY",
            "dopodomani" to "DAY_AFTER",
            "altro ieri" to "DAY_BEFORE",
            "lunedì" to "MON",
            "lunedi" to "MON",
            "martedì" to "TUE",
            "martedi" to "TUE",
            "mercoledì" to "WED",
            "mercoledi" to "WED",
            "giovedì" to "THU",
            "giovedi" to "THU",
            "venerdì" to "FRI",
            "venerdi" to "FRI",
            "sabato" to "SAT",
            "domenica" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ru" to Table(false,mapOf(
            "сегодня" to "TODAY",
            "завтра" to "TOMORROW",
            "вчера" to "YESTERDAY",
            "послезавтра" to "DAY_AFTER",
            "позавчера" to "DAY_BEFORE",
            "понедельник" to "MON",
            "понедельника" to "MON",
            "понедельнику" to "MON",
            "вторник" to "TUE",
            "вторника" to "TUE",
            "вторнику" to "TUE",
            "среда" to "WED",
            "среду" to "WED",
            "среды" to "WED",
            "среде" to "WED",
            "четверг" to "THU",
            "четверга" to "THU",
            "четвергу" to "THU",
            "пятница" to "FRI",
            "пятницу" to "FRI",
            "пятницы" to "FRI",
            "пятнице" to "FRI",
            "суббота" to "SAT",
            "субботу" to "SAT",
            "субботы" to "SAT",
            "субботе" to "SAT",
            "воскресенье" to "SUN",
            "воскресенья" to "SUN",
            "воскресенью" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),listOf("среда"),emptyList(),"",emptyMap(),emptyMap()),
        "nl" to Table(false,mapOf(
            "vandaag" to "TODAY",
            "vanavond" to "TODAY",
            "vannacht" to "TODAY",
            "vanochtend" to "TODAY",
            "vanmorgen" to "TODAY",
            "vanmiddag" to "TODAY",
            "morgen" to "TOMORROW",
            "gisteren" to "YESTERDAY",
            "overmorgen" to "DAY_AFTER",
            "eergisteren" to "DAY_BEFORE",
            "maandag" to "MON",
            "dinsdag" to "TUE",
            "woensdag" to "WED",
            "donderdag" to "THU",
            "vrijdag" to "FRI",
            "zaterdag" to "SAT",
            "zondag" to "SUN"),
            mapOf("morgen" to listOf("de","deze","elke","die")),emptyMap(),listOf("morgen"),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "hi" to Table(false,mapOf(
            "आज" to "TODAY",
            "कल" to "TOMORROW|YESTERDAY",
            "परसों" to "DAY_AFTER|DAY_BEFORE",
            "सोमवार" to "MON",
            "मंगलवार" to "TUE",
            "बुधवार" to "WED",
            "गुरुवार" to "THU",
            "बृहस्पतिवार" to "THU",
            "शुक्रवार" to "FRI",
            "शनिवार" to "SAT",
            "रविवार" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ar" to Table(false,mapOf(
            "اليوم" to "TODAY",
            "الليلة" to "TODAY",
            "غدا" to "TOMORROW",
            "أمس" to "YESTERDAY",
            "امس" to "YESTERDAY",
            "بعد غد" to "DAY_AFTER",
            "أول أمس" to "DAY_BEFORE",
            "اول امس" to "DAY_BEFORE",
            "الاثنين" to "MON",
            "الإثنين" to "MON",
            "الثلاثاء" to "TUE",
            "الاربعاء" to "WED",
            "الأربعاء" to "WED",
            "الخميس" to "THU",
            "الجمعة" to "FRI",
            "السبت" to "SAT",
            "الاحد" to "SUN",
            "الأحد" to "SUN"),
            mapOf("اليوم" to listOf("ذلك","هذا"),"الاثنين" to listOf("بين","كلا"),"الإثنين" to listOf("بين","كلا")),mapOf("اليوم" to listOf("التالي","نفس")),emptyList(),emptyList(),emptyList(),"و",mapOf("الاثنين" to listOf("يوم","في"),"الإثنين" to listOf("يوم","في")),emptyMap()),
        "ta" to Table(true,mapOf(
            "இன்று" to "TODAY",
            "இன்றிரவு" to "TODAY",
            "இன்றை" to "TODAY",
            "நாளை" to "TOMORROW",
            "நேற்று" to "YESTERDAY",
            "நேற்றை" to "YESTERDAY",
            "நாளைமறுநாள்" to "DAY_AFTER",
            "நாளை மறுநாள்" to "DAY_AFTER",
            "நேற்று முன்தினம்" to "DAY_BEFORE",
            "நேற்றுமுன்தினம்" to "DAY_BEFORE",
            "முந்தாநாள்" to "DAY_BEFORE",
            "திங்கட்கிழமை" to "MON",
            "திங்கள்கிழமை" to "MON",
            "திங்களன்று" to "MON",
            "திங்கள் அன்று" to "MON",
            "செவ்வாய்க்கிழமை" to "TUE",
            "செவ்வாயன்று" to "TUE",
            "செவ்வாய் அன்று" to "TUE",
            "புதன்கிழமை" to "WED",
            "புதனன்று" to "WED",
            "புதன் அன்று" to "WED",
            "வியாழக்கிழமை" to "THU",
            "வியாழனன்று" to "THU",
            "வியாழன் அன்று" to "THU",
            "வெள்ளிக்கிழமை" to "FRI",
            "வெள்ளியன்று" to "FRI",
            "வெள்ளி அன்று" to "FRI",
            "சனிக்கிழமை" to "SAT",
            "சனியன்று" to "SAT",
            "சனி அன்று" to "SAT",
            "ஞாயிற்றுக்கிழமை" to "SUN",
            "ஞாயிறு" to "SUN",
            "ஞாயிறன்று" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),mapOf("நாளை" to listOf("அந்த","இந்த","ஒரு","அதே","எந்த"))),
        "zh" to Table(true,mapOf(
            "今天" to "TODAY",
            "今晚" to "TODAY",
            "今早" to "TODAY",
            "今晨" to "TODAY",
            "明天" to "TOMORROW",
            "明晚" to "TOMORROW",
            "明早" to "TOMORROW",
            "昨天" to "YESTERDAY",
            "昨晚" to "YESTERDAY",
            "后天" to "DAY_AFTER",
            "後天" to "DAY_AFTER",
            "前天" to "DAY_BEFORE",
            "星期一" to "MON",
            "周一" to "MON",
            "週一" to "MON",
            "礼拜一" to "MON",
            "禮拜一" to "MON",
            "星期二" to "TUE",
            "周二" to "TUE",
            "週二" to "TUE",
            "礼拜二" to "TUE",
            "禮拜二" to "TUE",
            "星期三" to "WED",
            "周三" to "WED",
            "週三" to "WED",
            "礼拜三" to "WED",
            "禮拜三" to "WED",
            "星期四" to "THU",
            "周四" to "THU",
            "週四" to "THU",
            "礼拜四" to "THU",
            "禮拜四" to "THU",
            "星期五" to "FRI",
            "周五" to "FRI",
            "週五" to "FRI",
            "礼拜五" to "FRI",
            "禮拜五" to "FRI",
            "星期六" to "SAT",
            "周六" to "SAT",
            "週六" to "SAT",
            "礼拜六" to "SAT",
            "禮拜六" to "SAT",
            "星期日" to "SUN",
            "星期天" to "SUN",
            "周日" to "SUN",
            "周天" to "SUN",
            "週日" to "SUN",
            "週天" to "SUN",
            "礼拜日" to "SUN",
            "礼拜天" to "SUN",
            "禮拜日" to "SUN",
            "禮拜天" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ja" to Table(true,mapOf(
            "今日では" to "NONE",
            "日曜大工" to "NONE",
            "今日" to "TODAY",
            "本日" to "TODAY",
            "きょう" to "TODAY",
            "今夜" to "TODAY",
            "今晩" to "TODAY",
            "今朝" to "TODAY",
            "明日" to "TOMORROW",
            "あした" to "TOMORROW",
            "あす" to "TOMORROW",
            "昨日" to "YESTERDAY",
            "きのう" to "YESTERDAY",
            "明後日" to "DAY_AFTER",
            "あさって" to "DAY_AFTER",
            "一昨日" to "DAY_BEFORE",
            "おととい" to "DAY_BEFORE",
            "月曜" to "MON",
            "火曜" to "TUE",
            "水曜" to "WED",
            "木曜" to "THU",
            "金曜" to "FRI",
            "土曜" to "SAT",
            "日曜" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ko" to Table(true,mapOf(
            "오늘" to "TODAY",
            "오늘밤" to "TODAY",
            "내일" to "TOMORROW",
            "어제" to "YESTERDAY",
            "오늘날" to "NONE",
            "모레" to "DAY_AFTER",
            "내일모레" to "DAY_AFTER",
            "그저께" to "DAY_BEFORE",
            "그제" to "DAY_BEFORE",
            "월요일" to "MON",
            "화요일" to "TUE",
            "수요일" to "WED",
            "목요일" to "THU",
            "금요일" to "FRI",
            "토요일" to "SAT",
            "일요일" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "mr" to Table(false,mapOf(
            "आज" to "TODAY",
            "उद्या" to "TOMORROW",
            "काल" to "TOMORROW|YESTERDAY",
            "परवा" to "DAY_AFTER|DAY_BEFORE",
            "सोमवार" to "MON",
            "मंगळवार" to "TUE",
            "मंगलवार" to "TUE",
            "बुधवार" to "WED",
            "गुरुवार" to "THU",
            "शुक्रवार" to "FRI",
            "शनिवार" to "SAT",
            "रविवार" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ne" to Table(false,mapOf(
            "आज" to "TODAY",
            "भोलि" to "TOMORROW",
            "भोली" to "TOMORROW",
            "हिजो" to "YESTERDAY",
            "पर्सि" to "DAY_AFTER",
            "सोमबार" to "MON",
            "मङ्गलबार" to "TUE",
            "मंगलबार" to "TUE",
            "बुधबार" to "WED",
            "बिहिबार" to "THU",
            "शुक्रबार" to "FRI",
            "शनिबार" to "SAT",
            "आइतबार" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "fa" to Table(false,mapOf(
            "امروز" to "TODAY",
            "فردا" to "TOMORROW",
            "دیروز" to "YESTERDAY",
            "پس فردا" to "DAY_AFTER",
            "پسفردا" to "DAY_AFTER",
            "پریروز" to "DAY_BEFORE",
            "دوشنبه" to "MON",
            "دو شنبه" to "MON",
            "سه شنبه" to "TUE",
            "سهشنبه" to "TUE",
            "چهارشنبه" to "WED",
            "چهار شنبه" to "WED",
            "پنجشنبه" to "THU",
            "پنج شنبه" to "THU",
            "جمعه" to "FRI",
            "شنبه" to "SAT",
            "یکشنبه" to "SUN",
            "یک شنبه" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
        "ur" to Table(false,mapOf(
            "آج" to "TODAY",
            "کل" to "TOMORROW|YESTERDAY",
            "پرسوں" to "DAY_AFTER|DAY_BEFORE",
            "منگل" to "TUE",
            "بدھ" to "WED",
            "جمعرات" to "THU",
            "جمعہ" to "FRI",
            "ہفتہ" to "SAT",
            "اتوار" to "SUN"),
            emptyMap(),emptyMap(),emptyList(),emptyList(),emptyList(),"",emptyMap(),emptyMap()),
    )
    /** Read in a note only (never a target, never read in an output): languages that share a script with a covered one. */
    private val NOTE_ONLY=setOf("mr","ne","fa","ur")
    /** The tables read in a note, by script (every script with at least two letters in it). */
    private val NOTE_DAY_CODES:Map<String,List<String>> = mapOf(
        "LATIN" to listOf("en","es","fr","de","pt","it","nl"),
        "CYRILLIC" to listOf("ru"),
        "DEVANAGARI" to listOf("hi","mr","ne"),
        "ARABIC" to listOf("ar","fa","ur"),
        "HANGUL" to listOf("ko"),
        "TAMIL" to listOf("ta") // language-neutral-ok: a script group name, not shown
    )
    fun covers(code:String)=code in TABLES && code !in NOTE_ONLY

    /** NFKC folded text without Arabic vowel marks, so a tanween on a day word does not hide it. */
    private fun prepare(text:String):String {
        val folded=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
        val out=StringBuilder();var offset=0
        while(offset<folded.length) {
            val cp=folded.codePointAt(offset);offset+=Character.charCount(cp)
            if(cp in 0x064B..0x065F || cp==0x0670 || cp==0x200C)continue
            out.appendCodePoint(cp)
        }
        return out.toString()
    }
    /** The cased words, and for each whether it starts a sentence (the first, or after . ! ? or a line break). */
    private fun casedWords(text:String):Pair<List<String>,List<Boolean>> {
        val out=ArrayList<String>();val starts=ArrayList<Boolean>();val word=StringBuilder();val gap=StringBuilder();var offset=0
        while(offset<text.length) {
            val cp=text.codePointAt(offset);offset+=Character.charCount(cp)
            val type=Character.getType(cp)
            val mark=type==Character.NON_SPACING_MARK.toInt() || type==Character.COMBINING_SPACING_MARK.toInt() || type==Character.ENCLOSING_MARK.toInt()
            if(Character.isLetter(cp) || mark) {
                if(word.isEmpty())starts+=out.isEmpty() || gap.any {it=='.' || it=='!' || it=='?' || it=='\n' || it=='。'}
                word.appendCodePoint(cp)
            } else {
                if(word.isNotEmpty()) {out+=word.toString();word.setLength(0);gap.setLength(0)}
                gap.appendCodePoint(cp)
            }
        }
        if(word.isNotEmpty())out+=word.toString()
        return out to starts
    }
    private fun ids(spec:String):Set<String> = spec.split("|").toSet()

    /** The distinct day items the text holds when read with the tables of [codes]. */
    internal fun items(text:String,codes:List<String>,note:Boolean=false):Set<Set<String>> {
        val prepared=prepare(text)
        val found=LinkedHashSet<Set<String>>()
        for(code in codes) {
            val table=TABLES.getValue(code)
            if(table.substr) {
                for(m in table.regex!!.findAll(prepared.lowercase(java.util.Locale.ROOT))) {
                    // NONE: a phrase that holds a day word without being one ("nowadays"): read, and ignored.
                    val spec=table.words.getValue(m.value)
                    if(spec!="NONE")found+=ids(spec)
                }
                continue
            }
            val (cased0,starts)=casedWords(prepared)
            val cased=cased0.toMutableList();val low=cased0.map {it.lowercase(java.util.Locale.ROOT)}.toMutableList()
            if(table.clitic.isNotEmpty()) {
                // A leading "و" (and) on a day word: "وغدا" is "and tomorrow".
                for(j in low.indices) {
                    val w=low[j]
                    if(w !in table.first && w.startsWith(table.clitic) && w.substring(table.clitic.length) in table.first) {low[j]=w.substring(table.clitic.length);cased[j]=low[j]}
                }
            }
            var i=0
            while(i<low.size) {
                var hitLength=0;var hitKey=""
                var n=minOf(table.max,low.size-i)
                while(n>=1) {
                    val key=low.subList(i,i+n).joinToString(" ")
                    val shown=cased.subList(i,i+n).joinToString(" ")
                    val blocked=key !in table.words ||
                        // A capital noun ("Morgen" is the morning) counts at the start of a sentence, where a capital is expected.
                        (key in table.lowerOnly && shown!=key && !(starts[i] && shown==key.substring(0,1).uppercase()+key.substring(1))) ||
                        (i>0 && low[i-1] in table.notAfter[key].orEmpty()) ||
                        (i+n<low.size && low[i+n] in table.notBefore[key].orEmpty()) ||
                        (key in table.requireBefore && (i==0 || low[i-1] !in table.requireBefore.getValue(key))) ||
                        // "Domingo" with a capital is a name, except where a capital is expected (the start of a sentence) in an output.
                        (key in table.nameLike && cased[i].isNotEmpty() && Character.isUpperCase(cased[i].codePointAt(0)) && (note || !starts[i])) ||
                        (note && key in table.noteSkip)
                    if(!blocked) {hitLength=n;hitKey=key;break}
                    n--
                }
                if(hitLength>0) {found+=ids(table.words.getValue(hitKey));i+=hitLength} else i++
            }
        }
        return found
    }
    /** The day tables read in a note: every script with at least two letters in it. */
    internal fun noteCodes(text:String):List<String> {
        val fine=ScriptGuard.fineCounts(text)
        val groups=java.util.TreeMap<String,Int>()
        for((name,count) in fine) {val group=if(name=="HAN" || name=="HIRAGANA" || name=="KATAKANA")"CJK" else name;groups[group]=(groups[group] ?: 0)+count}
        val codes=ArrayList<String>()
        for((group,count) in groups) {
            if(count<2)continue
            if(group=="CJK")codes+=if((fine["HIRAGANA"] ?: 0)+(fine["KATAKANA"] ?: 0)>0)"ja" else "zh" else codes+=NOTE_DAY_CODES[group].orEmpty()
        }
        return codes
    }
    /** Every day the output says has a compatible day (one sharing an id) in the note. A note day the output does not say is fine. */
    internal fun agree(source:Set<Set<String>>,output:Set<Set<String>>)=output.all {b->source.any {a->b.any {it in a}}}
}
