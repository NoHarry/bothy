package cc.noharry.bothy.client.state

import java.util.prefs.Preferences as JavaPreferences

actual fun createPlatformPreferencesStorage(): PreferencesStorage = JvmPreferencesStorage()

internal fun createJvmPreferencesStorage(nodePath: String): PreferencesStorage = JvmPreferencesStorage(nodePath)

private class JvmPreferencesStorage(
    private val nodePath: String = DEFAULT_NODE_PATH,
) : PreferencesStorage {
    private val fallback = InMemoryPreferencesStorage()

    private fun node(): JavaPreferences? = runCatching {
        JavaPreferences.userRoot().node(nodePath)
    }.getOrNull()

    override fun getString(key: String): String? {
        val prefs = node() ?: return fallback.getString(key)
        return runCatching { readPossiblyChunked(prefs, key) }.getOrElse { fallback.getString(key) }
    }

    override fun putString(key: String, value: String) {
        val prefs = node()
        if (prefs != null) {
            runCatching {
                writePossiblyChunked(prefs, key, value)
                fallback.remove(key)
            }.onFailure { fallback.putString(key, value) }
        } else {
            fallback.putString(key, value)
        }
    }

    override fun getInt(key: String): Int? {
        val prefs = node() ?: return fallback.getInt(key)
        val raw = runCatching { prefs.get(key, null) }.getOrElse { return fallback.getInt(key) } ?: return null
        return raw.toIntOrNull()
    }

    override fun putInt(key: String, value: Int) {
        putString(key, value.toString())
    }

    override fun remove(key: String) {
        val prefs = node()
        if (prefs != null) {
            runCatching {
                val previousChunks = prefs.get(key + CHUNK_COUNT_SUFFIX, null)?.toIntOrNull() ?: 0
                prefs.remove(key)
                clearChunks(prefs, key, fromIndex = 0, count = previousChunks)
                prefs.remove(key + CHUNK_COUNT_SUFFIX)
                prefs.flush()
            }
        }
        fallback.remove(key)
    }

    private fun readPossiblyChunked(prefs: JavaPreferences, key: String): String? {
        val count = prefs.get(key + CHUNK_COUNT_SUFFIX, null)?.toIntOrNull()
        if (count != null && count > 0) {
            val builder = StringBuilder(count * CHUNK_SIZE)
            for (i in 0 until count) {
                val part = prefs.get("$key$CHUNK_ITEM_PREFIX$i", null) ?: return null
                builder.append(part)
            }
            return builder.toString()
        }
        return prefs.get(key, null)
    }

    private fun writePossiblyChunked(prefs: JavaPreferences, key: String, value: String) {
        val previousChunks = prefs.get(key + CHUNK_COUNT_SUFFIX, null)?.toIntOrNull() ?: 0
        if (value.length <= CHUNK_SIZE) {
            prefs.put(key, value)
            clearChunks(prefs, key, fromIndex = 0, count = previousChunks)
            prefs.remove(key + CHUNK_COUNT_SUFFIX)
        } else {
            val parts = value.chunked(CHUNK_SIZE)
            parts.forEachIndexed { index, chunk -> prefs.put("$key$CHUNK_ITEM_PREFIX$index", chunk) }
            prefs.put(key + CHUNK_COUNT_SUFFIX, parts.size.toString())
            prefs.remove(key)
            clearChunks(prefs, key, fromIndex = parts.size, count = previousChunks)
        }
        prefs.flush()
    }

    private fun clearChunks(prefs: JavaPreferences, key: String, fromIndex: Int, count: Int) {
        for (i in fromIndex until count) {
            prefs.remove("$key$CHUNK_ITEM_PREFIX$i")
        }
    }

    private companion object {
        const val DEFAULT_NODE_PATH = "cc/noharry/bothy/client"
        const val CHUNK_SIZE = 4096
        const val CHUNK_COUNT_SUFFIX = ".__chunks"
        const val CHUNK_ITEM_PREFIX = ".__chunk."
    }
}
