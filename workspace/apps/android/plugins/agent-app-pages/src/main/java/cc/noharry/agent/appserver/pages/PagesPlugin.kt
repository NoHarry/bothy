package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`pages`) registering `show_html`, per-turn visibility guidance,
 * `.flog` durable extension records, `HostTurnLifecycleHook.beforeSessionDelete` cache cleanup,
 * and `pages/read` + `app/inFront` extension routes.
 */
@ExperimentalAppServerApi
class PagesPlugin(
    private val context: Context,
    private val whenToDraw: List<String> = emptyList(),
    private val hasCards: () -> Boolean = { false },
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val appContext: Context = context.applicationContext ?: context
    private val appInFront = AtomicBoolean(true)

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        val log = PageLog(appContext, runtimeBridge)
        registrar.addFeatureFlag(PLUGIN_ID)
        registrar.addToolProvider(
            PageToolProvider(
                context = appContext,
                onScreen = { appInFront.get() },
                cards = hasCards,
                onSaved = { sessionId, reference, title, html -> log.record(sessionId, reference, title, html) },
            ),
        )
        registrar.addContextContributor(
            ContextContributor {
                val blocks = if (appInFront.get()) whenToDraw else listOf(awayRule())
                if (blocks.isEmpty()) null else ContextContribution(namespace = PLUGIN_ID, systemBlocks = blocks)
            },
        )
        registrar.addTurnLifecycleHook(
            object : HostTurnLifecycleHook {
                override suspend fun beforeSessionDelete(sessionId: SessionId) {
                    deleteDrawnPages(appContext, sessionId.value)
                }
            },
        )
        pageExtensionRoutes(appContext, log, appInFront, pluginId).forEach(registrar::addExtensionRoute)
    }

    /** Clears cached drawn pages for [sessionId], or all sessions when null. */
    fun clearData(sessionId: String? = null): Boolean = deleteDrawnPages(appContext, sessionId)

    companion object {
        const val PLUGIN_ID: String = "pages"
    }
}

internal fun pageText(zh: String, en: String): String =
    if (Locale.getDefault().language.equals("zh", ignoreCase = true)) zh else en

private fun awayRule(): String = pageText(
    "用户现在没在看对话页（App 不在前台）：这次不画界面，用文字回答。",
    "The user is not looking at the conversation now (the app is not in front): draw no page this time; answer in words.",
)
