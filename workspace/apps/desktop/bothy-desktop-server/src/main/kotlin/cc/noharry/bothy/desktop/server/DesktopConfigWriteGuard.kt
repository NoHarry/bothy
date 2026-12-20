@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Policy telling [DesktopConfigLoader.writeMergedFromProfileConfigStore] which transient CLI overrides to keep off disk. */
internal data class DesktopConfigMergePolicy(
    val preserveDiskEndpoint: Boolean = false,
    val changedProviderIds: Set<String>? = null,
    val skipSyntheticMockProvider: Boolean = false,
    val preserveDiskApproval: Boolean = false,
    val preserveDiskSandbox: Boolean = false,
    val preserveDiskShell: Boolean = false,
    val preserveDiskPatch: Boolean = false,
    val preserveDiskReasoning: Boolean = false,
    val preserveDiskPlanMode: Boolean = false,
)

/**
 * Stateful read/write bridge between `ProfileConfigStore` and on-disk `~/.bothy/config.json` that prevents
 * transient CLI overrides (`--protocol`, `--model`, `--base-url`, `--api-key-env`, `--plan`, etc.) from
 * leaking onto disk when an unrelated runtime option is mutated during the session.
 */
internal class DesktopConfigWriteGuard(
    private val configFile: Path,
    private val baseConfig: DesktopHostConfig,
    private val overrides: DesktopConfigOverrides,
    private val envLookup: (String) -> String?,
) {
    private val lock = Any()
    private val initialMockCliOverride: Boolean =
        overrides.protocol.equals("mock", ignoreCase = true) ||
            overrides.model?.trim()?.lowercase()?.startsWith("mock/") == true

    private var endpointTransient: Boolean =
        overrides.protocol != null || overrides.model != null || overrides.baseUrl != null || overrides.apiKeyEnv != null
    private var approvalTransient: Boolean = overrides.approvalPolicy != null
    private var sandboxTransient: Boolean = overrides.sandboxMode != null
    private var shellTransient: Boolean = overrides.enableShellTools != null
    private var patchTransient: Boolean = overrides.enablePatchTool != null
    private var reasoningTransient: Boolean = overrides.reasoningEffort != null
    private var planModeTransient: Boolean = overrides.planMode != null

    private var lastSnapshot: JsonObject = buildBaselineSnapshot(baseConfig)

    fun readForProfileConfigStore(): ByteArray? {
        val bytes = DesktopConfigLoader.encodeForProfileConfigStore(configFile, baseConfig, overrides, envLookup)
            ?: return null
        synchronized(lock) {
            runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }
                .getOrNull()
                ?.let { lastSnapshot = it }
        }
        return bytes
    }

    fun writeFromProfileConfigStore(encodedBytes: ByteArray) {
        val snap = Json.parseToJsonElement(encodedBytes.decodeToString()).jsonObject
        val policy = synchronized(lock) {
            val prev = lastSnapshot
            updateTransientFlags(prev, snap)
            val changedProviders = computeChangedProviders(prev, snap)
            lastSnapshot = snap
            DesktopConfigMergePolicy(
                preserveDiskEndpoint = endpointTransient,
                changedProviderIds = changedProviders,
                skipSyntheticMockProvider = initialMockCliOverride,
                preserveDiskApproval = approvalTransient,
                preserveDiskSandbox = sandboxTransient,
                preserveDiskShell = shellTransient,
                preserveDiskPatch = patchTransient,
                preserveDiskReasoning = reasoningTransient,
                preserveDiskPlanMode = planModeTransient,
            )
        }
        DesktopConfigLoader.writeMergedFromProfileConfigStore(configFile, encodedBytes, policy)
    }

    private fun updateTransientFlags(prev: JsonObject, snap: JsonObject) {
        if (endpointFingerprint(prev) != endpointFingerprint(snap)) endpointTransient = false
        if (prev["approvalMode"] != snap["approvalMode"]) approvalTransient = false
        if (prev["sandboxMode"] != snap["sandboxMode"]) sandboxTransient = false
        if (prev["shellEnabled"] != snap["shellEnabled"]) shellTransient = false
        if (prev["fileEditEnabled"] != snap["fileEditEnabled"]) patchTransient = false
        if (prev["reasoningEffort"] != snap["reasoningEffort"]) reasoningTransient = false
        if (prev["planMode"] != snap["planMode"]) planModeTransient = false
    }

    private fun computeChangedProviders(prev: JsonObject, snap: JsonObject): Set<String> {
        val prevMap = (prev["providers"] as? JsonObject).orEmpty()
        val snapMap = (snap["providers"] as? JsonObject).orEmpty()
        return snapMap.entries
            .filter { (pid, el) -> prevMap[pid] != el }
            .mapTo(LinkedHashSet()) { it.key }
    }

    private fun endpointFingerprint(obj: JsonObject): List<String?> = listOf(
        obj["activeProviderId"]?.toString(),
        obj["model"]?.toString(),
        obj["baseUrl"]?.toString(),
        obj["wire"]?.toString(),
        obj["apiKey"]?.toString(),
        obj["headers"]?.toString(),
    )

    private fun buildBaselineSnapshot(cfg: DesktopHostConfig): JsonObject {
        val wire = DesktopConfigLoader.resolveEffectiveWire(cfg.model.protocol, cfg.model.api)
        val baseUrl = DesktopConfigLoader.resolveEffectiveBaseUrl(cfg.model.protocol, wire, cfg.model.baseUrl)
        return buildJsonObject {
            put("activeProviderId", DesktopConfigLoader.canonicalProviderKey(cfg.model.protocol))
            put("baseUrl", baseUrl)
            put("wire", wire)
            put("model", cfg.model.model)
            cfg.model.explicitApiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
            putJsonObject("headers") { cfg.model.headers.forEach { (k, v) -> put(k, v) } }
            put("approvalMode", cfg.approvalMode.name)
            put("sandboxMode", cfg.sandboxMode.name)
            put("shellEnabled", cfg.enableShellTools)
            put("fileEditEnabled", cfg.enablePatchTool)
            put("reasoningEffort", cfg.model.reasoningEffort?.let(::JsonPrimitive) ?: JsonNull)
            put("planMode", cfg.planMode)
            putJsonObject("providers") {
                cfg.providers.forEach { (pid, spec) ->
                    val pWire = DesktopConfigLoader.resolveEffectiveWire(spec.id, spec.api)
                    val pUrl = DesktopConfigLoader.resolveEffectiveBaseUrl(spec.id, pWire, spec.baseUrl)
                    putJsonObject(pid) {
                        put("baseUrl", pUrl)
                        put("wire", pWire)
                        put("model", spec.models.keys.firstOrNull() ?: DesktopConfigLoader.defaultModelFor(spec.id))
                        spec.apiKeyRaw?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
                        putJsonObject("headers") { spec.headers.forEach { (hk, hv) -> put(hk, hv) } }
                    }
                }
            }
        }
    }
}
