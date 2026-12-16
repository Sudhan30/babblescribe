package dev.sudharsana.babbleflow

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

/**
 * A context whose preference files can refuse `commit()`, as a full disk does. A refused write still lands in memory, as it does on a phone, so a test
 * sees whether the code under test puts the previous text back. [refuse] is asked for the file name at every edit.
 */
internal class FlakyPrefsContext(base: Context, private val refuse: (String) -> Boolean) : ContextWrapper(base) {
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val real = super.getSharedPreferences(name, mode)
        return if (refuse(name)) RefusingPrefs(real) else real
    }

    override fun getApplicationContext(): Context = this

    private class RefusingPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor {
            val inner = real.edit()
            return object : SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = also { inner.putString(key, value) }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = also { inner.putStringSet(key, values) }
                override fun putInt(key: String?, value: Int) = also { inner.putInt(key, value) }
                override fun putLong(key: String?, value: Long) = also { inner.putLong(key, value) }
                override fun putFloat(key: String?, value: Float) = also { inner.putFloat(key, value) }
                override fun putBoolean(key: String?, value: Boolean) = also { inner.putBoolean(key, value) }
                override fun remove(key: String?) = also { inner.remove(key) }
                override fun clear() = also { inner.clear() }
                override fun commit(): Boolean { inner.commit(); return false }
                override fun apply() { inner.apply() }
            }
        }
    }
}
