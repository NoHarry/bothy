import BothyMobileCore
import Foundation
import Testing
import UIKit
@testable import Runner

struct RunnerTests {

  @Test func iosEmbeddedKmpRuntimeProtocolV3EndToEnd() async throws {
    let tempDir = FileManager.default.temporaryDirectory
      .appendingPathComponent("bothy-ios-e2e-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tempDir) }

    let bridge = BothyIosMobileBridge(
      profileRoot: tempDir.path,
      keychainService: "cc.noharry.bothy.mobile.test.\(UUID().uuidString)",
      keychainAccessGroup: nil,
      allowKeychainFallback: true
    )
    let collector = FrameCollector()
    let gen = bridge.connect(onFrame: collector.push, onClosed: { _ in })

    var caughtError: Error?
    do {
      try await verifyHandshakeAndConfig(bridge: bridge, gen: gen, collector: collector)
      try await verifySessionMemoryAndLifecycle(
        bridge: bridge, gen: gen, collector: collector, profileDir: tempDir
      )
    } catch {
      caughtError = error
    }
    _ = bridge.disconnect(generation: gen)
    try? await bridge.shutdown()
    if let caughtError { throw caughtError }
  }

  private func verifyHandshakeAndConfig(
    bridge: BothyIosMobileBridge,
    gen: Int64,
    collector: FrameCollector
  ) async throws {
    let initResp = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 1, method: "initialize",
      params: ["clientName": "bothy-ios-test", "clientVersion": "1.0.0"]
    )
    #expect((initResp["protocolVersion"] as? Int) == 3)
    #expect((initResp["features"] as? [String] ?? []).contains("mobile"))
    #expect(bridge.sendFrame(generation: gen, frame: #"{"method":"initialized","params":{}}"#) == "ok")

    let servicesResp = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 2, method: "services/list", params: [:]
    )
    #expect((servicesResp["services"] as? [[String: Any]] ?? []).count >= 20)

    let effortResp = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 3, method: "config/setOption",
      params: ["key": "reasoningEffort", "value": "high"]
    )
    #expect((effortResp["reasoningEffort"] as? String) == "high")

    let modeResp = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 4, method: "config/setOption",
      params: ["key": "approvalMode", "value": "APPROVE_ALL"]
    )
    #expect((modeResp["approvalMode"] as? String) == "APPROVE_ALL")
  }

  private func verifySessionMemoryAndLifecycle(
    bridge: BothyIosMobileBridge,
    gen: Int64,
    collector: FrameCollector,
    profileDir: URL
  ) async throws {
    let created = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 5, method: "session/create",
      params: ["title": "iOS Simulator Smoke"]
    )
    let sessionId = try #require(created["sessionId"] as? String)
    #expect(!sessionId.isEmpty)

    let listed = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 6, method: "session/list", params: [:]
    )
    #expect((listed["items"] as? [[String: Any]] ?? []).contains { ($0["sessionId"] as? String) == sessionId })

    _ = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 7, method: "memory/write",
      params: ["category": "IDENTITY", "content": "Prefer concise replies on iOS"]
    )
    let memRead = try await rpc(
      bridge: bridge, gen: gen, collector: collector, id: 8, method: "memory/read", params: [:]
    )
    let memories = memRead["memories"] as? [[String: Any]] ?? []
    #expect(memories.contains { ($0["content"] as? String)?.contains("concise replies") == true })

    verifyPlatformStatusAndFlogStorage(bridge: bridge, profileDir: profileDir)
    let drained = await withCheckedContinuation { cont in
      bridge.prepareForBackground(timeoutMillis: 4_000) { ok in cont.resume(returning: ok.boolValue) }
    }
    #expect(drained)
    bridge.resumeFromBackground()
  }

  private func verifyPlatformStatusAndFlogStorage(bridge: BothyIosMobileBridge, profileDir: URL) {
    let status = bridge.deviceStatus()
    #expect((status["platform"] as? String) == "ios")
    #expect((status["androidUseSupported"] as? Bool) == false)
    #expect((status["deviceToolsSupported"] as? Bool) == false)
    #expect((status["embeddedRuntime"] as? Bool) == true)

    let allFiles = (FileManager.default.enumerator(atPath: profileDir.path)?.allObjects as? [String]) ?? []
    #expect(allFiles.contains { $0.hasSuffix(".flog") })
    #expect(!allFiles.contains { $0.hasSuffix("log.db") })
  }

  private func rpc(
    bridge: BothyIosMobileBridge,
    gen: Int64,
    collector: FrameCollector,
    id: Int,
    method: String,
    params: [String: Any]
  ) async throws -> [String: Any] {
    let data = try JSONSerialization.data(withJSONObject: ["id": id, "method": method, "params": params])
    let frame = String(decoding: data, as: UTF8.self)
    #expect(bridge.sendFrame(generation: gen, frame: frame) == "ok")
    let raw = try await collector.waitForResponse(id: id, timeoutSeconds: 10)
    if let err = raw["error"] {
      Issue.record("RPC \(method) returned error: \(err)")
      throw NSError(domain: "RunnerTests", code: 1, userInfo: ["error": "\(err)"])
    }
    return (raw["result"] as? [String: Any]) ?? [:]
  }
}

private final class FrameCollector: @unchecked Sendable {
  private let lock = NSLock()
  private var responses: [Int: [String: Any]] = [:]

  func push(_ frame: String) {
    guard
      let data = frame.data(using: .utf8),
      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let id = obj["id"] as? Int
    else { return }
    lock.lock()
    responses[id] = obj
    lock.unlock()
  }

  func waitForResponse(id: Int, timeoutSeconds: Double) async throws -> [String: Any] {
    let deadline = Date().addingTimeInterval(timeoutSeconds)
    while Date() < deadline {
      lock.lock()
      let found = responses.removeValue(forKey: id)
      lock.unlock()
      if let found { return found }
      try await Task.sleep(nanoseconds: 25_000_000)
    }
    throw NSError(domain: "RunnerTests", code: 2, userInfo: ["timeout_id": id])
  }
}
