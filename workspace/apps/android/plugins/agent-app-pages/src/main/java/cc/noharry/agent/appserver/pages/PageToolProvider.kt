package cc.noharry.agent.appserver.pages

import android.content.Context

/** Android factory wiring [PageToolProvider] to [saveDrawnPage] disk caching. */
internal fun PageToolProvider(
    context: Context,
    onScreen: () -> Boolean,
    cards: () -> Boolean,
    onSaved: suspend (sessionId: String, reference: String, title: String, html: String) -> Unit = { _, _, _, _ -> },
): PageToolProvider {
    val appContext = context.applicationContext ?: context
    return PageToolProvider(
        onScreen = onScreen,
        cards = cards,
        save = { sessionId, html -> saveDrawnPage(appContext, sessionId, html) },
        onSaved = onSaved,
        onRollback = { reference -> deleteDrawnPage(appContext, reference) },
    )
}
