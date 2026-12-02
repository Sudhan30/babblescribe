package dev.sudharsana.babbleflow

import android.content.Context
import java.text.Normalizer

/** How polishing treats the words. [toString] prints the id only, so a custom prompt never reaches a log or a crash text. */
data class PolishStyle(val id:String,val customPrompt:String?=null) {
    override fun toString()=id
}

object PolishStyles {
    /** Frozen from the first release that writes them. */
    const val FILLERS="fillers"
    const val LIGHT="light"
    const val POLISHED="polished"
    const val CUSTOM="custom"
    val IDS=listOf(FILLERS,LIGHT,POLISHED,CUSTOM)
    val DEFAULT=PolishStyle(LIGHT)
    /** Plain preferences, next to the dictionary and the writing instructions (ADR-009 section 1). Written only when the user picks a style. */
    const val PREF_STYLE="polish_style"
    const val PREF_CUSTOM_PROMPT="polish_custom_prompt"
    /** The saved style. Absent, unknown or a Custom style without a valid prompt reads as Light cleanup. */
    fun read(c:Context):PolishStyle {
        val prefs=c.appPrefs()
        return resolve(prefs.getString(PREF_STYLE,null),prefs.getString(PREF_CUSTOM_PROMPT,null))
    }
    /** The id as stored, known or not, for the screen: Custom with a bad prompt still shows as chosen so it can be fixed. */
    fun storedId(c:Context):String=c.appPrefs().getString(PREF_STYLE,null).takeIf {isKnown(it)} ?: LIGHT
    /** Picks a style. The custom prompt is kept, so switching back to Custom restores it. */
    fun save(c:Context,id:String) {
        require(isKnown(id)) {"Unknown polishing style"}
        c.appPrefs().edit().putString(PREF_STYLE,id).apply()
    }
    /** Saves a valid custom prompt and picks Custom, in one write. Throws [IllegalArgumentException] with a fixed message for an invalid prompt. */
    fun saveCustom(c:Context,prompt:String):String {
        val valid=CustomPrompt.validate(prompt)
        c.appPrefs().edit().putString(PREF_CUSTOM_PROMPT,valid).putString(PREF_STYLE,CUSTOM).apply()
        return valid
    }
    /** "Clear" in the editor removes the prompt. A Custom style left without one runs as Light until a prompt is saved. */
    fun clearCustomPrompt(c:Context) {c.appPrefs().edit().remove(PREF_CUSTOM_PROMPT).apply()}
    /** The saved prompt as the editor shows it, or empty. */
    fun customPromptText(c:Context):String=c.appPrefs().getString(PREF_CUSTOM_PROMPT,null).orEmpty()
    /** What the user sees for an id. An id this version does not know shows as Polished, so a later style stays restorable. */
    fun displayName(id:String?)=when(id) {
        FILLERS->"Remove fillers only"
        LIGHT->"Light polish"
        CUSTOM->"Custom"
        else->"Polished"
    }
    /** [displayName] in the phone's language. */
    fun displayName(c:Context,id:String?):String=c.getString(when(id) {
        FILLERS->R.string.l10n_fin_c_style_fillers
        LIGHT->R.string.l10n_fin_c_style_light
        CUSTOM->R.string.l10n_fin_c_style_custom
        else->R.string.l10n_fin_c_style_polished
    })
    fun isKnown(id:String?)=id in IDS
    private val ID_SHAPE=Regex("[a-z_]{1,40}")
    /** The shape a stored style id must have, known or not, so a later style survives a restore. */
    fun isValidId(id:String?)=id!=null && ID_SHAPE.matches(id)
    /** An absent or unknown id reads as Light, and so does Custom with a missing or invalid prompt. */
    fun resolve(id:String?,customPrompt:String?):PolishStyle {
        if(!isKnown(id))return DEFAULT
        if(id!=CUSTOM)return PolishStyle(id!!)
        val prompt=customPrompt?.let {CustomPrompt.normalize(it)}
        return if(prompt!=null && CustomPrompt.problem(prompt)==null)PolishStyle(CUSTOM,prompt) else DEFAULT
    }
}

