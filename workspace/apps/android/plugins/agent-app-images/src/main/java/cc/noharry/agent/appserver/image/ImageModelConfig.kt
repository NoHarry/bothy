package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelProblem
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

val ImageModelProblem.code: FindingCode
    get() = when (this) {
        ImageModelProblem.BASE_URL_SCHEME -> FindingCode.IMAGE_PROBLEM_BASE_URL_SCHEME
        ImageModelProblem.BASE_URL_PARTS -> FindingCode.IMAGE_PROBLEM_BASE_URL_PARTS
        ImageModelProblem.MODEL_WHITESPACE -> FindingCode.IMAGE_PROBLEM_MODEL_WHITESPACE
        ImageModelProblem.NO_MODEL -> FindingCode.IMAGE_PROBLEM_NO_MODEL
        ImageModelProblem.SIZE -> FindingCode.IMAGE_PROBLEM_SIZE
        ImageModelProblem.TIMEOUT -> FindingCode.IMAGE_PROBLEM_TIMEOUT
        ImageModelProblem.NO_KEY -> FindingCode.IMAGE_PROBLEM_NO_KEY
        ImageModelProblem.KEY_WHITESPACE -> FindingCode.IMAGE_PROBLEM_KEY_WHITESPACE
        ImageModelProblem.KEY_NOT_REMOVED -> FindingCode.IMAGE_PROBLEM_KEY_NOT_REMOVED
        ImageModelProblem.NOT_SAVED -> FindingCode.IMAGE_PROBLEM_NOT_SAVED
        ImageModelProblem.KEY_NOT_SAVED -> FindingCode.IMAGE_PROBLEM_KEY_NOT_SAVED
    }

fun loadImageModelConfig(context: Context): ImageModelConfig {
    val app = context.applicationContext ?: context
    val prefs = app.getSharedPreferences(IMAGE_MODEL_PREFS, Context.MODE_PRIVATE)
    val defaults = ImageModelConfig()
    return ImageModelConfig(
        enabled = prefs.getBoolean("enabled", defaults.enabled),
        baseUrl = prefs.getString("base_url", defaults.baseUrl) ?: defaults.baseUrl,
        model = prefs.getString("model", defaults.model) ?: defaults.model,
        size = prefs.getString("size", defaults.size) ?: defaults.size,
        timeoutMillis = prefs.getLong("timeout_ms", defaults.timeoutMillis),
        hasApiKey = loadImageModelKey(app).isNotEmpty(),
    )
}

internal fun saveImageModelConfig(
    context: Context,
    config: ImageModelConfig,
    replacementKey: String = "",
    clearKey: Boolean = false,
): ImageModelProblem? {
    val app = context.applicationContext ?: context
    val key = if (clearKey) "" else replacementKey.trim().ifEmpty { loadImageModelKey(app) }
    if (key.any(Char::isWhitespace)) return ImageModelProblem.KEY_WHITESPACE
    val saved = config.copy(
        baseUrl = config.baseUrl.trim().trimEnd('/'),
        model = config.model.trim(),
        size = config.size.trim(),
        hasApiKey = key.isNotEmpty(),
    )
    saved.validationProblem()?.let { return it }
    return try {
        val keyFile = File(app.noBackupFilesDir, IMAGE_MODEL_KEY_FILE)
        if (clearKey) {
            if (keyFile.exists() && !keyFile.delete()) return ImageModelProblem.KEY_NOT_REMOVED
        } else if (replacementKey.isNotBlank()) {
            app.noBackupFilesDir.mkdirs()
            keyFile.writeText(key, Charsets.UTF_8)
        }
        val committed = app.getSharedPreferences(IMAGE_MODEL_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", saved.enabled).putString("base_url", saved.baseUrl)
            .putString("model", saved.model).putString("size", saved.size)
            .putLong("timeout_ms", saved.timeoutMillis).commit()
        if (committed) null else ImageModelProblem.NOT_SAVED
    } catch (_: IOException) {
        ImageModelProblem.KEY_NOT_SAVED
    }
}

internal fun seedEmbeddedImageModel(context: Context, embedded: () -> Map<String, String>) {
    val app = context.applicationContext ?: context
    val prefs = app.getSharedPreferences(IMAGE_MODEL_PREFS, Context.MODE_PRIVATE)
    if (prefs.getBoolean(KEY_SEEDED, false)) return
    val values = embedded()
    val baseUrl = values[EMBEDDED_BASE_URL].orEmpty()
    val model = values[EMBEDDED_MODEL].orEmpty()
    val key = values[EMBEDDED_API_KEY].orEmpty()
    if (baseUrl.isBlank() || model.isBlank() || key.isBlank()) return
    val userConfigured = prefs.contains("base_url") || loadImageModelKey(app).isNotEmpty()
    if (!userConfigured) {
        val enabled = values[EMBEDDED_ENABLED]?.trim()?.lowercase() != "false"
        saveImageModelConfig(app, ImageModelConfig(enabled, baseUrl, model, values[EMBEDDED_SIZE].orEmpty()), replacementKey = key)
    }
    prefs.edit().putBoolean(KEY_SEEDED, true).apply()
}

internal fun loadImageModelKey(context: Context): String {
    val app = context.applicationContext ?: context
    return runCatching { File(app.noBackupFilesDir, IMAGE_MODEL_KEY_FILE).readText(Charsets.UTF_8).trim() }.getOrDefault("")
}

suspend fun fetchImageModels(context: Context, baseUrl: String): Result<List<String>> = withContext(Dispatchers.IO) {
    val key = loadImageModelKey(context)
    runCatching {
        val url = "${baseUrl.trim().trimEnd('/')}/models"
        val req = Request.Builder().url(url).apply {
            if (key.isNotEmpty()) header("Authorization", "Bearer $key")
        }.get().build()
        MODELS_HTTP_CLIENT.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${raw.take(200)}")
            val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return@use emptyList()
            (obj["data"] as? JsonArray).orEmpty().mapNotNull { item ->
                ((item as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            }.distinct().sorted()
        }
    }
}

private val MODELS_HTTP_CLIENT = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

private const val IMAGE_MODEL_PREFS = "app_server_image_model"
private const val IMAGE_MODEL_KEY_FILE = "image-model-api-key"
private const val KEY_SEEDED = "embedded_seeded"
private const val EMBEDDED_ENABLED = "IMAGE_MODEL_ENABLED"
private const val EMBEDDED_BASE_URL = "IMAGE_MODEL_BASE_URL"
private const val EMBEDDED_MODEL = "IMAGE_MODEL_NAME"
private const val EMBEDDED_API_KEY = "IMAGE_MODEL_API_KEY"
private const val EMBEDDED_SIZE = "IMAGE_MODEL_SIZE"

val IMAGE_MODEL_EMBEDDED_KEYS = setOf(EMBEDDED_ENABLED, EMBEDDED_BASE_URL, EMBEDDED_MODEL, EMBEDDED_API_KEY, EMBEDDED_SIZE)
