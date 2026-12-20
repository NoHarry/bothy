package cc.noharry.bothy.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString

/** Cross-platform clipboard abstraction for copying plain text from UI actions. */
fun interface BothyClipboard {
    fun copyText(text: String)
}

/** Remembers a [BothyClipboard] bound to the current Compose host clipboard. */
@Suppress("DEPRECATION")
@Composable
fun rememberBothyClipboard(): BothyClipboard {
    val manager = LocalClipboardManager.current
    return remember(manager) {
        BothyClipboard { text ->
            manager.setText(AnnotatedString(text))
        }
    }
}

/** Convenience helper returning a `(String) -> Unit` callback that copies text to the host clipboard. */
@Composable
fun rememberCopyToClipboard(): (String) -> Unit {
    val clipboard = rememberBothyClipboard()
    return remember(clipboard) { { text -> clipboard.copyText(text) } }
}
