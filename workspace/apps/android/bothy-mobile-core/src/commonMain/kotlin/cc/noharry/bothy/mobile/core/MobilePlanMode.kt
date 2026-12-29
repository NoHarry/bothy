package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolPromptDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolResourceDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Pure-KMP read-only Plan Mode policy for Bothy Mobile across Android, iOS, and JVM hosts.
 *
 * When Plan Mode is active, blocks mutating device, screen, calendar, notification, media, memory-write,
 * file-edit, shell, and transaction tools with [ERROR_CODE] while allowing read-only inspection,
 * `ask_user`, `update_todo`, `web_fetch`, and read-only memory context.
 */
object MobilePlanMode {
    const val ERROR_CODE: String = "PLAN_MODE_READ_ONLY"
    const val CONTEXT_NAMESPACE: String = "mobile-plan-mode"

    private val ALWAYS_ALLOWED_TOOLS: Set<String> = setOf(
        MobileAskUserToolProvider.TOOL_ASK_USER,
        MobileTodoToolProvider.TOOL_UPDATE_TODO,
        MobileWebToolProvider.TOOL_WEB_FETCH,
        VirtualWorkspaceToolProvider.TOOL_LIST_DIR,
        VirtualWorkspaceToolProvider.TOOL_READ_FILE,
        VirtualWorkspaceToolProvider.TOOL_GREP,
        "web_search",
        "android_observe",
        "calendar.search_events",
        "notification.list",
        "media.status",
        "show_html",
        "present_offer",
        "show_offer",
        "show_cards",
    )

    private val ALWAYS_BLOCKED_TOOLS: Set<String> = setOf(
        "android_action",
        "calendar.create_event",
        "notification.create",
        "media.control",
        "media.play_from_search",
        "user_memory",
        "remember_about_user",
        "forget_about_user",
        "memory_write",
        "memory_delete",
        "write_file",
        "edit_file",
        "apply_patch",
        "patch_file",
        "delete_file",
        "create_file",
        "move_file",
        "rename_file",
        "replace_in_file",
        "write_stdin",
        "exec_command",
        "run_command",
        "shell",
        "bash",
    )

    private val MUTATING_VERBS: Set<String> = setOf(
        "create", "delete", "remove", "write", "edit", "patch", "update",
        "post", "send", "set", "put", "action", "control", "play", "tap", "click", "type",
    )

    fun instructions(): String =
        "Plan Mode is ACTIVE (read-only). Inspect read-only, use ask_user for clarifications, track steps with " +
            "update_todo, and present a clear structured plan for user approval before executing device actions, " +
            "edits, or orders. Mutating device, screen, calendar, notification, media, memory-write, file, and " +
            "transaction tools are disabled until Plan Mode is turned off."

    fun rejectionMessage(toolName: String): String =
        "Plan Mode is active: '$toolName' is blocked in read-only mode. Explore read-only and present a structured " +
            "plan for user approval before executing mutating actions."

    fun isAllowedInPlanMode(
        toolName: String,
        argumentsJson: String = "{}",
        toolRisk: RuntimeEffectKind = RuntimeEffectKind.UNKNOWN,
    ): Boolean {
        val short = toolName.substringAfterLast("__").trim().lowercase()
        if (short.isEmpty()) return false
        if (short in ALWAYS_ALLOWED_TOOLS) return true
        if (short == MEDIA_VOLUME_TOOL) return isMediaVolumeReadOnly(argumentsJson)
        if (short in ALWAYS_BLOCKED_TOOLS) return false
        if (isTransactionTool(toolName)) return false
        if (toolRisk == RuntimeEffectKind.MUTATING || toolRisk == RuntimeEffectKind.CONTROL) return false
        if (toolRisk == RuntimeEffectKind.READ_ONLY) return true
        return !hasMutatingVerb(short)
    }

    fun asContextContributor(planModeSupplier: () -> Boolean): ContextContributor = ContextContributor { request ->
        if (!planModeSupplier()) return@ContextContributor null
        val text = instructions().take(request.maxChars)
        if (text.isBlank()) null else ContextContribution(namespace = CONTEXT_NAMESPACE, systemBlocks = listOf(text))
    }

