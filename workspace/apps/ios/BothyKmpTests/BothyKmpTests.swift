import BothyMobileUi
import XCTest
@testable import BothyKmp

final class BothyKmpTests: XCTestCase {
    @MainActor
    func testComposeMainViewControllerInstantiates() {
        let controller = BothyIosRuntimeHost.shared.createRootViewController()
        controller.loadViewIfNeeded()
        XCTAssertNotNil(controller.view)
    }

    func testDeviceStatusReportsEmbeddedIosRuntime() {
        let status = BothyIosRuntimeHost.shared.appHost.deviceStatus()
        XCTAssertEqual(status["platform"] as? String, "ios")
        XCTAssertEqual(status["embeddedRuntime"] as? Bool, true)
    }

    func testEmbeddedKmpRuntimeInitializeSessionAndBackgroundDrain() {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("bothy-kmp-ios-test-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let host = BothyIosAppHost(
            profileRoot: tempDir.path,
            keychainService: "cc.noharry.bothy.mobile.tests.\(UUID().uuidString)",
            keychainAccessGroup: nil,
            allowKeychainFallback: true
        )

        let started = expectation(description: "embedded KMP host starts")
        host.start { errorMessage in
            XCTAssertNil(errorMessage)
            started.fulfill()
        }
        wait(for: [started], timeout: 15.0)

        let probeDone = expectation(description: "Protocol v3 initialize and session/create roundtrip succeeds")
        host.probeRuntimeRoundTrip { summary, errorMessage in
            XCTAssertNil(errorMessage)
            XCTAssertNotNil(summary)
            XCTAssertTrue(summary?.contains(":") == true, "Unexpected probe summary: \(summary ?? "nil")")
            probeDone.fulfill()
        }
        wait(for: [probeDone], timeout: 15.0)

        let drainDone = expectation(description: "background drain succeeds")
        host.prepareForBackground(timeoutMillis: 4_500) { drained in
            XCTAssertTrue(drained.boolValue)
            drainDone.fulfill()
        }
        wait(for: [drainDone], timeout: 10.0)
        host.resumeFromBackground()

        let shutdownDone = expectation(description: "embedded KMP host shuts down")
        host.shutdown {
            shutdownDone.fulfill()
        }
        wait(for: [shutdownDone], timeout: 10.0)
    }
}
