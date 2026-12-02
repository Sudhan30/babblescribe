package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What Google's authorization answered. A token here is held in memory for one call and never stored or logged. */
internal sealed interface AuthOutcome {
    class Granted(val accessToken: String, val email: String?) : AuthOutcome
    /** Google needs the user (first consent, consent removed, password changed). Only the foreground can show it. */
    class NeedsResolution(val intentSender: IntentSender) : AuthOutcome
    /** [code] is `AUTH` (connect again) or `NETWORK` (try again later). */
    class Failed(val code: String) : AuthOutcome
}

/** The Google Identity `AuthorizationClient` for the one `drive.appdata` scope. The tests use a fake. */
internal interface Authorizer {
    /** Asks for the scope, for [accountEmail] when it is known. */
    suspend fun authorize(accountEmail: String?): AuthOutcome

    /** Reads the result of the consent screen. [data] is null when the user backed out. */
    fun fromResolution(data: Intent?): AuthOutcome

    /** Removes the app's grant for [accountEmail]. Returns false when Google could not be reached. */
    suspend fun revoke(accountEmail: String): Boolean

    /** Revokes the grant behind [token] when no account name is known to revoke by. Returns false when Google could not be reached. */
    suspend fun revokeToken(token: String): Boolean

    /** Tells Google Play services to drop a cached access token that Drive refused (401). */
    suspend fun clearToken(token: String)
}

/** The account state the screen needs. */
internal sealed interface LinkState {
    data object NoPlayServices : LinkState
    data object Disconnected : LinkState
    /** A consent flow is under way. The Connect button stays off, also when the user comes back to the screen. */
    data object Connecting : LinkState
    /** The local state is wiped and the grant is being removed at Google. */
    data object Disconnecting : LinkState
    data class Connected(val email: String) : LinkState
}

internal sealed interface ConnectStep {
    data object Done : ConnectStep
    /** The user must see Google's consent screen: launch this from the foreground. */
    class Resolve(val intentSender: IntentSender, val flow: Long) : ConnectStep
    /** [reason] is a short fixed code: `NO_PLAY_SERVICES`, `CANCELED`, `NO_EMAIL`, `STORAGE`, `BUSY`, `STALE`, `AUTH`, `NETWORK`. */
    class Failed(val reason: String) : ConnectStep
}

/** What a background run gets. It never shows UI: [NeedsUser] is recorded as `AUTH` and the run stops. */
internal sealed interface BackgroundAccess {
    class Token(val value: String) : BackgroundAccess
    data object NotConnected : BackgroundAccess
    data object NoPlayServices : BackgroundAccess
    data object NeedsUser : BackgroundAccess
    /** Google could not be reached. Recorded as `NETWORK`; the account is still connected and a later run may work. */
    data object NetworkProblem : BackgroundAccess
}

internal class DisconnectResult(val revoked: Boolean)

/**
 * Connecting and disconnecting the Google account (ADR-008 section 2).
 *
 * * **Only email is kept.** Connect asks for `drive.appdata` through [Authorizer], reads the account email from Drive (`about`),
 *   or from the authorization result when Drive does not give it, and stores it in the sealed [BackupIndex] together with the
 *   account name the picker returned, which is what background requests use. The access token lives in memory for the call and
 *   is dropped; Google Play services keeps the grant.
 * * **A connect that cannot be saved is undone.** If the index cannot be written, the new grant is revoked and the connect fails.
 * * **Background never shows UI.** [backgroundAccess] asks again for the stored account. If Google wants the user, it records
 *   `AUTH` in the index and stops; a network failure is its own result.
 * * **Disconnect wipes the local state first, then revokes** in a block that the screen leaving cannot cancel, with a timeout.
 * * **No Play services:** nothing is attempted and nothing is scheduled.
 */