    internal fun rejectionResult(toolName: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", ERROR_CODE)
            put("message", rejectionMessage(toolName))
        }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    private fun isMediaVolumeReadOnly(argumentsJson: String): Boolean {
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return false
        val action = (obj["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        return action == "get"
    }

    private fun hasMutatingVerb(shortLower: String): Boolean {
        val tokens = shortLower.split('.', '_', '-').filter { it.isNotEmpty() }
        return tokens.any { it in MUTATING_VERBS }
    }

    private const val MEDIA_VOLUME_TOOL: String = "media.volume"
}

/** Wraps a [ToolProvider] to enforce [MobilePlanMode] fail-closed whenever [isPlanModeActive] returns `true`. */
class MobilePlanModeToolProvider(
    private val delegate: ToolProvider,
    private val isPlanModeActive: () -> Boolean,
) : ToolProvider {
    override val providerId: String get() = delegate.providerId
    override val displayName: String get() = delegate.displayName
    override val providerConcurrency: ProviderConcurrencyDeclaration get() = delegate.providerConcurrency

    private var cachedEffects: Map<String, RuntimeEffectKind> = emptyMap()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        delegate.initialize(context)

    override suspend fun listTools(): List<ToolDescriptor> = delegate.listTools().also { descriptors ->
        cachedEffects = descriptors.associate { it.name to parseEffectKind(it.effectKind) }
    }

    override suspend fun listResources(): List<ToolResourceDescriptor> = delegate.listResources()

    override suspend fun listPrompts(): List<ToolPromptDescriptor> = delegate.listPrompts()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (isPlanModeActive()) {
            val risk = cachedEffects[toolName] ?: RuntimeEffectKind.UNKNOWN
            if (!MobilePlanMode.isAllowedInPlanMode(toolName, argumentsJson, risk)) {
                return MobilePlanMode.rejectionResult(toolName)
            }
        }
        return delegate.callTool(toolName, argumentsJson, context)
    }

    private fun parseEffectKind(raw: String): RuntimeEffectKind = when (raw.trim().uppercase()) {
        "READ_ONLY" -> RuntimeEffectKind.READ_ONLY
        "MUTATING" -> RuntimeEffectKind.MUTATING
        "CONTROL" -> RuntimeEffectKind.CONTROL
        else -> RuntimeEffectKind.UNKNOWN
    }
}

/** Wraps an [AppServerPlugin] so every [ToolProvider] it registers enforces [MobilePlanMode]. */
class MobilePlanModePlugin(
    private val delegate: AppServerPlugin,
    private val isPlanModeActive: () -> Boolean,
) : AppServerPlugin {
    override val pluginId: String get() = delegate.pluginId
    override val trustedPublisher: String? get() = delegate.trustedPublisher
    override val isSigned: Boolean get() = delegate.isSigned

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        val wrapped = object : PluginRegistrar {
            override fun addToolProvider(provider: ToolProvider) =
                registrar.addToolProvider(MobilePlanModeToolProvider(provider, isPlanModeActive))

            override fun addCompletionHook(hook: CompletionHook) = registrar.addCompletionHook(hook)
            override fun addCompletionHookFactory(factory: () -> CompletionHook) =
                registrar.addCompletionHookFactory(factory)

            override fun addContextContributor(contributor: ContextContributor) =
                registrar.addContextContributor(contributor)

            override fun setCompactionStrategy(strategy: CompactionStrategy) =
                registrar.setCompactionStrategy(strategy)

            override fun addExtensionRoute(route: ExtensionRoute) = registrar.addExtensionRoute(route)
            override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) = registrar.addTurnLifecycleHook(hook)
            override fun addFeatureFlag(feature: String) = registrar.addFeatureFlag(feature)
        }
        delegate.register(wrapped, runtimeBridge)
    }

    override suspend fun onShutdown() = delegate.onShutdown()
}
