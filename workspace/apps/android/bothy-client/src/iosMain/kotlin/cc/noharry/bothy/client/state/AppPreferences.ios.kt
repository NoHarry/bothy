package cc.noharry.bothy.client.state

import platform.Foundation.NSUserDefaults

actual fun createPlatformPreferencesStorage(): PreferencesStorage = IosPreferencesStorage()

private class IosPreferencesStorage(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : PreferencesStorage {
    override fun getString(key: String): String? = defaults.stringForKey(key)

    override fun putString(key: String, value: String) {
        defaults.setObject(value, forKey = key)
    }

    override fun getInt(key: String): Int? {
        if (defaults.objectForKey(key) == null) return null
        return defaults.integerForKey(key).toInt()
    }

    override fun putInt(key: String, value: Int) {
        defaults.setInteger(value.toLong(), forKey = key)
    }

    override fun remove(key: String) {
        defaults.removeObjectForKey(key)
    }
}
