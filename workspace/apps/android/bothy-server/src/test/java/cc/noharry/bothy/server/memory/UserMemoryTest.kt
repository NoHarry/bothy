@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.image.ImagesPlugin
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.memory.memoryProfileText
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.CommitResult
import cc.noharry.bothy.server.server.BOTHY_MEMORY_PAGE
import cc.noharry.bothy.server.server.BOTHY_PICTURES_SHOWN_ON
import cc.noharry.bothy.server.voice.realtime.realtimeInstructions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh", application = Application::class)
class UserMemoryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun bothysPluginsNameBothysPlacesInTheirTools() = runBlocking {
        val imageModel = mapOf("IMAGE_MODEL_BASE_URL" to "https://images.example.com/v1", "IMAGE_MODEL_NAME" to "draw", "IMAGE_MODEL_API_KEY" to "k")
        val memoryPlugin = MemoryPlugin(app, page = BOTHY_MEMORY_PAGE)
        val imagesPlugin = ImagesPlugin(app, shownOn = BOTHY_PICTURES_SHOWN_ON, embeddedValues = { imageModel })
        val memoryRegistrar = CapturingRegistrar()
        val imagesRegistrar = CapturingRegistrar()
        try {
            memoryPlugin.register(memoryRegistrar, NoOpBridge)
            imagesPlugin.register(imagesRegistrar, NoOpBridge)
            val memoryDesc = memoryRegistrar.tools.flatMap { it.listTools() }.single().description
            assertTrue(memoryDesc, memoryDesc.contains("记住/修改/忘掉关于用户本人的长期信息（用户画像，设置 → 记忆）。"))
            val pictureDesc = imagesRegistrar.tools.flatMap { it.listTools() }.single().description
            assertTrue(pictureDesc, pictureDesc.contains("按文字描述生成一张图片并显示在屏幕的悬浮窗上。"))
        } finally {
            memoryPlugin.onShutdown()
            imagesPlugin.onShutdown()
        }
    }

    @Test
    fun theProfileReachesTheEndToEndModel() {
        val memories = listOf(
            UserMemory("m1", MemoryCategory.IDENTITY, "叫我老王", MemorySource.SAID, null, 1_000L, 1_000L),
            UserMemory("m2", MemoryCategory.HOME, "开空调一般 22 度", MemorySource.SAID, null, 1_000L, 1_000L),
        )
        val profile = memoryProfileText(memories)
        assertTrue(profile, profile.contains("- 称呼与身份：叫我老王\n- 设备与家居偏好：开空调一般 22 度"))
        val on = realtimeInstructions("你是小博。", profile, remembers = true)
        assertTrue(on.startsWith("你是小博。\n"))
        assertTrue(on.contains("由小博记下") && on.endsWith("开空调一般 22 度"))
        val off = realtimeInstructions("你是小博。", profile, remembers = false)
        assertFalse(off.contains("由小博记下") || off.contains("老王"))
        assertEquals("", memoryProfileText(emptyList()))
    }

    private class CapturingRegistrar : PluginRegistrar {
        val tools = mutableListOf<ToolProvider>()
        val contributors = mutableListOf<ContextContributor>()
        val routes = mutableListOf<ExtensionRoute>()
        val flags = mutableListOf<String>()

        override fun addToolProvider(provider: ToolProvider) { tools += provider }
        override fun addCompletionHook(hook: CompletionHook) = Unit
        override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
        override fun addContextContributor(contributor: ContextContributor) { contributors += contributor }
        override fun setCompactionStrategy(strategy: cc.noharry.agent.session.CompactionStrategy) = Unit
        override fun addTurnLifecycleHook(hook: cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook) = Unit
        override fun addExtensionRoute(route: ExtensionRoute) { routes += route }
        override fun addFeatureFlag(feature: String) { flags += feature }
    }

    private object NoOpBridge : PluginRuntimeBridge {
        override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
            CommitResult.StoreBusy
    }
}
