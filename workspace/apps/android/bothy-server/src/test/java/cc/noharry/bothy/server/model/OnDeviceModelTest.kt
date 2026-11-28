@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.model

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.bothy.llm.LlamaDevice
import cc.noharry.bothy.llm.LlamaServer
import cc.noharry.bothy.llm.MINICPM5_2B
import cc.noharry.bothy.llm.QWEN3_4B_2507
import cc.noharry.bothy.protocol.ON_DEVICE_PROFILE_ID
import cc.noharry.bothy.server.R
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh", application = Application::class)
class OnDeviceModelTest {
    /** The on-device model is Bothy's own ([BothyModels]), installed as the app installs it at start. */
    @Before
    fun bothysModels() = AppServerTesting.install(AppServerConfig(name = "test", models = BothyModels))

    @After
    fun noHostModels() = AppServerTesting.reset()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val label: String get() = context.getString(R.string.model_on_device)

    @Test
    fun theOnDeviceProfileIsAddedOnceToAnyList() {
        val cloud = ProviderProfile("deepseek-api", "deepseek api", ModelProvider.OPENAI, "", "deepseek-flash", "https://api.deepseek.com/v1")

        val profiles = listOf(cloud).withOnDeviceProfile(label).withOnDeviceProfile(label)

        assertEquals(listOf("deepseek-api", ON_DEVICE_PROFILE_ID), profiles.map { it.id })
        val onDevice = profiles.last()
        assertEquals(OnDeviceModel.models.first().id, onDevice.model)
        assertEquals(true, onDevice.streamEnabled)
        assertFalse(onDevice.serverSideSearch)
    }

    @Test
    fun aSavedOverrideOfTheOnDeviceProfileKeepsOnlyItsModel() {
        // Choosing a model saves a whole override under `profile.on_device.*`, which comes back as a profile `on_device`
        // (the server's ProviderConfigTest has that part).
        val saved = ProviderProfile(
            ON_DEVICE_PROFILE_ID, "old label", ModelProvider.OPENAI, "k", QWEN3_4B_2507.id, "http://127.0.0.1/v1",
            endpoint = ProviderEndpoint.CHAT_COMPLETIONS, serverSideSearch = true,
        )

        val onDevice = listOf(saved).withOnDeviceProfile(label).single()

        assertEquals(ON_DEVICE_PROFILE_ID, onDevice.id)
        assertEquals(QWEN3_4B_2507.id, onDevice.model)
        assertEquals("本机模型", onDevice.label)
        assertFalse(onDevice.serverSideSearch)
        assertEquals(true, onDevice.streamEnabled)
        assertEquals("none", onDevice.searchCapability)
    }

    @Test
    fun anUnknownOnDeviceModelFallsBackToTheDefault() {
        assertEquals(OnDeviceModel.models.first(), OnDeviceModel.spec("no-such-model"))
        assertEquals(MINICPM5_2B, OnDeviceModel.spec(MINICPM5_2B.id))
    }

    @Test
    fun anOnDeviceProfileWithoutItsModelIsNotReadyAndSaysHowToGetIt() {
        val config = config(onDeviceProfile(QWEN3_4B_2507.id, label))

        assertFalse(config.isReady(config.activeProfile))
        val message = config.missingMessage(context, config.activeProfile)
        assertTrue(message.contains(QWEN3_4B_2507.label) && message.contains("下载"))
        assertTrue(config.client(config.activeProfile, stream = true) is OnDeviceModelClient)
    }

    @Test
    fun eachOnDeviceWindowIsItsServersWindow() {
        // The server takes a host model's window from it (ContextWindowConfigTest).
        OnDeviceModel.models.forEach { spec ->
            assertEquals(spec.contextTokens.toLong(), BothyModels.contextTokens(spec.id))
        }
    }

