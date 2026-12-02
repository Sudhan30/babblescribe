package dev.sudharsana.babbleflow

import android.content.Context
import androidx.startup.Initializer

/**
 * Binds [PhoneOnly] to the preferences when the process starts, before any component, service or worker runs (androidx.startup runs
 * from a content provider, ahead of Application.onCreate). The gate also refuses every request while unbound, so a start path that
 * somehow skipped this still sends nothing.
 */
class PhoneOnlyInitializer : Initializer<Unit> {
    override fun create(context: Context) { PhoneOnly.install(context); LanguagePair.install(context) }
    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
