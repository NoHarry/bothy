package cc.noharry.agent.device.appserver

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.device.DeviceCalendarMcpProvider
import cc.noharry.agent.device.DeviceMediaMcpProvider
import cc.noharry.agent.device.DeviceNotificationMcpProvider
import cc.noharry.agent.device.R
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`device-tools`) exposing Android calendar, notification, and media
 * tool providers plus `deviceTools/list` and `deviceTools/setEnabled` extension routes.
 *
 * Manifest-discovered by `PluginDiscovery` when an app depends on both this module and `agent-app-server`.
 * Hosts bind the Android [Context] via [bindContext] before server start.
 */
@ExperimentalAppServerApi
object DeviceToolsPlugin : AppServerPlugin {
    override val pluginId: String = "device-tools"

    @Volatile
    private var boundContext: Context? = null

    @Volatile
    private var foregroundPackageSupplier: (Context) -> String? = { null }

    fun bindContext(context: Context, foregroundPackage: (Context) -> String? = { null }) {
        boundContext = context.applicationContext ?: context
        foregroundPackageSupplier = foregroundPackage
    }

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag(ServerFeatures.DEVICE_MEDIA)
        val ctx = boundContext ?: return
        registrar.addToolProvider(ToggleableToolProvider(ctx, DEVICE_CALENDAR_TOOL_SERVER, DeviceCalendarMcpProvider(ctx)))
        registrar.addToolProvider(
            ToggleableToolProvider(ctx, DEVICE_NOTIFICATIONS_TOOL_SERVER, DeviceNotificationMcpProvider(ctx, channelName = appLabel(ctx))),
        )
        val media = DeviceMediaMcpProvider(ctx, foregroundPackage = { foregroundPackageSupplier(ctx) })
        registrar.addToolProvider(ToggleableToolProvider(ctx, DEVICE_MEDIA_TOOL_SERVER, MediaToolHints(media)))
        registrar.addExtensionRoute(listRoute(ctx))
        registrar.addExtensionRoute(setEnabledRoute(ctx))
    }

    private fun listRoute(ctx: Context): ExtensionRoute = ExtensionRoute(
        method = DEVICE_TOOLS_LIST_METHOD,
        ownerId = pluginId,
    ) { _, _ ->
        val servers = listOf(
            DeviceToolServerStatus(
                id = DEVICE_CALENDAR_TOOL_SERVER,
                title = ctx.getString(R.string.device_tools_calendar),
                enabled = isDeviceToolServerEnabled(ctx, DEVICE_CALENDAR_TOOL_SERVER),
            ),
            DeviceToolServerStatus(
                id = DEVICE_NOTIFICATIONS_TOOL_SERVER,
                title = ctx.getString(R.string.device_tools_notifications),
                enabled = isDeviceToolServerEnabled(ctx, DEVICE_NOTIFICATIONS_TOOL_SERVER),
            ),
            DeviceToolServerStatus(
                id = DEVICE_MEDIA_TOOL_SERVER,
                title = ctx.getString(R.string.device_tools_media),
                enabled = isDeviceToolServerEnabled(ctx, DEVICE_MEDIA_TOOL_SERVER),
                notificationAccessGranted = DeviceMediaMcpProvider.notificationAccessGranted(ctx),
            ),
        )
        ProtocolJson.encodeToJsonElement(DeviceToolsListResult.serializer(), DeviceToolsListResult(servers))
    }

    private fun setEnabledRoute(ctx: Context): ExtensionRoute = ExtensionRoute(
        method = DEVICE_TOOLS_SET_ENABLED_METHOD,
        ownerId = pluginId,
    ) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(EnabledParams.serializer(), requireNotNull(raw))
        setDeviceToolServerEnabled(ctx, params.id, params.enabled)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    }
}

@ExperimentalAppServerApi
@Serializable
data class DeviceToolServerStatus(
    val id: String,
    val title: String,
    val enabled: Boolean,
    val notificationAccessGranted: Boolean? = null,
)

@ExperimentalAppServerApi
@Serializable
data class DeviceToolsListResult(val servers: List<DeviceToolServerStatus>)

@ExperimentalAppServerApi
fun isDeviceToolServerEnabled(context: Context, serverId: String): Boolean {
    val defaultEnabled = serverId == DEVICE_MEDIA_TOOL_SERVER
    val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getBoolean("enabled_$serverId", defaultEnabled)
}

@ExperimentalAppServerApi
fun setDeviceToolServerEnabled(context: Context, serverId: String, enabled: Boolean) {
    val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putBoolean("enabled_$serverId", enabled).apply()
}

private class ToggleableToolProvider(
    private val context: Context,
    private val serverId: String,
    private val delegate: ToolProvider,
) : ToolProvider {
    override val providerId: String = delegate.providerId
    override val displayName: String = delegate.displayName
    override val providerConcurrency: ProviderConcurrencyDeclaration = delegate.providerConcurrency

    override suspend fun listTools(): List<ToolDescriptor> =
        if (isDeviceToolServerEnabled(context, serverId)) delegate.listTools() else emptyList()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        if (!isDeviceToolServerEnabled(this.context, serverId)) {
            ToolCallResult(success = false, resultJson = """{"error":"Device tool server '$serverId' is disabled."}""")
        } else {
            delegate.callTool(toolName, argumentsJson, context)
        }
}

/** Whether a media volume call acts (`action != "get"`) vs reads (`action == "get"` -> `false`). */
internal fun mediaCallActs(tool: String, arguments: String): Boolean? =
    if (tool == MEDIA_VOLUME_TOOL && arguments.action() == READ_VOLUME) false else null

private fun String.action(): String? =
    (runCatching { Json.parseToJsonElement(this) }.getOrNull() as? JsonObject)?.get("action")
        ?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content

private const val MEDIA_VOLUME_TOOL = "media.volume"
private const val READ_VOLUME = "get"
private const val PREFS_NAME = "device_tools_config"

@ExperimentalAppServerApi
const val DEVICE_TOOLS_LIST_METHOD = "deviceTools/list"

@ExperimentalAppServerApi
const val DEVICE_TOOLS_SET_ENABLED_METHOD = "deviceTools/setEnabled"

/** The device's calendar tool server id (`device_calendar`). */
@ExperimentalAppServerApi
const val DEVICE_CALENDAR_TOOL_SERVER = "device_calendar"

/** The device's notifications tool server id (`device_notification`). */
@ExperimentalAppServerApi
const val DEVICE_NOTIFICATIONS_TOOL_SERVER = "device_notification"

/** The device's media tool server id (`device_media`). */
@ExperimentalAppServerApi
const val DEVICE_MEDIA_TOOL_SERVER = "device_media"

private fun appLabel(context: Context): String = context.applicationInfo.loadLabel(context.packageManager).toString()
