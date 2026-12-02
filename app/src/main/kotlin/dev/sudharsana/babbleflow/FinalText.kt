package dev.sudharsana.babbleflow

import android.content.Context

/**
 * The words the user reads for the fixed English sentences that the Google account backup and the backup password rules produce. Those
 * sentences are built where no Context exists (and tests compare them), so they stay English constants and the screens show them through
 * [show] or [strength]. A sentence this object does not know (a server's own words) comes back unchanged, so nothing is ever lost.
 */
internal object FinalText {
    private class Shape(val regex: Regex, val build: (Context, MatchResult) -> String)

    /** Whole word labels that only count when they are the entire text, so "OK" can never change a word inside a sentence. */
    private val strengths: Map<String, Int> = mapOf(
        "Not allowed" to R.string.l10n_fin_c_pw_not_allowed,
        "Too short" to R.string.l10n_fin_c_pw_too_short,
        "Too common" to R.string.l10n_fin_c_pw_too_common,
        "OK" to R.string.l10n_fin_c_pw_ok,
        "Strong" to R.string.l10n_fin_c_pw_strong,
    )

    /** Sentences, each swapped wherever it stands in the text, because the backup code joins several with a space. */
    private val sentences: List<Pair<String, Int>> = listOf(
        "Google account not connected." to R.string.l10n_fin_c_bk_not_connected,
        "Needs Google Play services on this phone. Use Backup file instead." to R.string.l10n_fin_c_bk_needs_play,
        "Google did not share the account. Try again." to R.string.l10n_fin_c_bk_no_email,
        "Could not reach Google. Check the connection and try again." to R.string.l10n_fin_c_bk_network,
        "Could not connect the Google account. Try again." to R.string.l10n_fin_c_bk_auth_connect,
        "Could not save the connection on this phone. Try again." to R.string.l10n_fin_c_bk_save_connection,
        "Something went wrong while disconnecting. Try again." to R.string.l10n_fin_c_bk_disconnect_failed,
        "Disconnected. Google could not be reached, so remove BabbleScribe in your Google Account under Third party connections." to R.string.l10n_fin_c_bk_revoke_failed,
        "A backup or another change is running. Wait for it to finish, then delete the backups in Settings, Backup and restore." to R.string.l10n_fin_c_bk_busy,
        "Could not reach Google part way. Some backups may be gone. Backing up is paused until you try again." to R.string.l10n_fin_c_bk_paused_network,
        "Google Drive did not finish. Some backups may be gone. Backing up is paused until you try again." to R.string.l10n_fin_c_bk_paused_server,
        "Google needs you to connect the account again. Backing up is paused until you try again." to R.string.l10n_fin_c_bk_paused_auth,
        "Far too many unexpected files sit where BabbleScribe keeps its backup key in your Google Drive. Nothing was changed. A phone that already backs up here removes the fake ones over the next backups; or use Start over." to R.string.l10n_fin_c_bk_key_files,
        "This backup's password was changed. Use the new password." to R.string.l10n_fin_c_bk_password_changed,
        "Your password was changed, but the old copy of the key could not be removed from Google yet. Until it is, the old password may still open older copies. New phones refuse it. BabbleScribe will try again on the next backup." to R.string.l10n_fin_c_bk_incomplete,
        "Another phone changed the password at the same moment, and its password is the one in force. Your change was withdrawn; the old password is not back." to R.string.l10n_fin_c_bk_superseded,
        "Backing up is paused because a Start over or a deletion did not finish. Finish it first." to R.string.l10n_fin_c_bk_paused_first,
        "That is not your current backup password." to R.string.l10n_fin_c_bk_not_current,
        "Turn on backup first." to R.string.l10n_fin_c_bk_turn_on_first,
        "Connect a Google account first." to R.string.l10n_fin_c_bk_connect_first,
        "Not available in this version yet." to R.string.l10n_fin_c_bk_not_offered,
        "Google needs you to connect the account again." to R.string.l10n_fin_c_bk_auth_again,
        "Google Drive did not finish the change. Nothing was lost; try again." to R.string.l10n_fin_c_bk_server_change,
        "Not enough memory on this phone. Close other apps and try again." to R.string.l10n_fin_c_bk_memory,
        "Your Google backup was reset on another phone." to R.string.l10n_fin_c_bk_reset_elsewhere,
        "Could not save the change on this phone. Try again." to R.string.l10n_fin_c_bk_save_change,
        "Restoring is not available in this version yet." to R.string.l10n_fin_c_bk_restore_not_offered,
        "Google Drive did not answer as expected. Try again later." to R.string.l10n_fin_c_bk_drive_answer,
        "No BabbleScribe backup in this Google account." to R.string.l10n_fin_c_bk_none,
        "Enter your backup password." to R.string.l10n_fin_c_bk_enter_password,
        "That password does not open this backup." to R.string.l10n_fin_c_bk_wrong_password,
        "This backup is incomplete in your Google account. Nothing was restored." to R.string.l10n_fin_c_bk_incomplete_backup,
        "This backup could not be verified, so nothing was restored." to R.string.l10n_fin_c_bk_corrupt,
        "The notes could not be saved on this phone. Nothing was changed." to R.string.l10n_fin_c_bk_local,
        "That backup is no longer available. Look again." to R.string.l10n_fin_c_bk_stale,
        "You are no longer on Wi-Fi, so the recordings were not restored. Connect to Wi-Fi, or restore again and agree to use mobile data." to R.string.l10n_fin_c_bk_metered,
        "That password does not open the backup in this Google account." to R.string.l10n_fin_c_bk_wrong_password_account,
        "Backing up is not available in this version yet." to R.string.l10n_fin_c_bk_backup_not_offered,
        "Not enough memory to check the password. Close other apps and try again." to R.string.l10n_fin_c_bk_memory_check,
        "Could not save the backup keys on this phone. Try again." to R.string.l10n_fin_c_bk_save_keys,
        "Backup password changed. Other phones keep working; use the new password to restore." to R.string.l10n_fin_c_bk_pw_changed_done,
        "Started over. Your old backups were deleted; other phones will ask for the new password." to R.string.l10n_fin_c_bk_started_over,
        "Your backups were deleted from Google. Notes on this phone stay. Backing up is off." to R.string.l10n_fin_c_bk_deleted,
        "Your backups could not be deleted (some may be gone), so Google is still connected. Backing up is paused until you try again." to R.string.l10n_fin_c_bk_delete_failed,
        "Something went wrong." to R.string.l10n_fin_c_bk_something_wrong,
        "Backing up is paused until you try again." to R.string.l10n_fin_c_bk_paused_suffix,
        "Settings restored." to R.string.l10n_fin_c_bk_settings_restored,
        "Settings could not be restored." to R.string.l10n_fin_c_bk_settings_not_restored,
        "The polishing style in this backup could not be restored." to R.string.l10n_fin_c_bk_polish_not_restored,
        "Two-language setting skipped (not valid)." to R.string.l10n_fin_c_bk_pair_skipped,
        "That password is too easy to guess." to R.string.l10n_fin_c_pw_easy,
        "Avoid a repeated character or pattern." to R.string.l10n_fin_c_pw_repeated,
        "Avoid a simple sequence." to R.string.l10n_fin_c_pw_sequence,
        "Do not use part of your email address." to R.string.l10n_fin_c_pw_email,
        "That password has a character that cannot be used." to R.string.l10n_fin_c_pw_invalid,
        "Backup is too large (over 32 MB)." to R.string.l10n_fin_c_bk_too_large,
        "Turn off Include earlier versions and try again." to R.string.l10n_fin_c_bk_too_large_versions,
        "Export fewer notes at a time." to R.string.l10n_fin_c_bk_too_large_notes,
    ).sortedByDescending { it.first.length }

