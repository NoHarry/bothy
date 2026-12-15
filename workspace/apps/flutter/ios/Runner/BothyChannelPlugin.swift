import Flutter
import Foundation

/// Phase 0 iOS stub plugin for the Bothy Mobile protocol, protocol_control, and device channels.
///
/// Embedded iOS runtime support arrives with the Phase 3 KMP backend; until then, JSON-RPC requests
/// receive a structured `-32003` error (`IOS_RUNTIME_PENDING`, non-retryable), `protocol_control`
/// returns monotonically increasing connection generations matching Android's contract, and
/// `getDeviceStatus` reports iOS capability flags.
public final class BothyChannelPlugin: NSObject, FlutterPlugin {
  private static let protocolChannelName = "cc.noharry.bothy.mobile/protocol"
  private static let protocolControlChannelName = "cc.noharry.bothy.mobile/protocol_control"
  private static let deviceChannelName = "cc.noharry.bothy.mobile/device"
  private static let iosPendingCode = -32003
  private static let iosPendingErrorCode = "IOS_RUNTIME_PENDING"
  private static let iosPendingMessage =
    "IOS_RUNTIME_PENDING: Embedded iOS runtime awaits Phase 3 KMP backend; " +
    "use Debug TCP transport for simulator UI testing."

  private let protocolChannel: FlutterBasicMessageChannel
  private let protocolControlChannel: FlutterMethodChannel
  private var generationCounter: Int = 0
  private var activeGeneration: Int?

  private init(
    protocolChannel: FlutterBasicMessageChannel,
    protocolControlChannel: FlutterMethodChannel
  ) {
    self.protocolChannel = protocolChannel
    self.protocolControlChannel = protocolControlChannel
    super.init()
  }

  public static func register(with registrar: FlutterPluginRegistrar) {
    let messenger = registrar.messenger()
    let protocolChannel = FlutterBasicMessageChannel(
      name: protocolChannelName,
      binaryMessenger: messenger,
      codec: FlutterStringCodec.sharedInstance()
    )
    let protocolControlChannel = FlutterMethodChannel(
      name: protocolControlChannelName,
      binaryMessenger: messenger
    )
    let deviceChannel = FlutterMethodChannel(
      name: deviceChannelName,
      binaryMessenger: messenger
    )
    let instance = BothyChannelPlugin(
      protocolChannel: protocolChannel,
      protocolControlChannel: protocolControlChannel
    )
    registrar.addMethodCallDelegate(instance, channel: deviceChannel)
    protocolControlChannel.setMethodCallHandler { [weak instance] call, result in
      guard let instance else {
        result(FlutterError(code: "DETACHED", message: "Plugin detached.", details: nil))
        return
      }
      instance.handleControlCall(call, result: result)
    }
    protocolChannel.setMessageHandler { [weak instance] message, reply in
      guard let instance else {
        reply("error:detached")
        return
      }
      guard
        let frame = message as? String,
        !frame.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      else {
        reply("error:empty_frame")
        return
      }
      guard instance.activeGeneration != nil else {
        reply("error:not_connected")
        return
      }
      reply("ok")
      instance.handleProtocolFrame(frame)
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

  private func handleControlCall(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "connect":
      generationCounter += 1
      activeGeneration = generationCounter
      result(generationCounter)
    case "disconnect":
      let requestedGen = Self.extractGeneration(call.arguments)
      if let requestedGen, requestedGen != activeGeneration {
        result(false)
        return
      }
      activeGeneration = nil
      result(true)
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private static func extractGeneration(_ arguments: Any?) -> Int? {
    if let number = arguments as? NSNumber {
      return number.intValue
    }
    if let map = arguments as? [String: Any], let number = map["generation"] as? NSNumber {
      return number.intValue
    }
    return nil
  }

  private func handleProtocolFrame(_ frame: String) {
    guard
      let frameGeneration = activeGeneration,
      let data = frame.data(using: .utf8),
      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let method = json["method"] as? String,
      !method.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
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
        "data": [
          "code": Self.iosPendingErrorCode,
          "retryable": false,
        ],
      ],
    ]
    guard
      let responseData = try? JSONSerialization.data(withJSONObject: errorPayload),
      let responseText = String(data: responseData, encoding: .utf8)
    else {
      return
    }
    DispatchQueue.main.async { [weak self] in
      guard let self, self.activeGeneration == frameGeneration else { return }
      self.protocolChannel.sendMessage(responseText)
    }
  }
}
