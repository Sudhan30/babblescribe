package dev.sudharsana.babbleflow

/**
 * Words that carry no topic, skipped when ranking "Your words".
 *
 * OWNER REVIEW NEEDED: the Tamil list is hand curated from common function words (pronouns, particles, postpositions,
 * helper verbs) and spoken fillers. It is deliberately small and has not been checked by a Tamil speaker. Tamil joins
 * suffixes onto words, so one idea appears in many forms and this list cannot catch them all. Add or remove entries freely.
 * The English list is a common short list plus spoken fillers (um, uh, okay).
 * The Japanese and Chinese list holds particles, copulas, auxiliaries, pronouns, demonstratives, connectives and fillers of two or more
 * characters, in the pieces the phone's word breaker returns, which can be part of a form (くだ and さい from ください). It has not been
 * checked by a native speaker. Only simplified Chinese forms are listed.
 */
internal object InsightStopwords {
    val english: Set<String> = setOf(
        "a", "about", "after", "again", "all", "also", "am", "an", "and", "any", "are", "aren't", "as", "at", "be", "because", "been",
        "before", "being", "between", "both", "but", "by", "can", "can't", "cannot", "could", "couldn't", "did", "didn't", "do", "does",
        "doesn't", "doing", "don't", "down", "during", "each", "few", "for", "from", "further", "get", "got", "had", "hadn't", "has",
        "hasn't", "have", "haven't", "having", "he", "he'd", "he'll", "he's", "her", "here", "here's", "hers", "herself", "him",
        "himself", "his", "how", "how's", "i", "i'd", "i'll", "i'm", "i've", "if", "in", "into", "is", "isn't", "it", "it's", "its",
        "itself", "just", "let's", "like", "me", "more", "most", "mustn't", "my", "myself", "no", "nor", "not", "now", "of", "off", "oh",
        "ok", "okay", "on", "once", "one", "only", "or", "other", "ought", "our", "ours", "ourselves", "out", "over", "own", "same",
        "shan't", "she", "she'd", "she'll", "she's", "should", "shouldn't", "so", "some", "such", "than", "that", "that's", "the",
        "their", "theirs", "them", "themselves", "then", "there", "there's", "these", "they", "they'd", "they'll", "they're", "they've",
        "this", "those", "through", "to", "too", "uh", "um", "under", "until", "up", "very", "was", "wasn't", "we", "we'd", "we'll",
        "we're", "we've", "were", "weren't", "what", "what's", "when", "when's", "where", "where's", "which", "while", "who", "who's",
        "whom", "why", "why's", "will", "with", "won't", "would", "wouldn't", "yeah", "yes", "you", "you'd", "you'll", "you're",
        "you've", "your", "yours", "yourself", "yourselves",
    )

    val tamil: Set<String> = setOf(
        "அது", "இது", "அவன்", "அவள்", "அவர்", "அவர்கள்", "நான்", "நாம்", "நாங்கள்", "நீ", "நீங்கள்", "இந்த", "அந்த", "ஒரு", "என்று",
        "என", "என்ன", "ஏன்", "எப்படி", "எங்கே", "யார்", "எது", "இல்லை", "உள்ள", "உண்டு", "மற்றும்", "ஆனால்", "அல்லது", "அதனால்",
        "ஆகவே", "மேலும்", "பிறகு", "முன்", "பின்", "போது", "வரை", "இருந்து", "உடன்", "கூட", "தான்", "மட்டும்", "மிகவும்", "ரொம்ப",
        "சரி", "ஆமா", "இல்ல", "இருக்கு", "இருக்கிறது", "இருக்கிறேன்", "இருந்தது", "இருக்கும்", "ஆகும்", "ஆனது", "ஆக", "ஆன",
        "வேண்டும்", "வேணும்", "முடியும்", "முடியாது", "போல்", "போன்ற", "இங்கே", "அங்கே", "இப்போது", "அப்போது", "இன்று", "நாளை",
        "நேற்று", "என்னை", "எனக்கு", "என்னுடைய", "உன்னை", "உனக்கு", "உங்கள்", "உங்களுக்கு", "அவனை", "அவளை", "அவருக்கு",
        "அவர்களுக்கு", "நமக்கு", "நம்ம", "எங்கள்", "அதை", "இதை", "அதில்", "இதில்", "அதன்", "இதன்", "அங்கு", "இங்கு", "எல்லா",
        "எல்லாம்", "சில", "பல", "மற்ற", "இன்னும்", "இன்னொரு", "ஆம்", "என்றால்", "ஏனெனில்", "எனவே", "அதுவும்", "இதுவும்", "நானும்",
        "நீயும்", "அவனும்", "அவளும்", "அவரும்", "என்பது", "என்ற", "எனும்", "என்றார்", "என்றேன்", "செய்", "செய்து", "செய்ய",
        "செய்தேன்", "பண்ணி", "பண்ணு", "வந்து", "போய்", "போக", "வா", "போ", "கொஞ்சம்", "நிறைய", "அப்படி", "இப்படி", "எப்போது",
        "எங்கு", "எதற்கு", "ஏதோ", "யாரோ", "எதுவும்", "யாரும்", "மீண்டும்", "உள்ளது", "உள்ளன", "இல்லாமல்", "இருந்த", "இருக்க",
        "வரும்", "போகும்", "செய்யும்", "பற்றி", "குறித்து", "மூலம்", "வழியாக", "விட", "ஆகிய", "ஆயிற்று",
    )