internal class GoogleAccountLink(
    private val authorizer: Authorizer,
    private val index: BackupIndex,
    private val playServices: () -> Boolean,
    private val driveAbout: suspend (token: String) -> DriveAbout = { token -> DriveAppData { token }.about() },
    private val cancelWork: () -> Unit,
    private val revokeTimeoutMs: Long = 15_000,
    private val aboutTimeoutMs: Long = 45_000,
    private val connectingExpiresMs: Long = 10 * 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val lock: Mutex = GoogleBackupLock.mutex,
    private val lockWaitMs: Long = 5_000,
) {
    private val mutableState = MutableStateFlow<LinkState>(readState())
    val state: StateFlow<LinkState> get() = mutableState
    private var connectingSince = 0L
    /** The flow whose consent screen may still answer. 0 when none: a result that comes then is from an older flow. */
    private var activeFlow = 0L
    private var flowCounter = 0L
    /** Flows that were dropped or finished in this process: a result that arrives for one of them is stale, never a resumption. */
    private val dropped = ArrayDeque<Long>()

    /** A flow number holds the time it started (milliseconds times 1000, plus a counter), so it still means something after the process dies. */
    private fun newFlow(): Long = clock() * 1000 + (++flowCounter % 1000)
    private fun startedAt(flow: Long) = flow / 1000

    /** The connect in [activeFlow] is over (finished, dropped or failed). */
    private fun dropFlow() {
        if (activeFlow != 0L) {
            dropped.addLast(activeFlow)
            while (dropped.size > 16) dropped.removeFirst()
        }
        activeFlow = 0
        connectingSince = 0
    }

    private fun readState(): LinkState {
        if (!playServices()) return LinkState.NoPlayServices
        return index.email()?.let { LinkState.Connected(it) } ?: LinkState.Disconnected
    }

    /**
     * Re-reads the local state. A connect or disconnect under way is kept, so coming back to the screen does not switch the button
     * on again; a connect that has been pending for too long (the consent result never came) is dropped.
     */
    fun refresh(force: Boolean = false) {
        val current = mutableState.value
        if (!force) {
            if (current == LinkState.Disconnecting) return
            if (current == LinkState.Connecting && clock() - connectingSince < connectingExpiresMs) return
        }
        dropFlow()
        mutableState.value = readState()
    }

    /** Marks a disconnect as started, at once, so the screen shows it before the work begins. [disconnect] does the work. */
    fun beginDisconnect() {
        if (mutableState.value is LinkState.Connected) mutableState.value = LinkState.Disconnecting
    }

    /**
     * Starts connecting. Returns [ConnectStep.Resolve] when the consent screen must be shown; hand its `flow` back to [resolved].
     * If the caller is cancelled before Google has answered (the user left the screen), the connect is dropped at once, so Connect
     * is not left switched off.
     */
    suspend fun connect(): ConnectStep {
        refresh()
        if (!playServices()) {
            mutableState.value = LinkState.NoPlayServices
            return ConnectStep.Failed("NO_PLAY_SERVICES")
        }
        if (mutableState.value == LinkState.Connecting || mutableState.value == LinkState.Disconnecting) return ConnectStep.Failed("BUSY")
        val flow = newFlow()
        connectingSince = clock()
        activeFlow = flow
        mutableState.value = LinkState.Connecting
        val outcome = try {
            authorizer.authorize(null)
        } catch (e: CancellationException) {
            if (activeFlow == flow) { dropFlow(); mutableState.value = readState() }
            throw e
        }
        return step(outcome, flow)
    }

    /**
     * The consent screen of [flow] has answered. A result that does not belong to the connect that is waiting for it (that connect
     * was dropped, expired or replaced) is stale: it is ignored, and if it carries a grant for another account than the one connected,
     * that grant is revoked so Google and the app agree.
     *
     * **A result after the process died or the screen was recreated still connects.** The screen keeps the flow number it was given;
     * a new process knows no connect, but a flow that started less than [connectingExpiresMs] ago, was not dropped here, and meets a
     * phone with no newer connect under way, is the user's own consent coming back: it is taken up as the connect it was.
     */
    suspend fun resolved(data: Intent?, flow: Long): ConnectStep {
        val outcome = authorizer.fromResolution(data)
        val current = flow != 0L && flow == activeFlow && mutableState.value == LinkState.Connecting
        if (!current && !resumable(flow)) return withContext(NonCancellable) { stale(outcome) }
        if (!current) {
            activeFlow = flow
            connectingSince = clock()
            mutableState.value = LinkState.Connecting
        }
        return step(outcome, flow)
    }

    private fun resumable(flow: Long): Boolean {
        if (flow <= 0L || activeFlow != 0L || flow in dropped || mutableState.value != LinkState.Disconnected) return false
        val age = clock() - startedAt(flow)
        return age in -60_000L until connectingExpiresMs
    }

    private suspend fun stale(outcome: AuthOutcome): ConnectStep {
        if (outcome is AuthOutcome.Granted) {
            val account = outcome.email?.takeIf { it.isNotBlank() }
            val connected = index.account()
            when {
                // Another account's grant than the live connection: remove it.
                account != null && account != connected -> runCatching { withTimeoutOrNull(revokeTimeoutMs) { authorizer.revoke(account) } }
                // The same account as the live connection shares its grant: revoking would cut the connection off.
                account != null -> Unit
                // No name: with a live connection the token may belong to its grant, so only forget the cached token.
                connected != null -> runCatching { authorizer.clearToken(outcome.accessToken) }
                // No live connection: nothing to cut off, so remove the grant by its token.
                else -> runCatching { withTimeoutOrNull(revokeTimeoutMs) { authorizer.revokeToken(outcome.accessToken) } }
            }
        }
        return ConnectStep.Failed("STALE")
    }

    private suspend fun step(outcome: AuthOutcome, flow: Long): ConnectStep = when (outcome) {
        is AuthOutcome.NeedsResolution -> ConnectStep.Resolve(outcome.intentSender, flow)
        is AuthOutcome.Failed -> failed(outcome.code)
        // The grant exists from here on, so finishing (read the email, save it, or undo the grant) must not be cut short.
        is AuthOutcome.Granted -> withContext(NonCancellable) { finish(outcome) }
    }

    private suspend fun finish(granted: AuthOutcome.Granted): ConnectStep {
        var driveUnreachable = false
        val fromDrive = try {
            val about = withTimeoutOrNull(aboutTimeoutMs) { driveAbout(granted.accessToken) }
            if (about == null) driveUnreachable = true // timed out; an answer without an email is not a network problem
            about?.email
        } catch (e: DriveException) {
            // 401 means the token is no good: drop it. Any other failure falls back to the email in the authorization result.
            if (e.kind == DriveErrorKind.AUTH) {
                authorizer.clearToken(granted.accessToken)
                return failed("AUTH")
            }
            driveUnreachable = true
            null
        }
        val email = (fromDrive ?: granted.email)?.takeIf { it.isNotBlank() && it.length <= 320 }
        val account = granted.email?.takeIf { it.isNotBlank() && it.length <= 320 } ?: email
        if (email == null || account == null) {
            // No name to show or to revoke by. Drive being unreachable is a network problem, not a missing email.
            return undoGrant(null, granted.accessToken, if (driveUnreachable) "NETWORK" else "NO_EMAIL")
        }
        if (!index.connect(email, account)) return undoGrant(account, granted.accessToken, "STORAGE")
        dropFlow()
        mutableState.value = LinkState.Connected(email)
        return ConnectStep.Done
    }

    /** The connection could not be saved: remove the grant that was just given, so Google and the app agree. */
    private suspend fun undoGrant(account: String?, token: String, reason: String): ConnectStep {
        // By account when it is known, otherwise by the token itself: the grant must not outlive a connect the app has dropped.
        runCatching {
            withTimeoutOrNull(revokeTimeoutMs) { if (account != null) authorizer.revoke(account) else authorizer.revokeToken(token) }
        }
        index.wipe()
        return failed(reason)
    }

    private fun failed(reason: String): ConnectStep {
        dropFlow()
        mutableState.value = readState()
        return ConnectStep.Failed(reason)
    }

    /** A token for a background run. Never shows UI. */
    suspend fun backgroundAccess(): BackgroundAccess {
        if (!playServices()) {
            if (index.email() != null) index.recordRun("NO_PLAY_SERVICES")
            mutableState.value = LinkState.NoPlayServices
            return BackgroundAccess.NoPlayServices
        }
        val account = index.account() ?: return BackgroundAccess.NotConnected
        return when (val outcome = authorizer.authorize(account)) {
            is AuthOutcome.Granted -> BackgroundAccess.Token(outcome.accessToken)
            is AuthOutcome.NeedsResolution -> {
                index.recordRun("AUTH") // the intent is dropped: a worker cannot show the consent screen
                BackgroundAccess.NeedsUser
            }
            is AuthOutcome.Failed -> {
                index.recordRun(outcome.code)
                if (outcome.code == "AUTH") BackgroundAccess.NeedsUser else BackgroundAccess.NetworkProblem
            }
        }
    }

    /** Drive answered 401 for [token]: have Play services forget it, so the next run asks for a fresh one. */
    suspend fun tokenRefused(token: String) = authorizer.clearToken(token)

    /**
     * Disconnects. The local state goes first: backup work is cancelled and the index and Keystore key are wiped, so leaving the
     * screen, a crash or a dead network can never leave the app half connected. Then the grant is revoked, in a block that cannot be
     * cancelled and stops after the revoke timeout. If Google cannot be reached the result says so, and the user removes the
     * permission in their Google Account.
     */
    suspend fun disconnect(): DisconnectResult {
        val account = index.account()
        if (account != null) mutableState.value = LinkState.Disconnecting // before the wipe, so a refresh in between never sees "off"
        return withContext(NonCancellable) {
            cancelWork()
            // A backup run holds the lock. It was just cancelled, so it lets go quickly; if it does not, wipe anyway: a run that
            // outlives the wipe cannot write the index back (BackupIndex.update refuses once the record is gone).
            if (withTimeoutOrNull(lockWaitMs) { lock.withLock { index.wipe() } } == null) index.wipe()
            val revoked = if (account == null) true else try {
                withTimeoutOrNull(revokeTimeoutMs) { authorizer.revoke(account) } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            dropFlow()
            mutableState.value = readState()
            DisconnectResult(revoked)
        }
    }
}
