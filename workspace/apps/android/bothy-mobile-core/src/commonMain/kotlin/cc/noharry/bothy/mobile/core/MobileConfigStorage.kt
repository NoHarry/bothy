package cc.noharry.bothy.mobile.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Platform secret storage contract (Apple Keychain on iOS, app-private no-backup credentials on Android). */
interface MobileSecretStore {
    fun getString(account: String): String?
    fun putString(account: String, value: String)
    fun delete(account: String)
}

/** Platform config byte storage contract for non-secret `mobile-config.json`. */
interface MobileRawFileStore {
    suspend fun readBytes(): ByteArray?
    suspend fun writeBytes(bytes: ByteArray)
}

/**
 * Bridges `AppServerConfig.configFileReader` / `configFileWriter` with secret isolation:
 * strips `apiKey` fields from JSON before writing to disk, persists them in [secretStore], and
 * re-hydrates them in memory when reading back into `ProfileConfigStore`.
 */
class MobileConfigPersistence(
    private val fileStore: MobileRawFileStore,
    private val secretStore: MobileSecretStore,
) {
    suspend fun readConfigBytes(): ByteArray? {
        val raw = fileStore.readBytes() ?: return null
        val root = runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull() ?: return raw
        val hydrated = hydrateSecrets(root)
        return hydrated.toString().encodeToByteArray()
    }

    suspend fun writeConfigBytes(bytes: ByteArray) {
        val root = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
        if (root == null) {
            fileStore.writeBytes(bytes)
            return
        }
        val stripped = stripAndStoreSecrets(root)
        fileStore.writeBytes(stripped.toString().encodeToByteArray())
    }

    private fun stripAndStoreSecrets(root: JsonObject): JsonObject {
        val activeKey = (root[KEY_API_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        persistSecret(ACCOUNT_ACTIVE_KEY, activeKey)
        val providersObj = root[KEY_PROVIDERS] as? JsonObject
        val strippedProviders = providersObj?.let { providers ->
            buildJsonObject {
                providers.forEach { (id, elem) ->
                    val entry = elem as? JsonObject
                    if (entry != null) {
                        val key = (entry[KEY_API_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                        persistSecret(providerKeyAccount(id), key)
                        put(id, JsonObject(entry.filterKeys { it != KEY_API_KEY }))
                    } else {
                        put(id, elem)
                    }
                }
            }
        }
        return buildJsonObject {
            root.forEach { (k, v) ->
                when (k) {
                    KEY_API_KEY -> Unit
                    KEY_PROVIDERS -> strippedProviders?.let { put(KEY_PROVIDERS, it) }
                    else -> put(k, v)
                }
            }
        }
    }

    private fun hydrateSecrets(root: JsonObject): JsonObject {
        val activeKey = secretStore.getString(ACCOUNT_ACTIVE_KEY)
        val providersObj = root[KEY_PROVIDERS] as? JsonObject
        val hydratedProviders = providersObj?.let { providers ->
            buildJsonObject {
                providers.forEach { (id, elem) ->
                    val entry = elem as? JsonObject
                    if (entry != null) {
                        val saved = secretStore.getString(providerKeyAccount(id))
                        put(
                            id,
                            buildJsonObject {
                                entry.forEach { (ek, ev) -> put(ek, ev) }
                                if (!saved.isNullOrBlank()) put(KEY_API_KEY, saved)
                            },
                        )
                    } else {
                        put(id, elem)
                    }
                }
            }
        }
        return buildJsonObject {
            root.forEach { (k, v) ->
                if (k == KEY_PROVIDERS && hydratedProviders != null) {
                    put(KEY_PROVIDERS, hydratedProviders)
                } else {
                    put(k, v)
                }
            }
            if (!activeKey.isNullOrBlank()) put(KEY_API_KEY, activeKey)
        }
    }

    private fun persistSecret(account: String, value: String?) {
        if (value.isNullOrBlank()) secretStore.delete(account) else secretStore.putString(account, value)
    }

    private companion object {
        const val KEY_API_KEY = "apiKey"
        const val KEY_PROVIDERS = "providers"
        const val ACCOUNT_ACTIVE_KEY = "bothy.mobile.active.apiKey"
        fun providerKeyAccount(id: String): String = "bothy.mobile.provider.${id.trim().lowercase()}.apiKey"
    }
}
