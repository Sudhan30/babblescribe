package dev.sudharsana.babbleflow

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Where https://babblescribe.com/connect/openrouter lands when the browser hands the sign in redirect to the app (an App Link, ADR 0014). It has no screen.
 *
 * This activity is exported, so any app can start it with any address. It therefore does nothing until [OpenRouterSignIn.complete] has checked that the
 * address is the callback, that a sign in this process started is waiting and under 15 minutes old and not waiting for an Auth Tab result (which this path cannot carry). With no sign in
 * waiting (Android closed the app) it opens the app and the editor says "Sign in again". It never logs or shows the code, never returns anything to the
 * caller and never saves the key: the key only fills the editor, and the user still taps Save.
 */
class ConnectReturnActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawBehindSystemBars()
        val address = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.dataString
        // Taken before the sign in is used up: the setup that started it names the screen to bring forward.
        val opener = BrowserPanel.session?.opener
        lifecycleScope.launch {
            val outcome = OpenRouterSignIn.complete(this@ConnectReturnActivity, address, ReturnSource.AppLink)
            when (outcome) {
                // A refused or foreign link opens nothing: another app must not be able to pull the editor forward by sending links.
                SignInOutcome.Ignored -> Unit
                SignInOutcome.Key -> forward(opener)
                SignInOutcome.Again -> {
                    Toast.makeText(this@ConnectReturnActivity, R.string.sign_in_again, Toast.LENGTH_LONG).show()
                    forward(null)
                }
                SignInOutcome.PhoneOnly -> {
                    Toast.makeText(this@ConnectReturnActivity, R.string.key_check_phone_only, Toast.LENGTH_LONG).show()
                    forward(opener)
                }
                SignInOutcome.Cancelled, is SignInOutcome.Failed -> {
                    Toast.makeText(this@ConnectReturnActivity, R.string.sign_in_failed, Toast.LENGTH_LONG).show()
                    forward(opener)
                }
            }
            finish()
        }
    }

    /** Brings the editor's screen forward (NEW_TASK so it lands in the app's own task, CLEAR_TOP with SINGLE_TOP: no second copy, and the browser panel closes), or the app's main screen. */
    private fun forward(opener: Class<out android.app.Activity>?) {
        startActivity(Intent(this, opener ?: MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}
