package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Android 17 blocks traffic to home and office network addresses unless the app holds ACCESS_LOCAL_NETWORK
 * (a runtime permission shown to the user as "Nearby devices"). Only the pairing screens can ask, because the
 * dictation overlay and the sync worker have no window to show the prompt.
 */
internal object LocalNetworkAccess {
    /** API level where the permission exists and is enforced for apps that target it. */
    const val FIRST_ENFORCED_SDK = 37
    const val DENIED = "Allow Nearby devices for BabbleScribe in Settings so it can reach a server on your home network."

    /**
     * True when [host] is a literal or named address on the local network. Loopback and Tailscale names are left
     * out: loopback never leaves the phone and VPN traffic is not local traffic. Over-asking costs the user a prompt, so stay narrow.
     */
    fun isLocalHost(host: String): Boolean {
        val h = host.trim().lowercase().trim('[', ']').trimEnd('.')
        if (h.isEmpty() || h == "localhost" || h.endsWith(".localhost") || h.endsWith(".ts.net")) return false
        if (!PrivateNetwork.isPrivateHost(h)) return false
        return !(h == "::1" || h.startsWith("127."))
    }

    fun isLocalUrl(url: String): Boolean = url.trim().toHttpUrlOrNull()?.let { isLocalHost(it.host) } == true

    fun isMissing(context: Context, url: String, sdk: Int = Build.VERSION.SDK_INT): Boolean =
        sdk >= FIRST_ENFORCED_SDK && isLocalUrl(url) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
}

/**
 * Returns a function that runs `proceed` once the server at `url` is reachable: immediately when no permission
 * is needed, otherwise after the user grants it. On denial `denied` runs instead.
 */
@Composable internal fun rememberLocalNetworkGate(context: Context, denied: () -> Unit): (url: String, proceed: () -> Unit) -> Unit {
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val next = pending
        pending = null
        if (granted) next?.invoke() else denied()
    }
    return { url, proceed ->
        if (LocalNetworkAccess.isMissing(context, url)) {
            pending = proceed
            launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else proceed()
    }
}
