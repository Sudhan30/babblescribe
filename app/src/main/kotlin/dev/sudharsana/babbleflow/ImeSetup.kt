package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

/** Where the voice keyboard stands in Android's keyboard settings. */
enum class ImeStatus {
    OFF, ENABLED, CURRENT;

    companion object {
        /** [currentId] is the flattened component of the keyboard Android is using now, or null when unreadable. */
        fun of(enabled: Boolean, currentId: String?, ours: ComponentName): ImeStatus = when {
            !enabled -> OFF
            currentId != null && ComponentName.unflattenFromString(currentId) == ours -> CURRENT
            else -> ENABLED
        }
    }
}

/** Reads and opens the Android keyboard settings for the voice keyboard. It never changes them itself. */
internal object ImeSetup {
    fun component(c: Context) = ComponentName(c, VoiceKeyboardService::class.java)

    fun status(c: Context): ImeStatus = runCatching {
        val imm = c.getSystemService(InputMethodManager::class.java)
        val enabled = imm?.enabledInputMethodList?.any { it.packageName == c.packageName && it.serviceName == VoiceKeyboardService::class.java.name } == true
        if (!enabled) return ImeStatus.OFF
        ImeStatus.of(true, currentId(c, imm), component(c))
    }.getOrDefault(ImeStatus.OFF)

    private fun currentId(c: Context, imm: InputMethodManager?): String? {
        val fromSetting = runCatching { Settings.Secure.getString(c.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) }.getOrNull()
        if (!fromSetting.isNullOrBlank()) return fromSetting
        return if (Build.VERSION.SDK_INT >= 34) runCatching { imm?.currentInputMethodInfo?.id }.getOrNull() else null
    }

    /** Opens Android's list of keyboards, where the user switches BabbleScribe voice on. */
    fun openSettings(c: Context) = c.openSystem(Settings.ACTION_INPUT_METHOD_SETTINGS)

    /** Shows Android's keyboard picker. */
    fun showPicker(c: Context) {
        runCatching { c.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() }
            .onFailure { openSettings(c) }
    }

    /** The picker is a dialog that does not pause the activity, so changes are watched. Returns the unregister call. */
    fun observe(c: Context, onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        val resolver = c.contentResolver
        runCatching {
            resolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, observer)
            resolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, observer)
        }
        return { runCatching { resolver.unregisterContentObserver(observer) } }
    }
}
