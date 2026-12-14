import Flutter
import Foundation

/// Phase 0 iOS stub plugin for the Bothy Mobile protocol and device channels.
///
/// Embedded iOS runtime support arrives with the Phase 3 KMP backend; until then, JSON-RPC requests
/// receive a structured `-32003` error and `getDeviceStatus` reports iOS capability flags.
public final class BothyChannelPlugin: NSObject, FlutterPlugin {
  private static let protocolChannelName = "cc.noharry.bothy.mobile/protocol"
  private static let deviceChannelName = "cc.noharry.bothy.mobile/device"
  private static let iosPendingCode = -32003
  private static let iosPendingMessage =
    "IOS_RUNTIME_PENDING: Embedded iOS runtime awaits Phase 3 KMP backend; " +
    "use Debug TCP transport for simulator UI testing."

  private let protocolChannel: FlutterBasicMessageChannel

  private init(protocolChannel: FlutterBasicMessageChannel) {
    self.protocolChannel = protocolChannel
    super.init()
  }

  public static func register(with registrar: FlutterPluginRegistrar) {
    let messenger = registrar.messenger()
    let protocolChannel = FlutterBasicMessageChannel(
      name: protocolChannelName,
      binaryMessenger: messenger,
      codec: FlutterStringCodec.sharedInstance()
    )
    let deviceChannel = FlutterMethodChannel(
      name: deviceChannelName,
      binaryMessenger: messenger
    )
    let instance = BothyChannelPlugin(protocolChannel: protocolChannel)
    registrar.addMethodCallDelegate(instance, channel: deviceChannel)
    protocolChannel.setMessageHandler { [weak instance] message, reply in
      reply("ok")
      guard let frame = message as? String else { return }
      instance?.handleProtocolFrame(frame)
    }
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "getDeviceStatus":
      result([
        "platform": "ios",
        "androidUseSupported": false,
        "deviceToolsSupported": false,
      ])
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func handleProtocolFrame(_ frame: String) {
    guard
      let data = frame.data(using: .utf8),
      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let id = json["id"],
      !(id is NSNull)
    else {
      return
    }
    let errorPayload: [String: Any] = [
      "id": id,
      "error": [
        "code": Self.iosPendingCode,
        "message": Self.iosPendingMessage,
      ],
    ]
    guard
      let responseData = try? JSONSerialization.data(withJSONObject: errorPayload),
      let responseText = String(data: responseData, encoding: .utf8)
    else {
      return
    }
    DispatchQueue.main.async { [weak self] in
      self?.protocolChannel.sendMessage(responseText)
    }
  }
}