    val japaneseAndChinese: Set<String> = setOf(
        // Japanese
        "です", "ます", "でし", "まし", "ませ", "せん", "ありま", "あり", "ある", "いる", "いま", "おり",
        "する", "した", "して", "され", "でき", "できる", "なり", "なる", "なっ", "ない", "なかっ", "だっ",
        "ちゃう", "くだ", "さい", "いただき", "いただく", "くれる", "もらう", "から", "まで", "より", "など", "って",
        "という", "いう", "ので", "のに", "けど", "けれども", "だけ", "しか", "ほど", "くらい", "ぐらい", "ばかり",
        "ながら", "なんて", "なら", "にし", "とか", "よね", "こと", "もの", "ため", "よう", "ほう", "ところ",
        "わけ", "はず", "そう", "みたい", "らしい", "これ", "それ", "あれ", "ここ", "そこ", "どこ", "こちら",
        "そちら", "これら", "それら", "この", "その", "どの", "そういう", "こういう", "どういう", "わたし", "あなた", "ぼく",
        "たち", "僕たち", "彼ら", "彼女", "自分", "みんな", "皆さん", "さん", "それで", "そして", "しかし", "だから",
        "なので", "ですから", "それから", "そのため", "それでも", "ところが", "ところで", "または", "つまり", "ただし", "たとえば", "だけど",
        "でも", "また", "えっ", "えっと", "あの", "まあ", "なんか", "ちょっと", "もう", "もう少し", "やっぱり", "やはり",
        "とても", "ごく", "いろいろ", "よろしく", "思い", "思う",
        // Chinese
        "我们", "你们", "他们", "她们", "它们", "咱们", "自己", "大家", "这个", "那个", "这些", "那些",
        "这里", "那里", "这儿", "那儿", "这样", "那样", "这么", "那么", "这种", "那种", "哪个", "哪里",
        "什么", "怎么", "怎样", "为什么", "一个", "一些", "一下", "一点", "一样", "一直", "的话", "是的",
        "就是", "不是", "还是", "或者", "但是", "可是", "不过", "然而", "因为", "所以", "如果", "如果有",
        "虽然", "而且", "并且", "然后", "接着", "于是", "因此", "只是", "只有", "只要", "即使", "无论",
        "不管", "除了", "以及", "还有", "已经", "正在", "曾经", "将要", "可以", "可能", "应该", "需要",
        "能够", "必须", "没有", "不会", "不能", "不要", "非常", "比较", "特别", "真的", "其实", "当然",
        "的确", "确实", "大概", "也许", "好像", "似乎", "觉得", "之后", "之前", "以后", "以前", "时候",
        "起来", "出来", "下来", "过来", "对于", "关于", "根据", "通过", "按照", "为了", "由于", "反正",
        "总之", "另外", "嗯嗯",
    )
}
