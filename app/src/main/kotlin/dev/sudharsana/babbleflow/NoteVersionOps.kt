package dev.sudharsana.babbleflow

import java.util.UUID

/** The earlier text could not be kept as a version, so the note was not changed (ADR-006 section 1). */
class VersionKeepException(cause:Throwable?=null):Exception(MESSAGE,cause) {
    companion object {const val MESSAGE="Could not keep the earlier version · nothing changed"}
}

internal fun newVersionId()=UUID.randomUUID().toString()

/** How speech produced the note as it is now. Strings are cut to the version contract so a long provider name cannot block a save. */
internal fun TranscriptEntry.speechSnapshot()=VersionSpeech(
    provider=provider.take(VersionValidator.MAX_NAME),model=model.take(VersionValidator.MAX_NAME),
    speechMode=speechMode?.take(VersionValidator.MAX_CODE),requestedLanguage=requestedLanguage?.take(VersionValidator.MAX_CODE),
    reportedLanguage=reportedLanguage?.take(VersionValidator.MAX_CODE),steps=speechSteps.take(SpeechStepRow.MAX_ROWS).map {it.clamped()},recognitionMs=recognitionMs?.coerceAtLeast(0),
    stopToSpeechMs=stopToSpeechMs?.coerceAtLeast(0),
)
internal fun TranscriptEntry.polishSnapshot()=VersionPolish(
    model=cleanupModel.orEmpty().take(VersionValidator.MAX_NAME),outcome=cleanupOutcome.takeIf {it in VersionKind.POLISH_OUTCOMES} ?: "none",
    warning=cleanupWarning?.take(VersionValidator.MAX_NAME),textProcessingMs=textProcessingMs?.coerceAtLeast(0),
    stopToPolishedMs=stopToPolishedMs?.coerceAtLeast(0),
)
/** A step row cut to the version contract, so a restored note with long step strings can still be edited. */
internal fun SpeechStepRow.clamped()=copy(profile=profile.take(VersionValidator.MAX_NAME),model=model.take(VersionValidator.MAX_NAME),
    outcome=outcome.take(VersionValidator.MAX_CODE),failure=failure?.take(VersionValidator.MAX_NAME),chunkFrom=chunkFrom.coerceAtLeast(0),
    chunkTo=chunkTo.coerceAtLeast(0),ms=ms.coerceAtLeast(0),audioMs=audioMs.coerceAtLeast(0))
/** The polishing style a version of [kind] records. A rewrite keeps its own rewrite style, so it never takes this one. */
internal fun TranscriptEntry.versionStyle(kind:String):String? = if(kind==VersionKind.REWRITE)null else cleanupStyle?.take(VersionValidator.MAX_STYLE)
/** The version with the style of [entry], except a rewrite, which keeps its own rewrite style. */
internal fun NoteVersion.withStyleOf(entry:TranscriptEntry)=copy(style=if(kind==VersionKind.REWRITE)style else entry.versionStyle(kind))
/** The note as it is now, as a version. A baseline carries the note's own time so it sorts first. */
internal fun TranscriptEntry.asVersion(id:String,kind:String,createdAt:Long,parent:String?=null,baseline:Boolean=false)=
    NoteVersion(id,this.id,kind,raw=original,text=text,parent=parent,baseline=baseline,speech=speechSnapshot(),polish=polishSnapshot(),style=versionStyle(kind),createdAt=createdAt)

/**
 * Copies a version's texts and its speech and polish fields into the note. Title, title source, pin, createdAt, source and
 * recordingId are note level and stay. [TranscriptEntry.originalWordCount] is cleared so word counts follow the active raw text.
 */
internal fun TranscriptEntry.withVersion(v:NoteVersion):TranscriptEntry {
    var next=copy(text=v.text,original=v.raw,originalWordCount=null,activeVersionId=v.id,
        languages=TranscriptWords.languages(v.raw,v.speech?.reportedLanguage))
    v.speech?.let {s->next=next.copy(provider=s.provider,model=s.model,speechMode=s.speechMode,requestedLanguage=s.requestedLanguage,
        reportedLanguage=s.reportedLanguage,speechSteps=s.steps,recognitionMs=s.recognitionMs,stopToSpeechMs=s.stopToSpeechMs)}
    v.polish?.let {p->next=next.copy(cleanupOutcome=p.outcome,cleanupModel=p.model.ifBlank {null},cleanupWarning=p.warning,textProcessingMs=p.textProcessingMs,stopToPolishedMs=p.stopToPolishedMs,
        cleanupStyle=v.style.takeIf {v.kind!=VersionKind.REWRITE && PolishStyles.isValidId(it)})}
    return next
}
