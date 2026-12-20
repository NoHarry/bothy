package cc.noharry.bothy.client.state

import android.content.Context
import android.content.SharedPreferences

/**
 * Holds the application [Context] used by [createPlatformPreferencesStorage] on Android.
 * Call [init] from `Application.onCreate()` or `MainActivity.onCreate()`.
 */
object AndroidPreferencesContext {
    private const val PREFS_NAME = "bothy_client_prefs"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    internal fun sharedPreferences(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

actual fun createPlatformPreferencesStorage(): PreferencesStorage = AndroidPreferencesStorage()

private class AndroidPreferencesStorage : PreferencesStorage {
    private val fallback = InMemoryPreferencesStorage()

    private fun prefs(): SharedPreferences? = AndroidPreferencesContext.sharedPreferences()

    override fun getString(key: String): String? {
        val sp = prefs()
        return if (sp != null) sp.getString(key, null) else fallback.getString(key)
    }

    override fun putString(key: String, value: String) {
        val sp = prefs()
        if (sp != null) {
            sp.edit().putString(key, value).apply()
            fallback.remove(key)
        } else {
            fallback.putString(key, value)
        }
    }

    override fun getInt(key: String): Int? {
        val sp = prefs() ?: return fallback.getInt(key)
        return if (sp.contains(key)) sp.getInt(key, 0) else null
    }

    override fun putInt(key: String, value: Int) {
        val sp = prefs()
        if (sp != null) {
            sp.edit().putInt(key, value).apply()
            fallback.remove(key)
        } else {
            fallback.putInt(key, value)
        }
    }

    override fun remove(key: String) {
        val sp = prefs()
        if (sp != null) sp.edit().remove(key).apply()
        fallback.remove(key)
    }
}
