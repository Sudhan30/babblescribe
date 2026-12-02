package dev.sudharsana.babbleflow

import android.accounts.Account
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

/**
 * Google Identity Services `AuthorizationClient` with the single `drive.appdata` scope (ADR-008 section 2). No Credential Manager
 * sign in and no ID token. Play services holds the grant and the access token cache; this class keeps nothing and logs nothing.
 */
internal class GmsAuthorizer(context: Context, private val tokenRevoker: GoogleTokenRevoker = GoogleTokenRevoker()) : Authorizer {
    private val client = Identity.getAuthorizationClient(context.applicationContext)

    private fun request(accountEmail: String?) = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(SCOPE)))
        .apply { accountEmail?.let { setAccount(Account(it, "com.google")) } }
        .build()

    override suspend fun authorize(accountEmail: String?): AuthOutcome = try {
        outcome(client.authorize(request(accountEmail)).await())
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException) {
        AuthOutcome.Failed(codeFor(e.statusCode))
    } catch (_: Exception) {
        AuthOutcome.Failed("NETWORK")
    }

    override fun fromResolution(data: Intent?): AuthOutcome {
        if (data == null) return AuthOutcome.Failed("CANCELED")
        return try {
            outcome(client.getAuthorizationResultFromIntent(data))
        } catch (e: ApiException) {
            AuthOutcome.Failed(if (e.statusCode == CommonStatusCodes.CANCELED) "CANCELED" else codeFor(e.statusCode))
        } catch (_: Exception) {
            AuthOutcome.Failed("AUTH")
        }
    }

    private fun outcome(result: AuthorizationResult): AuthOutcome {
        if (result.hasResolution()) return AuthOutcome.NeedsResolution(result.pendingIntent!!.intentSender)
        val token = result.accessToken?.takeIf { it.isNotEmpty() } ?: return AuthOutcome.Failed("AUTH")
        if (SCOPE !in result.grantedScopes) return AuthOutcome.Failed("AUTH")
        return AuthOutcome.Granted(token, result.toGoogleSignInAccount()?.email)
    }

    override suspend fun revoke(accountEmail: String): Boolean = try {
        client.revokeAccess(RevokeAccessRequest.builder().setAccount(Account(accountEmail, "com.google")).setScopes(listOf(Scope(SCOPE))).build()).await()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    override suspend fun revokeToken(token: String): Boolean = tokenRevoker.revoke(token)

    override suspend fun clearToken(token: String) {
        try {
            client.clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: the next authorize asks Play services for a token again.
        }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"

        /** `NETWORK` for failures that a later try may fix, `AUTH` for everything that needs the user to connect again. */
        internal fun codeFor(statusCode: Int): String = when (statusCode) {
            CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT, CommonStatusCodes.INTERNAL_ERROR,
            CommonStatusCodes.API_NOT_CONNECTED, CommonStatusCodes.RECONNECTION_TIMED_OUT, CommonStatusCodes.RECONNECTION_TIMED_OUT_DURING_UPDATE -> "NETWORK"
            else -> "AUTH"
        }
    }
}