    @Test
    fun preparationAndWireProfileAreAvailableBeforeTheServerStarts() {
        val request = ModelRequest(messages = listOf(ModelMessage("user", "hello")))
        val preparation = object : ModelClient {
            override fun prepare(request: ModelRequest) = request.copy(system = "prepared", toolChoice = "auto")
            override fun wireProfile(request: ModelRequest) = "local-model stream=true"
            override fun complete(request: ModelRequest) = error("preparation never executes a request")
        }
        val client = OnDeviceModelClient(ready = { error("preparation must not start the server") }, preparationClient = preparation) { fixed() }
        val prepared = client.prepare(request)
        assertEquals("prepared", prepared.system)
        assertEquals("auto", prepared.toolChoice)
        assertTrue(request.messages === prepared.messages)
        assertEquals("local-model stream=true", client.wireProfile(prepared))
    }

    @Test
    fun theClientWaitsForTheServerAndCallsItsAddress() = runBlocking {
        var calledWith: LlamaServer.State.Ready? = null
        val ready = LlamaServer.State.Ready("http://127.0.0.1:4321/v1", "key", LlamaDevice.NPU)
        val client = OnDeviceModelClient(ready = { ready }, preparationClient = fixed()) { server ->
            calledWith = server
            fixed(ModelEvent.TextDelta("好的"), ModelEvent.Completed)
        }

        val events = client.complete(ModelRequest(messages = emptyList())).toList()

        assertEquals(ready, calledWith)
        assertEquals(listOf(ModelEvent.TextDelta("好的"), ModelEvent.Completed), events)
        assertEquals(ProviderConcurrencyDeclaration.serialized(), client.providerConcurrency)
    }

    @Test
    fun aFinishTheModelWroteAsTextReachesTheRuntimeAsTheCall() = runBlocking {
        val ready = LlamaServer.State.Ready("http://127.0.0.1:4321/v1", "key", LlamaDevice.NPU)
        val client = OnDeviceModelClient(ready = { ready }, preparationClient = fixed()) { fixed(ModelEvent.TextDelta("finish(response=\"调好了。\")"), ModelEvent.Completed) }

        val events = client.complete(ModelRequest(messages = emptyList(), tools = listOf(ModelTool("finish", "{}")))).toList()

        val call = events.first() as ModelEvent.ToolCall
        assertEquals("finish" to """{"response":"调好了。"}""", call.name to call.argumentsJson)
        assertEquals(ModelEvent.Completed, events.last())
    }

    @Test
    fun aBackendToolTheModelMadeUpReachesTheRuntimeAsASearch() = runBlocking {
        val ready = LlamaServer.State.Ready("http://127.0.0.1:4321/v1", "key", LlamaDevice.NPU)
        val client = OnDeviceModelClient(ready = { ready }, preparationClient = fixed()) { fixed(ModelEvent.ToolCall("c", "home__set_temperature", "{}"), ModelEvent.Completed) }
        val request = ModelRequest(messages = listOf(ModelMessage("user", "客厅调到25度")), tools = listOf(ModelTool("search_tools", "{}")))

        val call = client.complete(request).toList().first() as ModelEvent.ToolCall

        assertEquals("search_tools" to """{"query":"客厅调到25度 home set temperature"}""", call.name to call.argumentsJson)
    }

    @Test
    fun aServerThatCannotStartEndsTheRunWithItsReason() = runBlocking {
        val client = OnDeviceModelClient(ready = { error("本机模型启动失败：no NPU") }, preparationClient = fixed()) { fail("no client without a server"); fixed() }

        try {
            client.complete(ModelRequest(messages = emptyList())).toList()
            fail("expected a model client failure")
        } catch (e: ModelClientException) {
            assertFalse(e.recoverable)
            assertEquals("本机模型启动失败：no NPU", e.message)
        }
    }

    private fun config(profile: ProviderProfile) = ProviderConfig(
        values = emptyMap(),
        sourcePath = null,
        expectedPaths = emptyList(),
        profiles = listOf(profile),
        defaultProfileId = profile.id,
        activeProfileId = profile.id,
        manualProfileEnabled = false,
    )

    private fun fixed(vararg events: ModelEvent) = object : ModelClient {
        override fun complete(request: ModelRequest) = flowOf(*events)
    }
}