    /** The reasons a restore stopped early, inside "Stopped early: ...". */
    private val stoppedReasons: Map<String, Int> = mapOf(
        "could not reach Google" to R.string.l10n_fin_c_bk_stop_network,
        "Google needs you to connect the account again" to R.string.l10n_fin_c_bk_stop_auth,
        "Google Drive did not answer as expected" to R.string.l10n_fin_c_bk_stop_drive,
        "you are no longer on Wi-Fi and have not agreed to use mobile data" to R.string.l10n_fin_c_bk_stop_metered,
        "something went wrong" to R.string.l10n_fin_c_bk_stop_other,
    )

    /** Sentences with numbers or names in them. Tried before [sentences], so a long sentence is swapped whole. */
    private val shapes: List<Shape> = listOf(
        Shape(Regex("""Restored (\d+) notes; skipped (\d+) that were already here\. (\d+) conflicting edits were kept as separate notes\.""")) { c, m ->
            c.getString(R.string.l10n_fin_c_bk_restored_notes, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        },
        Shape(Regex("""Restored (\d+) recordings; skipped (\d+) that were already here\.""")) { c, m ->
            c.getString(R.string.l10n_fin_c_bk_restored_recordings, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        },
        Shape(Regex("""(\d+) were kept as they are on this phone because another recording has the same id\.""")) { c, m ->
            c.getString(R.string.l10n_fin_c_bk_rec_conflicts, m.groupValues[1].toInt())
        },
        Shape(Regex("""(\d+) could not be restored\.""")) { c, m -> c.getString(R.string.l10n_fin_c_bk_rec_failed, m.groupValues[1].toInt()) },
        Shape(Regex("""(\d+) need more free space on this phone and were left\.""")) { c, m -> c.getString(R.string.l10n_fin_c_bk_rec_no_space, m.groupValues[1].toInt()) },
        Shape(Regex("""Stopped early: (.*?)\. Restore again to continue; what arrived is kept\.""")) { c, m ->
            val reason = stoppedReasons[m.groupValues[1]]?.let { c.getString(it) } ?: m.groupValues[1]
            c.getString(R.string.l10n_fin_c_bk_stopped_early, reason)
        },
        Shape(Regex("""Use at least (\d+) characters\.""")) { c, m -> c.getString(R.string.l10n_fin_c_pw_min, m.groupValues[1].toInt()) },
        Shape(Regex("""Left out of the backup because its address looks like it contains a key: (.*?)\. Put the key in the key field instead\.""")) { c, m ->
            c.getString(R.string.l10n_fin_c_bk_left_out_key, m.groupValues[1])
        },
        Shape(Regex("""Left out of the backup because its address is not a plain https address: (.*?)\.(?= Left out of|$)""")) { c, m ->
            c.getString(R.string.l10n_fin_c_bk_left_out_http, m.groupValues[1])
        },
    )

    /** [text] in the phone's language when it is one of the known English sentences, else [text] itself. */
    fun show(c: Context, text: String): String {
        var out = text
        for (shape in shapes) out = shape.regex.replace(out) { shape.build(c, it) }
        for ((english, res) in sentences) if (out.contains(english)) out = out.replace(english, c.getString(res))
        return out
    }

    /** The password strength word in the phone's language; any other text comes back unchanged. */
    fun strength(c: Context, label: String): String = strengths[label]?.let { c.getString(it) } ?: label
}

/** The screens' way to show a backup or password message. Reads the language where the screen is drawn. */
@androidx.compose.runtime.Composable internal fun cloudText(text: String?): String? = text?.let { FinalText.show(androidx.compose.ui.platform.LocalContext.current, it) }
