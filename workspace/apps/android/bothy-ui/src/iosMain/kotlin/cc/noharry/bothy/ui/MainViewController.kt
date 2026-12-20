package cc.noharry.bothy.ui

import androidx.compose.ui.window.ComposeUIViewController
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import platform.UIKit.UIViewController

/** Creates the root UIKit view controller hosting [BothyApp] for SwiftUI. */
fun MainViewController(
    store: BothyStore,
    preferences: AppPreferences,
    onReconnectTransport: (suspend () -> Unit)? = null,
): UIViewController = ComposeUIViewController {
    BothyApp(
        store = store,
        preferences = preferences,
        onReconnectTransport = onReconnectTransport,
    )
}
