@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject

/**
 * Narrow public facade exposed to `:bothy-tui` (the sole `:bothy-desktop-server` symbol permitted by
 * `checkDesktopBoundaries`) for embedded/broker connection, standalone server execution, and spec runs.
 */
class DesktopLauncher private constructor(
    internal val host: DesktopProfileHost,
) : AutoCloseable {
    /** Active client connection lease over either a shared per-workspace broker or an embedded host. */
    class ClientLease(
        val client: AppClient,
        val channel: MessageChannel,
        val label: String,
        val initializeResult: InitializeResult? = null,
        private val teardown: () -> Unit = {},
    ) : AutoCloseable {
        override fun close() {
            runCatching { client.close() }
            runCatching { channel.close() }
            runCatching { teardown() }
        }
    }

    fun openInProcessChannel(): MessageChannel = host.openInProcessChannel()

    fun openInProcessClient(
        scope: CoroutineScope,
        onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    ): AppClient = host.openInProcessClient(scope, onApprovalRequest)

    fun listenUnixSocket(path: Path): AutoCloseable = host.listenUnixSocket(path)

    override fun close() {
        host.close()
    }

    companion object {
        fun defaultSocket(): Path = DesktopConfigLoader.bothyHome().resolve("run").resolve("server.sock")

        fun runtimeVersion(): String = DesktopProfileHost.resolvedRuntimeVersion()

        fun effectiveApprovalMode(overrides: DesktopConfigOverrides = DesktopConfigOverrides()): ApprovalMode =
            DesktopConfigLoader.load(overrides).approvalMode

        suspend fun open(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            allowUnconfiguredModel: Boolean = true,
        ): DesktopLauncher = DesktopLauncher(
            DesktopProfileHost.openFromOverrides(overrides, allowUnconfiguredModel = allowUnconfiguredModel),
        )

        suspend fun connectInteractive(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            scope: CoroutineScope,
            onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
            allowUnconfiguredModel: Boolean = true,
        ): ClientLease = DesktopBrokerLauncher.connectOrStart(
            overrides = overrides,
            scope = scope,
            onApprovalRequest = onApprovalRequest,
            allowUnconfiguredModel = allowUnconfiguredModel,
        )

        suspend fun tryConnectRunningBroker(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            scope: CoroutineScope,
            onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
        ): ClientLease? = DesktopBrokerLauncher.tryConnectRunningBroker(
            overrides = overrides,
            scope = scope,
            onApprovalRequest = onApprovalRequest,
        )

        suspend fun serve(overrides: DesktopConfigOverrides, stdio: Boolean, socket: Path?) {
            serveDesktopAppServer(overrides, stdio, socket)
        }

        suspend fun serveAcp(overrides: DesktopConfigOverrides) {
            serveDesktopAcp(overrides)
        }

        suspend fun runSpec(raw: String): JsonObject =
            DesktopSpecRunner.execute(DesktopSpecRunner.parseSpec(raw)).resultJson
    }
}
