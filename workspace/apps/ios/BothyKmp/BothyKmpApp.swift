import BothyMobileUi
import SwiftUI
import UIKit

@main
struct BothyKmpApp: App {
    @UIApplicationDelegateAdaptor(BothyAppDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ComposeView()
                .ignoresSafeArea(.all)
        }
        .onChange(of: scenePhase) { _, newPhase in
            BothyIosRuntimeHost.shared.handleScenePhase(newPhase)
        }
    }
}

struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        BothyIosRuntimeHost.shared.createRootViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

final class BothyAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        BothyIosRuntimeHost.shared.startIfNeeded()
        return true
    }

    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let config = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        config.delegateClass = BothySceneDelegate.self
        return config
    }

    func applicationDidEnterBackground(_ application: UIApplication) {
        BothyIosRuntimeHost.shared.prepareForBackground(application: application)
    }

    func applicationWillEnterForeground(_ application: UIApplication) {
        BothyIosRuntimeHost.shared.resumeFromBackground()
    }
}

final class BothySceneDelegate: NSObject, UIWindowSceneDelegate {
    func sceneDidEnterBackground(_ scene: UIScene) {
        BothyIosRuntimeHost.shared.prepareForBackground(application: UIApplication.shared)
    }

    func sceneWillEnterForeground(_ scene: UIScene) {
        BothyIosRuntimeHost.shared.resumeFromBackground()
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        BothyIosRuntimeHost.shared.setAppInFront(true)
    }

    func sceneWillResignActive(_ scene: UIScene) {
        BothyIosRuntimeHost.shared.setAppInFront(false)
    }
}

final class BothyIosRuntimeHost {
    static let shared = BothyIosRuntimeHost()

    let appHost: BothyIosAppHost
    private let lifecycleLock = NSLock()
    private var isBackgrounded = false

    private init() {
        let profileUrl = Self.resolveExcludedProfileDirectory()
        #if targetEnvironment(simulator)
        let allowFallback = true
        #else
        let allowFallback = false
        #endif
        appHost = BothyIosAppHost(
            profileRoot: profileUrl.path,
            keychainService: BothyIosAppHost.companion.DEFAULT_KEYCHAIN_SERVICE,
            keychainAccessGroup: nil,
            allowKeychainFallback: allowFallback
        )
    }

    func createRootViewController() -> UIViewController {
        appHost.createRootViewController()
    }

    func startIfNeeded() {
        appHost.start { _ in }
    }

    func setAppInFront(_ inFront: Bool) {
        appHost.setAppInFront(inFront: inFront)
    }

    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .active:
            resumeFromBackground()
        case .inactive:
            setAppInFront(false)
        case .background:
            prepareForBackground(application: UIApplication.shared)
        @unknown default:
            break
        }
    }

    func prepareForBackground(application: UIApplication) {
        let shouldDrain: Bool = lifecycleLock.withLock {
            if isBackgrounded { return false }
            isBackgrounded = true
            return true
        }
        guard shouldDrain else { return }
        var taskId: UIBackgroundTaskIdentifier = .invalid
        taskId = application.beginBackgroundTask(withName: "bothy-flog-drain") {
            if taskId != .invalid {
                application.endBackgroundTask(taskId)
                taskId = .invalid
            }
        }
        appHost.prepareForBackground(
            timeoutMillis: BothyIosAppHost.companion.DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS
        ) { _ in
            DispatchQueue.main.async {
                if taskId != .invalid {
                    application.endBackgroundTask(taskId)
                    taskId = .invalid
                }
            }
        }
    }

    func resumeFromBackground() {
        let shouldResume: Bool = lifecycleLock.withLock {
            if !isBackgrounded { return false }
            isBackgrounded = false
            return true
        }
        if shouldResume {
            appHost.resumeFromBackground()
        } else {
            appHost.setAppInFront(inFront: true)
        }
    }

    private static func resolveExcludedProfileDirectory() -> URL {
        let fm = FileManager.default
        let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? fm.temporaryDirectory
        var profileUrl = base.appendingPathComponent("bothy-mobile-profile", isDirectory: true)
        try? fm.createDirectory(at: profileUrl, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? profileUrl.setResourceValues(values)
        return profileUrl
    }
}
