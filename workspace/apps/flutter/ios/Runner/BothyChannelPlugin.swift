import BothyMobileCore
import Flutter
import Foundation
import UIKit

/// Embedded iOS KMP 1.0 plugin bridging Flutter's protocol, protocol_control, and device channels
/// to `BothyIosMobileBridge` (`IosAppServerHost` + `.flog` + `IosKeychainStore` + `CoreModelsPlugin`).
public final class BothyChannelPlugin: NSObject, FlutterPlugin {
  private static let protocolChannelName = "cc.noharry.bothy.mobile/protocol"
  private static let protocolControlChannelName = "cc.noharry.bothy.mobile/protocol_control"
  private static let deviceChannelName = "cc.noharry.bothy.mobile/device"
  private static let profileFolderName = "bothy-mobile-profile"
  private static let backgroundDrainTimeoutMs: Int64 = 4_500

  private static let sharedBridge: BothyIosMobileBridge = createSharedBridge()

  private let bridge: BothyIosMobileBridge
  private let protocolChannel: FlutterBasicMessageChannel
  private let protocolControlChannel: FlutterMethodChannel
  private var activeGeneration: Int64?

  private init(
    bridge: BothyIosMobileBridge,
    protocolChannel: FlutterBasicMessageChannel,
    protocolControlChannel: FlutterMethodChannel
  ) {
    self.bridge = bridge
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
      bridge: sharedBridge,
      protocolChannel: protocolChannel,
      protocolControlChannel: protocolControlChannel
    )
    registrar.addMethodCallDelegate(instance, channel: deviceChannel)
    instance.bindHandlers()
  }

  /// Drains active turns and closes `.flog`/`.lock` descriptors before iOS suspends (`0xdead10cc`).
  public static func prepareForBackground(application: UIApplication) {
    var taskId: UIBackgroundTaskIdentifier = .invalid
    taskId = application.beginBackgroundTask(withName: "bothy-flog-drain") {
      if taskId != .invalid {
        application.endBackgroundTask(taskId)
        taskId = .invalid
      }
    }
    sharedBridge.prepareForBackground(timeoutMillis: backgroundDrainTimeoutMs) { _ in
      DispatchQueue.main.async {
        if taskId != .invalid {
          application.endBackgroundTask(taskId)
          taskId = .invalid
        }
      }
    }
  }

  /// Re-opens turn admission after the iOS app returns to the foreground.
  public static func resumeFromBackground() {
    sharedBridge.resumeFromBackground()
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "getDeviceStatus":
      result(bridge.deviceStatus())
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func bindHandlers() {
    protocolControlChannel.setMethodCallHandler { [weak self] call, result in
      guard let self else {
        result(FlutterError(code: "DETACHED", message: "Plugin detached.", details: nil))
        return
      }
      self.handleControlCall(call, result: result)
    }
    protocolChannel.setMessageHandler { [weak self] message, reply in
      guard let self else {
        reply("error:detached")
        return
      }
      self.handleProtocolMessage(message, reply: reply)
    }
  }

  private func handleControlCall(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "connect":
      let gen = openBridgeConnection()
      activeGeneration = gen
      result(Int(gen))
    case "disconnect":
      let requestedGen = Self.extractGeneration(call.arguments)
      if let requestedGen, requestedGen != activeGeneration {
        result(false)
        return
      }
      let targetGen = requestedGen ?? activeGeneration ?? -1
      activeGeneration = nil
      result(bridge.disconnect(generation: targetGen))
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func openBridgeConnection() -> Int64 {
    var assignedGeneration: Int64 = 0
    assignedGeneration = bridge.connect(
      onFrame: { [weak self] frame in
        DispatchQueue.main.async {
          guard let self, self.activeGeneration == assignedGeneration else { return }
          self.protocolChannel.sendMessage(frame)
        }
      },
      onClosed: { [weak self] reason in
        DispatchQueue.main.async {
          guard let self, self.activeGeneration == assignedGeneration else { return }
          self.activeGeneration = nil
          self.protocolControlChannel.invokeMethod(
            "onDisconnected",
            arguments: ["generation": Int(assignedGeneration), "reason": reason]
          )
        }
      }
    )
    return assignedGeneration
  }

  private func handleProtocolMessage(_ message: Any?, reply: @escaping FlutterReply) {
    guard
      let frame = message as? String,
      !frame.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    else {
      reply("error:empty_frame")
      return
    }
    guard let gen = activeGeneration else {
      reply("error:not_connected")
      return
    }
    reply(bridge.sendFrame(generation: gen, frame: frame))
  }

  private static func extractGeneration(_ arguments: Any?) -> Int64? {
    if let number = arguments as? NSNumber {
      return number.int64Value
    }
    if let map = arguments as? [String: Any], let number = map["generation"] as? NSNumber {
      return number.int64Value
    }
    return nil
  }

  private static func createSharedBridge() -> BothyIosMobileBridge {
    let profileUrl = resolveExcludedProfileDirectory()
    #if targetEnvironment(simulator)
    let allowFallback = true
    #else
    let allowFallback = false
    #endif
    return BothyIosMobileBridge(
      profileRoot: profileUrl.path,
      keychainService: BothyIosMobileBridge.companion.DEFAULT_KEYCHAIN_SERVICE,
      keychainAccessGroup: nil,
      allowKeychainFallback: allowFallback
    )
  }

  private static func resolveExcludedProfileDirectory() -> URL {
    let fm = FileManager.default
    let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
      ?? fm.temporaryDirectory
    var profileUrl = base.appendingPathComponent(profileFolderName, isDirectory: true)
    try? fm.createDirectory(at: profileUrl, withIntermediateDirectories: true)
    var resourceValues = URLResourceValues()
    resourceValues.isExcludedFromBackup = true
    try? profileUrl.setResourceValues(resourceValues)
    return profileUrl
  }
}
