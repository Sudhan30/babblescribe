package dev.sudharsana.babbleflow

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest

interface BackupKeyStore {
    /** The stored key, or "" when there is none to use. Never throws. */
    fun read():String
    /** Throws rather than replace a stored key that cannot be read. */
    fun write(key:String)
    /** What a writer asks first: the key, "" when a new one may be stored, or null when a key is stored that cannot be read right now. */
    fun stored():String? = read()
}
class AndroidBackupKeyStore(private val context:Context):BackupKeyStore {
    override fun read()=SecureKeyStorage.backupRecoveryKey(context)
    override fun write(key:String)=SecureKeyStorage.saveBackupRecoveryKey(context,key)
    override fun stored()=SecureKeyStorage.storedBackupKey(context)
}
data class BackupPreview(val notes:Int,val createdAt:Long,val versions:Int=0,val polishing:Boolean=false,val customPrompt:Boolean=false,
    /** How many snippets the file carries (0 when none or when the object was dropped). */
    val snippets:Int=0)
/** [problem] is true while [message] says something went wrong, so the screen can draw it as a problem and not as a plain note. */
data class BackupState(val busy:Boolean=false,val message:String="",val problem:Boolean=false,val hasKey:Boolean=false,
    val shownKey:String?=null,val newKey:Boolean=false,val unlock:Boolean=false,val preview:BackupPreview?=null,
    val includeVersions:Boolean=true)
class BackupFailure(message:String):Exception(message)