/** The user's own polishing instructions. The same rules run on the paired server, which reads the code point lists from `cleanup-custom-canaries.json` (the Unicode tables of Android and Python differ). */
object CustomPrompt {
    const val MAX_CODE_POINTS=4000
    const val START_MARKER="STYLE INSTRUCTIONS START"
    const val END_MARKER="STYLE INSTRUCTIONS END"
    enum class Problem {EMPTY,TOO_LONG,HIDDEN_CHARACTERS,MARKER}
    class Stripped(val text:String,val removed:Int)
    /** Only these three characters are trimmed from the ends, so other whitespace (U+2028, NEL, a vertical tab) reaches the refusal check. */
    internal const val TRIMMED=" \t\n"
    /** Characters that count as blank for the EMPTY check. */
    internal val BLANK=listOf(0x09..0x0A,0x20..0x20,0xA0..0xA0,0x1680..0x1680,0x2000..0x200A,0x202F..0x202F,0x205F..0x205F,0x3000..0x3000)
    internal val CONTROL=listOf(0x00..0x08,0x0B..0x1F,0x7F..0x9F)
    /** Unicode Default_Ignorable_Code_Point without U+200C and U+200D, which some scripts need. */
    internal val DEFAULT_IGNORABLE=listOf(0xAD..0xAD,0x34F..0x34F,0x61C..0x61C,0x115F..0x1160,0x17B4..0x17B5,0x180B..0x180F,0x200B..0x200B,0x200E..0x200F,
        0x202A..0x202E,0x2060..0x206F,0x3164..0x3164,0xFE00..0xFE0F,0xFEFF..0xFEFF,0xFFA0..0xFFA0,0xFFF0..0xFFF8,0x1BCA0..0x1BCA3,0x1D173..0x1D17A,0xE0000..0xE0FFF)
    internal val LINE_AND_PARAGRAPH_SEPARATORS=listOf(0x2028..0x2029)
    internal val PRIVATE_USE=listOf(0xE000..0xF8FF,0xF0000..0xFFFFD,0x100000..0x10FFFD)
    /** Noncharacters and planes that are unassigned for good. Other unassigned code points are not refused, as the tables differ. */
    internal val UNASSIGNED=listOf(0xFDD0..0xFDEF)+(0..16).map {it*0x10000+0xFFFE..it*0x10000+0xFFFF}+listOf(0x40000..0xDFFFF,0xE1000..0xEFFFF)
    /** Unicode category Cf as of Unicode 15.1, so Android and Python agree. Format characters outside this list are not refused. */
    internal val FORMAT=listOf(0xAD..0xAD,0x600..0x605,0x61C..0x61C,0x6DD..0x6DD,0x70F..0x70F,0x890..0x891,0x8E2..0x8E2,0x180E..0x180E,0x200B..0x200F,0x202A..0x202E,0x2060..0x2064,
        0x2066..0x206F,0xFEFF..0xFEFF,0xFFF9..0xFFFB,0x110BD..0x110BD,0x110CD..0x110CD,0x13430..0x1343F,0x1BCA0..0x1BCA3,0x1D173..0x1D17A,0xE0001..0xE0001,0xE0020..0xE007F)
    /** ZWNJ and ZWJ: allowed only between letters of a script that uses them (a mark may come before), and ZWJ between emoji. Never in a run, at an edge or beside a space. */
    internal val KEPT_FORMAT=listOf(0x200C..0x200D)
    /** Scripts that use ZWNJ and ZWJ (Indic, Arabic and Persian, Syriac, Khmer, Myanmar, Mongolian). Between Latin, Cyrillic or Greek letters a joiner is only a hidden mark. */
    internal val JOINER_SCRIPTS=listOf(0x0600..0x06FF,0x0700..0x074F,0x0750..0x077F,0x08A0..0x08FF,0x0900..0x097F,0x0980..0x09FF,0x0A00..0x0A7F,0x0A80..0x0AFF,0x0B00..0x0B7F,0x0B80..0x0BFF,
        0x0C00..0x0C7F,0x0C80..0x0CFF,0x0D00..0x0D7F,0x0D80..0x0DFF,0x1000..0x109F,0x1780..0x17FF,0x1800..0x18AF,0xFB50..0xFDFF,0xFE70..0xFEFE)
    internal val EMOJI_MODIFIERS=listOf(0x1F3FB..0x1F3FF)
    /** Only these two variation selectors may follow an emoji base, one at most. */
    internal val EMOJI_VARIATION_SELECTORS=listOf(0xFE0E..0xFE0F)
    internal val EMOJI_BASE=listOf(0x23..0x23,0x2A..0x2A,0x30..0x39,0xA9..0xA9,0xAE..0xAE,0x203C..0x203C,0x2049..0x2049,0x2122..0x2122,0x2139..0x2139,0x2194..0x21AA,
        0x231A..0x23FF,0x24C2..0x24C2,0x25AA..0x25FE,0x2600..0x27BF,0x2934..0x2935,0x2B05..0x2B55,0x3030..0x3030,0x303D..0x303D,0x3297..0x3297,0x3299..0x3299,0x1F000..0x1FAFF)
    internal fun inRanges(ranges:List<IntRange>,cp:Int)=ranges.any {cp in it}
    internal fun letter(cp:Int)=cp>=0 && Character.isLetter(cp)
    internal fun letterOrMark(cp:Int)=letter(cp) || (cp>=0 && Character.getType(cp).let {it==Character.NON_SPACING_MARK.toInt() || it==Character.COMBINING_SPACING_MARK.toInt()})
    /** A pictograph; digits, # and * are only keycap bases, so they do not count. */
    internal fun pictograph(cp:Int)=cp>=0xA9 && inRanges(EMOJI_BASE,cp)
    internal fun refused(cp:Int,previous:Int,next:Int):Boolean {
        if(inRanges(KEPT_FORMAT,cp)) {
            if(letterOrMark(previous) && letter(next) && inRanges(JOINER_SCRIPTS,previous) && inRanges(JOINER_SCRIPTS,next))return false
            return !(cp==0x200D && (pictograph(previous) || previous==0xFE0F || inRanges(EMOJI_MODIFIERS,previous)) && pictograph(next))
        }
        if(inRanges(EMOJI_VARIATION_SELECTORS,cp) && previous>=0 && inRanges(EMOJI_BASE,previous))return false
        if(inRanges(CONTROL,cp) || inRanges(FORMAT,cp) || inRanges(DEFAULT_IGNORABLE,cp) || inRanges(LINE_AND_PARAGRAPH_SEPARATORS,cp) || inRanges(PRIVATE_USE,cp) || inRanges(UNASSIGNED,cp))return true
        return Character.getType(cp)==Character.SURROGATE.toInt()
    }
    private fun nextCodePoint(text:String,i:Int):Int {val n=i+Character.charCount(text.codePointAt(i));return if(n<text.length)text.codePointAt(n) else -1}
    /** Line endings become `\n`, then the text is trimmed. */
    fun normalize(text:String)=text.replace("\r\n","\n").replace('\r','\n').trim {it in TRIMMED}
    /** NFKC, lowercase, collapsed spaces, and no punctuation at either end: " style  instructions end. " and fullwidth letters match too. A Cyrillic look-alike letter does not (known residual gap). */
    private fun markerForm(line:String)=Normalizer.normalize(line,Normalizer.Form.NFKC).lowercase().replace(Regex("[ \t]+")," ").trim {!it.isLetterOrDigit()}
    private val MARKERS=setOf(markerForm(START_MARKER),markerForm(END_MARKER))
    /** What is wrong with an already normalised prompt, or null. Never repeats the prompt. */
    fun problem(text:String):Problem? {
        if(text.all {inRanges(BLANK,it.code)})return Problem.EMPTY
        if(text.codePointCount(0,text.length)>MAX_CODE_POINTS)return Problem.TOO_LONG
        var i=0;var previous=-1
        while(i<text.length) {val cp=text.codePointAt(i);if(refused(cp,previous,nextCodePoint(text,i)))return Problem.HIDDEN_CHARACTERS;previous=cp;i+=Character.charCount(cp)}
        if(text.lineSequence().any {markerForm(it) in MARKERS})return Problem.MARKER
        return null
    }
    /** The normalised prompt, or an [IllegalArgumentException] with a fixed message. */
    fun validate(text:String):String {
        val prompt=normalize(text)
        problem(prompt)?.let {throw IllegalArgumentException(when(it) {
            Problem.EMPTY->"Custom style is empty"
            Problem.TOO_LONG->"Custom style is longer than $MAX_CODE_POINTS characters"
            Problem.HIDDEN_CHARACTERS->"Custom style has hidden characters"
            Problem.MARKER->"Custom style uses a reserved line"
        })}
        return prompt
    }
    /** Pasting drops refused characters and reports how many (an unpaired surrogate counts as one). */
    fun strip(text:String):Stripped {
        val out=StringBuilder();var removed=0;var i=0;var previous=-1
        while(i<text.length) {
            val cp=text.codePointAt(i)
            if(refused(cp,previous,nextCodePoint(text,i)))removed++ else {out.appendCodePoint(cp);previous=cp}
            i+=Character.charCount(cp)
        }
        return Stripped(out.toString(),removed)
    }
}
