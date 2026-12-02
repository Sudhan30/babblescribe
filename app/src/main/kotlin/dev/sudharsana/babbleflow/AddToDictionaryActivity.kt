package dev.sudharsana.babbleflow

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.appearanceIsDark

/**
 * Receives Android's native PROCESS_TEXT action from compatible text editors and asks the user to confirm
 * the selected text before it joins the personal dictionary.
 */
class AddToDictionaryActivity : ComponentActivity() {
    private var selected by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (!accept(intent)) return
        setContent {
            // A ComponentActivity, not an AppCompat one: only this Compose content follows the Appearance choice; the window and system bars follow the phone.
            BabbleFlowTheme(appearanceIsDark(AppearanceMode.read(this))) {
                AddToDictionaryDialog(selected, onAdd = ::add, onDismiss = ::finish)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    /** Reads the selection from [source]. Closes the screen with a toast when there is nothing to add. */
    private fun accept(source: Intent?): Boolean {
        val text = source?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim().orEmpty()
        if (source?.action != Intent.ACTION_PROCESS_TEXT || text.isBlank()) {
            Toast.makeText(this, R.string.dictionary_no_text, Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        selected = text
        return true
    }

    private fun add(text: String) {
        val preferences = getSharedPreferences(Prefs.FILE, MODE_PRIVATE)
        val words = Dictionary.load(preferences)
        if (Dictionary.alreadyHas(words, text)) {
            Toast.makeText(this, R.string.dictionary_already, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        Dictionary.save(preferences, Dictionary.withSelectedText(words, text))
        Toast.makeText(this, R.string.dictionary_added, Toast.LENGTH_SHORT).show()
        finish()
    }
}
