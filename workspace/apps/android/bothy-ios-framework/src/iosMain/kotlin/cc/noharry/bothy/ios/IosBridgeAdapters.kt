package cc.noharry.bothy.ios

import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.DeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.client.transport.InProcessJsonRpcTransport
import cc.noharry.bothy.client.transport.NoOpDeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.TcpLineTransport
import cc.noharry.bothy.mobile.core.ios.BothyIosMobileBridge

internal fun createIosTransport(
    bridge: BothyIosMobileBridge,
    preferences: AppPreferences,
): BothyTransport {
    val snapshot = preferences.current
    return if (snapshot.transportKind == TransportKind.TCP) {
        TcpLineTransport(host = snapshot.tcpHost, port = snapshot.tcpPort)
    } else {
        InProcessJsonRpcTransport.fromChannelFactory { bridge.openInProcessChannel() }
    }
}

internal fun createIosDeviceBridge(): DeviceCapabilitiesBridge =
    NoOpDeviceCapabilitiesBridge(
        defaultStatus = DeviceStatus(
            platform = "ios",
            embeddedRuntime = true,
            androidUseSupported = false,
            deviceToolsSupported = false,
        ),
    )
