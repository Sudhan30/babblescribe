package dev.sudharsana.babbleflow

import androidx.appcompat.app.AppCompatDelegate
import org.junit.rules.ExternalResource

/** AppCompat keeps its default night mode in a static. A test that sets an Appearance choice must not leak it into the next test. */
class NightModeReset : ExternalResource() {
    override fun before() = AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    override fun after() = AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
}