class BackupViewModel(private val context:Context,private val history:TranscriptRepository,
    internal val keys:BackupKeyStore=AndroidBackupKeyStore(context),
    private val snippetStore:()->SnippetStore={SnippetStore.get(context)},
    /** The export check for the phone's snippets; a set that fails it is left out of the backup. */
    private val snippetsFit:(SnippetSet)->Boolean=BackupArchive::snippetsFit):ViewModel() {
    private val mutable=MutableStateFlow(BackupState(hasKey=keys.read().isNotBlank()))
    val state:StateFlow<BackupState> get()=mutable
    private var afterKey=""
    private var sourceUri:Uri?=null
    private var preview:BackupSnapshot?=null
    private var previewRecoveryKey:String?=null
    /** A new key shown and not confirmed yet. Memory only, and shown again until it is confirmed: the person may already have copied it. */
    private var unconfirmed:String?=null
    private fun keyNotProtected() {mutable.update {it.copy(message=context.getString(R.string.l10n_bk_key_protect_failed),problem=true)}}
    /** False when a key is stored that cannot be read: none is shown and none is made. */
    fun showKey(next:String=""):Boolean {
        if(mutable.value.busy)return true
        val existing=keys.stored() ?: run {keyNotProtected();return false}
        if(existing.isNotBlank())unconfirmed=null
        afterKey=next
        val shown=existing.ifBlank {unconfirmed ?: BackupRecoveryKey.generate().also {unconfirmed=it}}
        mutable.update {it.copy(shownKey=shown,newKey=existing.isBlank(),hasKey=existing.isNotBlank(),message=NO_MESSAGE,problem=false)}
        return true
    }
    fun confirmKey():String? {
        val key=mutable.value.shownKey ?: return null
        return try {
            val shown=BackupRecoveryKey.normalize(key)
            val stored=checkNotNull(keys.stored())
            // Looking never writes: a key stored since the dialog opened was chosen, and stays. It is shown before anything is made with it.
            if(stored.isBlank())keys.write(shown)
            unconfirmed=null
            if(stored.isNotBlank() && stored!=shown) {
                mutable.update {it.copy(shownKey=stored,newKey=false,hasKey=true)};null
            } else {
                val action=afterKey;afterKey=""
                mutable.update {it.copy(shownKey=null,newKey=false,hasKey=true)};action
            }
        } catch(_:Exception) {keyNotProtected();null}
    }
    fun dismissKey() {afterKey="";mutable.update {it.copy(shownKey=null,newKey=false)}}
    fun existingKey()=keys.read()
    fun setIncludeVersions(include:Boolean) {if(!mutable.value.busy)mutable.update {it.copy(includeVersions=include)}}
    /** The last archive had to leave the phone's snippets out (unreadable, or failing the export check). The backup itself still succeeds. */
    private var snippetsLeftOut=false
    private suspend fun archive():ByteArray {
        snippetsLeftOut=false
        val include=mutable.value.includeVersions
        return try {
            val (notes,versions)=try {history.backupData(include)}
                catch(cancelled:CancellationException) {throw cancelled}
                catch(known:BackupFailure) {throw known}
                // A backup never leaves a note out without saying so: it says what is wrong instead.
                catch(_:Exception) {throw BackupFailure(context.getString(R.string.l10n_dr_app_history_unreadable))}
            // Snippets that cannot be read, or that fail the export check, are left out and the user is told; they never fail the notes backup.
            val loaded=withContext(Dispatchers.IO) {runCatching {snippetStore().load()}.getOrNull()}
            val wanted=loaded?.takeUnless {it.unreadable}?.let {BackupArchive.snippets(it.set)}
            val snippets=wanted?.takeIf(snippetsFit)
            snippetsLeftOut=loaded==null || loaded.unreadable || (wanted!=null && snippets==null)
            val snapshot=BackupSnapshot(System.currentTimeMillis(),notes,BackupArchive.settings(context.appPrefs()),versions,BackupArchive.polishing(context.appPrefs()),snippets=snippets,languagePair=BackupArchive.languagePair(context.appPrefs()))
            withContext(Dispatchers.IO) {
                // The size message tells the user what to change; other failures stay generic.
                try {BackupArchive.encrypt(snapshot,keys.read())} catch(e:BackupTooLarge) {throw BackupFailure(e.message?.let {FinalText.show(context,it)} ?: context.getString(R.string.l10n_bk_too_large))}
            }
        } catch(_:OutOfMemoryError) {throw BackupFailure(FinalText.show(context,BackupArchive.tooLargeMessage(include)))}
    }
    private fun operation(block:suspend ()->Unit) {
        if(mutable.value.busy)return
        mutable.update {it.copy(busy=true,message=NO_MESSAGE,problem=false)}
        viewModelScope.launch {
            try {block()}
            catch(cancelled:CancellationException) {throw cancelled}
            catch(failure:Exception) {
                // Do not expose tokens, URIs, paths or provider response bodies in errors.
                val safe=if(failure is BackupFailure)failure.message else null
                mutable.update {it.copy(message=safe ?: context.getString(R.string.l10n_bk_op_failed),problem=true)}
            } finally {mutable.update {it.copy(busy=false)}}
        }
    }
    fun exportFile(uri:Uri)=operation {
        val bytes=archive()
        try {
            withContext(Dispatchers.IO) {
                val stream=context.contentResolver.openOutputStream(uri,"wt") ?: error("No output stream")
                stream.use {it.write(bytes);it.flush()}
                val read=context.contentResolver.openInputStream(uri) ?: error("Cannot verify written file")
                val restored=read.use(BackupArchive::readBounded)
                check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(bytes),MessageDigest.getInstance("SHA-256").digest(restored)))
            }
            context.appPrefs().edit().putLong("last_file_backup",System.currentTimeMillis()).apply()
            mutable.update {it.copy(message=context.getString(if (flavorCloudBackup(context) != null) R.string.l10n_bk_file_written else R.string.l10n_bk_file_written_local)+if(snippetsLeftOut)" "+context.getString(R.string.l10n_bk_file_snippets_left_out) else "")}
        } finally {bytes.fill(0)}
    }
    fun selectFile(uri:Uri) {
        if(mutable.value.busy)return
        sourceUri=uri;preview=null;previewRecoveryKey=null
        mutable.update {it.copy(unlock=true,preview=null,message=NO_MESSAGE)}
    }
    fun unlock(key:String)=operation {
        val normalized=try {BackupRecoveryKey.normalize(key)}catch(_:Exception) {throw BackupFailure(context.getString(R.string.l10n_bk_paste_complete_key,BackupNames.RECOVERY_KEY_PREFIX,LegacyFormat.LEGACY_RECOVERY_KEY_PREFIX))}
        val decoded=withContext(Dispatchers.IO) {
            val bytes=context.contentResolver.openInputStream(sourceUri ?: error("Choose a backup"))?.use(BackupArchive::readBounded) ?: error("Could not read backup")
            try {BackupArchive.decrypt(bytes,normalized)}catch(_:Exception) {throw BackupFailure(context.getString(R.string.l10n_bk_unlock_failed,BackupNames.BACKUP_EXTENSION,LegacyFormat.LEGACY_BACKUP_EXTENSION))}
            finally {bytes.fill(0)}
        }
        preview=decoded;previewRecoveryKey=normalized
        mutable.update {it.copy(unlock=false,preview=BackupPreview(decoded.entries.size,decoded.createdAt,decoded.versions.values.sumOf {it.size},decoded.polishing!=null,decoded.polishing?.customPrompt!=null,decoded.snippets?.items?.size ?: 0),message=NO_MESSAGE)}
    }
    fun dismissRestore() {
        if(mutable.value.busy)return
        sourceUri=null;preview=null;previewRecoveryKey=null
        mutable.update {it.copy(unlock=false,preview=null)}
    }
    fun restore(includePreferences:Boolean)=operation {
        val snapshot=preview ?: error("Unlock the backup first")
        val imported=history.importBackup(snapshot.entries,snapshot.versions)
        val settingsSaved=if(includePreferences)withContext(Dispatchers.IO) {runCatching {BackupArchive.applySettings(context.appPrefs(),snapshot.preferences,snapshot.polishing,snapshot.languagePair)}.getOrDefault(false)} else true
        val snippetsLine=if(includePreferences)restoreSnippets(snapshot) else ""
        val keyStored=withContext(Dispatchers.IO) {runCatching {if(checkNotNull(keys.stored()).isBlank())keys.write(previewRecoveryKey ?: error("No recovery key"))}.isSuccess}
        sourceUri=null;preview=null;previewRecoveryKey=null
        mutable.update {it.copy(preview=null,hasKey=keys.read().isNotBlank(),message=context.getString(R.string.l10n_bk_restored,imported.added,imported.skipped,imported.conflicts)+
            (if(imported.meetingTextsNotAdded>0)" "+context.getString(R.string.backup_meeting_text_not_added,imported.meetingTextsNotAdded) else "")+
            (if(!keyStored)" "+context.getString(R.string.l10n_bk_key_not_protected) else "")+
            (if(settingsSaved)" "+context.getString(R.string.l10n_bk_notes_kept) else " "+context.getString(R.string.l10n_bk_prefs_not_restored))+
            // A separate line, so it never reads as part of the notes sentence.
            (if(includePreferences && snapshot.polishingDropped)"\n"+context.getString(R.string.l10n_bk_polish_not_restored) else "")+
            (if(includePreferences && snapshot.languagePairDropped)"\n"+context.getString(R.string.l10n_bk_pair_skipped) else "")+snippetsLine)}
    }
    /** Merges the file's snippets into this phone's (the phone wins a clash) and says what happened. No snippet text is ever in the message. */
    private suspend fun restoreSnippets(snapshot:BackupSnapshot):String {
        if(snapshot.snippetsDropped)return "\n"+context.getString(R.string.l10n_bk_snippets_not_restored)
        val incoming=snapshot.snippets ?: return ""
        return withContext(Dispatchers.IO) {
            val line=SnippetBackup.fileLine(context,SnippetBackup.restoreInto(snippetStore,snapshot,command={snippetCommandPhrase(context)}))
            if(line.isEmpty())"" else "\n"+line
        }
    }
    class Factory(private val context:Context,private val history:TranscriptRepository):ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=BackupViewModel(context.applicationContext,history) as T
    }
}
