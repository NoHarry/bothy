@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.tools

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.a2ui.CardHooks
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.plans.PLAN_TOOL
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.CommitResult
import cc.noharry.bothy.server.cards.BothyCards
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BothyRunsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun ordersWaitAndWebVerifyIsGatedOnlyWhileTheTypeIsOffered() {
        assertEquals(listOf(ActionGate::class), BothyRuns.runHooks(facts()).map { it::class })
        assertEquals(listOf(WebVerifyGate::class, ActionGate::class), BothyRuns.runHooks(facts(types = setOf(WEB_VERIFY_KIND))).map { it::class })
    }

    @Test
    fun aLongAnswerRuleComesFromPagesPlugin() = runBlocking {
        val contributors = mutableListOf<ContextContributor>()
        val plugin = PagesPlugin(context, whenToDraw = listOf(PAGES_RULE), hasCards = { true })
        plugin.register(
            object : PluginRegistrar {
                override fun addToolProvider(provider: ToolProvider) = Unit
                override fun addCompletionHook(hook: CompletionHook) = Unit
                override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
                override fun addContextContributor(contributor: ContextContributor) { contributors += contributor }
                override fun setCompactionStrategy(strategy: cc.noharry.agent.session.CompactionStrategy) = Unit
                override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) = Unit
                override fun addExtensionRoute(route: ExtensionRoute) = Unit
                override fun addFeatureFlag(flag: String) = Unit
            },
            object : PluginRuntimeBridge {
                override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                    CommitResult.StoreBusy
            },
        )
        val blocks = contributors.mapNotNull {
            it.contribute(ContextContributionRequest(SessionId("s"), TurnId("t"), maxChars = 4_000))
        }.flatMap { it.systemBlocks }
        assertTrue(blocks.any { PAGES_RULE in it })
        assertFalse(BothyRuns.contextLines().contains(PAGES_RULE))
    }

    @Test
    fun theCarsRequestsMustActAndBothysCardsAndPlansCloseWithANextStep() {
        assertTrue(BothyReplayCheck.requiresAction("导航去广州塔"))
        assertEquals("", CardHooks.NONE.closing())
        assertTrue(BothyCards(context, cloudAssistant = false).closing().let { it.contains("提醒出发") && "云端助手" !in it })
        assertTrue(BothyCards(context, cloudAssistant = true).closing().contains("发给云端助手"))
        val plans = BothyRuns.describeTool(ToolDescriptor(PLAN_TOOL, "不要答应提醒或自动执行却不创建计划。", "{}"))
        assertTrue(plans.description.startsWith("不要答应提醒或自动执行却不创建计划。推荐的去处、演出或活动离出发还早时"))
        val verify = BOTHY_SUBAGENT_KINDS.single { it.id == WEB_VERIFY_KIND }
        assertTrue(verify.reportClosing.contains("最多说两句短话") && verify.reportClosing.contains("show_card"))
    }

    private fun facts(types: Set<String> = emptySet()) =
        BothyRunFacts(userInput = "帮我找家咖啡店", child = false, webSearch = false, subagentTypes = types)
}
