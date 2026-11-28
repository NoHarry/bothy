@file:OptIn(ExperimentalA2aClientApi::class)

package cc.noharry.agent.appserver.a2a
import cc.noharry.agent.a2a.A2aAgentCard
import cc.noharry.agent.a2a.A2aClient
import cc.noharry.agent.a2a.A2aClientError
import cc.noharry.agent.a2a.A2aMessage
import cc.noharry.agent.a2a.A2aPart
import cc.noharry.agent.a2a.A2aResult
import cc.noharry.agent.a2a.A2aSendMessageRequest
import cc.noharry.agent.a2a.A2aSendMessageResult
import cc.noharry.agent.a2a.A2aStreamEvent
import cc.noharry.agent.a2a.A2aTask
import cc.noharry.agent.a2a.A2aValue
import cc.noharry.agent.a2a.ExperimentalA2aClientApi
import cc.noharry.agent.a2a.RemoteAgentRef
import cc.noharry.agent.appserver.protocol.A2aModuleState
import cc.noharry.agent.appserver.protocol.A2aProfile
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationStep
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolPrefetchRequest
import java.net.URI
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A2aBridgeProviderTest {
    @OptIn(ExperimentalAgentRuntimeApi::class)
    @Test
    fun declaresSerializedConcurrencyUntilAdaptersProveReentrancy() {
        val provider = A2aBridgeProvider(profile("direct-local")) { null }
        assertEquals(ProviderConcurrencyDeclaration.serialized(), provider.providerConcurrency)
    }

    @Test
    fun serverIdSanitizesHyphensAndUppercaseProfileIds() {
        val hyphenated = A2aBridgeProvider(profile("direct-local")) { null }
        val messy = A2aBridgeProvider(profile("User-My Agent!")) { null }

        assertEquals("experimental_a2a_direct_local", hyphenated.serverId)
        assertEquals("experimental_a2a_user_my_agent", messy.serverId)
    }

    @Test
    fun listToolsExposesSingleExperimentalBridgeTool() = runBlocking {
        val provider = A2aBridgeProvider(profile("direct-local")) { null }

        val tools = provider.listTools()

        assertEquals(1, tools.size)
        val tool = tools.single()
        assertEquals("a2a_message_send", tool.name)
        assertTrue(tool.description.contains("Experimental A2A client bridge (not an MCP server)"))
        assertTrue(tool.description.contains("Direct Agent"))
        assertTrue(tool.description.contains("a2a.example.com"))
        assertTrue(tool.inputSchemaJson.contains("\"text\""))
        assertTrue(tool.inputSchemaJson.contains("\"required\": [\"text\"]"))
    }

    @Test
    fun callToolMessageResultPropagatesTextAndContext() = runBlocking {
        val client = FakeA2aClient(
            A2aResult.Success(
                A2aSendMessageResult.Message(
                    A2aMessage(
                        role = A2aMessage.Role.AGENT,
                        parts = listOf(A2aPart.Text("hello"), A2aPart.Text("world")),
                        contextId = "ctx-7",
                    ),
                ),
            ),
        )
        val provider = A2aBridgeProvider(profile("direct-local")) { client }

        val result = provider.callTool(
            toolName = "a2a_message_send",
            argumentsJson = """{"text":"ping","contextId":"ctx-1","taskId":"task-1"}""",
            context = callContext(),
        )

        assertTrue(result.success)
        val json = Json.parseToJsonElement(result.resultJson).jsonObject
        assertEquals("message", json.getValue("outcome").jsonPrimitive.content)
        assertEquals("hello\nworld", json.getValue("text").jsonPrimitive.content)
        assertEquals("ctx-7", json.getValue("contextId").jsonPrimitive.content)
        val (remote, request) = client.sentMessages.single()
        assertEquals("direct-local", remote.id)
        assertEquals(URI("https://a2a.example.com"), remote.endpoint)
        assertEquals(A2aMessage.Role.USER, request.message.role)
        assertEquals(listOf(A2aPart.Text("ping")), request.message.parts)
        assertEquals("ctx-1", request.message.contextId)
        assertEquals("task-1", request.message.taskId)
        assertFalse(request.message.messageId.isNullOrBlank())
    }

    @Test
    fun callToolTaskResultPropagatesTaskState() = runBlocking {
        val client = FakeA2aClient(
            A2aResult.Success(
                A2aSendMessageResult.Task(
                    A2aTask(
                        id = "task-9",
                        contextId = "ctx-9",
                        status = A2aTask.Status.WORKING,
                        statusMessage = A2aMessage(
                            role = A2aMessage.Role.AGENT,
                            parts = listOf(A2aPart.Text("working on it")),
                        ),
                    ),
                ),
            ),
        )
        val followed = RecordingDelegations()
        val provider = A2aBridgeProvider(profile("official-local"), delegations = followed, clock = { 1_000L }) { client }

        val result = provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertTrue(result.success)
        val json = Json.parseToJsonElement(result.resultJson).jsonObject
        assertEquals("task", json.getValue("outcome").jsonPrimitive.content)
        assertEquals("task-9", json.getValue("taskId").jsonPrimitive.content)
        assertEquals("WORKING", json.getValue("status").jsonPrimitive.content)
        assertEquals("working on it", json.getValue("text").jsonPrimitive.content)
        assertEquals("ctx-9", json.getValue("contextId").jsonPrimitive.content)
        assertTrue(json.getValue("followUp").jsonPrimitive.content.contains("do not wait or poll"))
        assertEquals(A2aDelegation("Direct Agent", "task-9", "go", 1_000L, profileId = "official-local", threadId = "session", contextId = "ctx-9"), followed.tracked.single().first)
        assertEquals("official-local", followed.tracked.single().second.id)
    }

    @Test
    fun settledTaskIsReturnedWithoutFollowing() = runBlocking {
        val client = FakeA2aClient(
            A2aResult.Success(A2aSendMessageResult.Task(A2aTask(id = "task-1", contextId = null, status = A2aTask.Status.COMPLETED))),
        )
        val followed = RecordingDelegations()
        val provider = A2aBridgeProvider(profile("direct-local"), delegations = followed) { client }

        val result = provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(Json.parseToJsonElement(result.resultJson).jsonObject.containsKey("followUp"))
        assertTrue(followed.tracked.isEmpty())
    }

    @Test
    fun everyMessageCarriesTheDevicesLocalTimeAndZoneAndTheHostsSource() = runBlocking {
        val client = FakeA2aClient(A2aResult.Failure(A2aClientError.Transport("unused")))
        val provider = A2aBridgeProvider(
            profile("direct-local"),
            delegations = RecordingDelegations(),
            clock = { 1_791_741_900_500L },
            zone = { ZoneId.of("Asia/Shanghai") },
        ) { client }
        fun sentContext() = client.sentMessages.last().second.message.metadata?.values?.get("context") as A2aValue.ObjectValue

        provider.callTool("a2a_message_send", """{"text":"明天下午两点提醒我"}""", callContext())

        val context = sentContext()
        assertEquals(A2aValue.StringValue("device"), context.values["source"])
        assertEquals(A2aValue.StringValue("Asia/Shanghai"), context.values["timezone"])
        assertEquals(A2aValue.StringValue("2026-10-12T02:05:00+08:00"), context.values["local_time"])
        // A host names its own source.
        A2aRuntime.useHost(object : A2aHost {
            override val contextSource: String get() = "car"
        })
        try {
            provider.callTool("a2a_message_send", """{"text":"再提醒一次"}""", callContext())
            assertEquals(A2aValue.StringValue("car"), sentContext().values["source"])
        } finally {
            A2aRuntime.useHost(A2aHost.NONE)
        }
    }

    @Test
    fun aPendingQuestionTellsTheModelWhichTaskTheAnswerBelongsTo() = runBlocking {
        val question = A2aPendingQuestion("Direct Agent", "task-7", "发到哪个邮箱？", askedAtEpochMillis = 1L)
        val other = A2aPendingQuestion("Someone Else", "task-8", "别的问题", askedAtEpochMillis = 1L)
        val provider = A2aBridgeProvider(profile("direct-local"), delegations = RecordingDelegations(listOf(question, other))) { null }

        val note = provider.runNote()

        assertTrue(note, note.contains("Waiting for the user's answer: taskId=task-7 asked 「发到哪个邮箱？」."))
        assertFalse(note.contains("task-8"))
        // The run's context carries it; the description stays the same, so the cached system prompt does too.
        assertFalse(provider.listTools().single().description.contains("task-7"))
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    @Test
    fun toolIsAlwaysPreActivatedAndDescribesWhatTheAgentCanDo() = runBlocking {
        val provider = A2aBridgeProvider(profile("direct-local").copy(description = "发邮件、设提醒")) { null }
        val tool = provider.listTools().single()
        val request = ToolPrefetchRequest("随便说点什么", listOf(tool), callContext(), maxTools = 4)

        assertEquals(listOf("a2a_message_send"), provider.localToolNames(request))
        assertFalse(provider.remotePrefetchEnabled)
        assertTrue(tool.description.contains("It can: 发邮件、设提醒."))
        assertTrue(tool.description.contains("[Delegation report]/[Delegation question]/[Delegation failed]"))
        // Owner 2026-10-17: only a named agent gets the task; other background work stays with the device's subagents.
        assertTrue(tool.description.contains("only when the user names this agent") && tool.description.contains("spawn_agent"))
        assertFalse(tool.description.contains("may also call it"))
        // What the host's users call their agents is named.
        A2aRuntime.useHost(object : A2aHost {
                override val nicknames = listOf("云端助手", "个人助手")
                override val nicknamesMeaning = "their cloud / personal assistant"
            },
        )
        try {
            assertTrue(provider.listTools().single().description.contains("The user may also call it 云端助手 or 个人助手 (their cloud / personal assistant). "))
        } finally {
            A2aRuntime.useHost(A2aHost.NONE)
        }
    }

    @Test
    fun callToolFailureMapsReasonAndRetryHint() = runBlocking {
        val transport = A2aBridgeProvider(profile("direct-local")) {
            FakeA2aClient(A2aResult.Failure(A2aClientError.Transport("connection_refused")))
        }

        val transportResult = transport.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(transportResult.success)
        assertTrue(transportResult.retryable)
        val transportJson = Json.parseToJsonElement(transportResult.resultJson).jsonObject
        assertEquals("connection_refused", transportJson.getValue("error").jsonPrimitive.content)
        assertEquals("CONDITIONAL", transportJson.getValue("retryHint").jsonPrimitive.content)

        val configuration = A2aBridgeProvider(profile("direct-local")) {
            FakeA2aClient(A2aResult.Failure(A2aClientError.Configuration("invalid_endpoint")))
        }
        val configResult = configuration.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(configResult.success)
        assertFalse(configResult.retryable)
        assertTrue(configResult.resultJson.contains("invalid_endpoint"))
    }

    @Test
    fun callToolWithoutLoadedClientFails() = runBlocking {
        val provider = A2aBridgeProvider(profile("direct-local")) { null }

        val result = provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(result.success)
        assertFalse(result.retryable)
        val json = Json.parseToJsonElement(result.resultJson).jsonObject
        assertEquals("a2a_client_not_loaded", json.getValue("error").jsonPrimitive.content)
        assertEquals("direct-local", json.getValue("profileId").jsonPrimitive.content)
    }

    @Test
    fun callToolRejectsMissingBlankOrMalformedText() = runBlocking {
        val provider = A2aBridgeProvider(profile("direct-local")) {
            FakeA2aClient(A2aResult.Failure(A2aClientError.Configuration("should_not_be_called")))
        }

        // lint_quality counts raw brace characters; keep the malformed payload brace-free.
        val missing = provider.callTool("a2a_message_send", """{"contextId":"ctx-1"}""", callContext())
        val blank = provider.callTool("a2a_message_send", """{"text":"  "}""", callContext())
        val malformed = provider.callTool("a2a_message_send", "not-json", callContext())

        assertFalse(missing.success)
        assertFalse(blank.success)
        assertFalse(malformed.success)
        assertTrue(missing.resultJson.contains("invalid_arguments"))
    }

    @Test
    fun callToolRejectsAdditionalPropertiesAndNonStringOptionalFields() = runBlocking {
        val client = FakeA2aClient(A2aResult.Failure(A2aClientError.Configuration("should_not_be_called")))
        val provider = A2aBridgeProvider(profile("direct-local")) { client }

        val extra = provider.callTool("a2a_message_send", """{"text":"go","extra":"no"}""", callContext())
        val numeric = provider.callTool("a2a_message_send", """{"text":"go","contextId":7}""", callContext())
        val objectValue = provider.callTool("a2a_message_send", """{"text":"go","taskId":{}}""", callContext())

        assertFalse(extra.success)
        assertFalse(numeric.success)
        assertFalse(objectValue.success)
        assertTrue(extra.resultJson.contains("invalid_arguments"))
        assertTrue(client.sentMessages.isEmpty())
    }

    @Test
    fun unexpectedSendExceptionReturnsGenericStructuredFailure() = runBlocking {
        val client = FakeA2aClient(
            A2aResult.Failure(A2aClientError.Configuration("unused")),
            sendMessageFailure = IllegalStateException("credential=do-not-leak"),
        )
        val provider = A2aBridgeProvider(profile("direct-local")) { client }

        val result = provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(result.success)
        assertFalse(result.retryable)
        val json = Json.parseToJsonElement(result.resultJson).jsonObject
        assertEquals("a2a_send_failed", json.getValue("error").jsonPrimitive.content)
        assertEquals("A2A message send failed unexpectedly.", json.getValue("message").jsonPrimitive.content)
        assertFalse(result.resultJson.contains("credential"))
        assertFalse(result.resultJson.contains("do-not-leak"))
    }

    @Test
    fun sendCancellationExceptionIsRethrown() = runBlocking {
        val cancellation = CancellationException("caller cancelled")
        val client = FakeA2aClient(
            A2aResult.Failure(A2aClientError.Configuration("unused")),
            sendMessageFailure = cancellation,
        )
        val provider = A2aBridgeProvider(profile("direct-local")) { client }

        var thrown: CancellationException? = null
        try {
            provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())
        } catch (caught: CancellationException) {
            thrown = caught
        }

        assertTrue(thrown === cancellation)
    }

    @Test
    fun trackingFailureAfterRemoteAcceptanceReturnsStructuredToolErrorInsteadOfEndingTurn() = runBlocking {
        val client = FakeA2aClient(
            A2aResult.Success(
                A2aSendMessageResult.Task(
                    A2aTask(id = "task-accepted", contextId = "ctx-1", status = A2aTask.Status.WORKING),
                ),
            ),
        )
        val failingSink = object : A2aDelegationSink {
            override suspend fun track(delegation: A2aDelegation, client: A2aClient, remote: RemoteAgentRef) {
                throw IllegalStateException("The A2A journal did not start within 30000ms.")
            }
        }
        val provider = A2aBridgeProvider(profile("direct-local"), delegations = failingSink) { client }

        val result = provider.callTool("a2a_message_send", """{"text":"go"}""", callContext())

        assertFalse(result.success)
        assertFalse(result.retryable)
        val json = Json.parseToJsonElement(result.resultJson).jsonObject
        assertEquals("a2a_tracking_failed", json.getValue("error").jsonPrimitive.content)
        assertEquals("task-accepted", json.getValue("taskId").jsonPrimitive.content)
        assertEquals("WORKING", json.getValue("status").jsonPrimitive.content)
    }

    @Test
    fun bridgeProvidersOnlyMountEnabledProfiles() {
        val config = A2aModuleConfig(
            state = A2aModuleState(
                profiles = listOf(
                    profile("direct-local", enabled = true),
                    profile("official-local", enabled = false),
                ),
            ),
        )

        val providers = appA2aBridgeProviders(config) { null }

        assertEquals(listOf("experimental_a2a_direct_local"), providers.map { it.serverId })
    }

    @Test
    fun bridgeProvidersDisambiguateSanitizedProfileIdCollisions() {
        val config = A2aModuleConfig(
            state = A2aModuleState(
                profiles = listOf(
                    profile("agent-a", enabled = true),
                    profile("agent_a", enabled = true),
                    profile("other", enabled = true),
                ),
            ),
        )

        val serverIds = appA2aBridgeProviders(config) { null }.map { it.serverId }

        assertEquals(3, serverIds.toSet().size)
        assertTrue(serverIds[0].startsWith("experimental_a2a_agent_a_"))
        assertTrue(serverIds[1].startsWith("experimental_a2a_agent_a_"))
        assertEquals("experimental_a2a_other", serverIds[2])
    }

    private fun profile(id: String, enabled: Boolean = true): A2aProfile =
        A2aProfile(
            id = id,
            label = "Direct Agent",
            moduleId = DIRECT_MODULE_ID,
            endpoint = URI("https://a2a.example.com"),
            enabled = enabled,
            allowLoopbackHttpForDebug = false,
        )

    @Test
    fun theRunNoteSaysWhichTasksAreStillBeingHandledAndWhereTheyStand() = runBlocking {
        val open = DelegationView(
            profileId = "official-local", agentLabel = "Direct Agent", taskId = "task-7", request = "订明天的车位",
            startedAtEpochMillis = 0L, stage = DelegationStage.WORKING, statusText = "在比价",
            steps = listOf(DelegationStep("查空位", "done"), DelegationStep("比价格", "doing")),
        )
        val provider = A2aBridgeProvider(
            profile("official-local"), delegations = RecordingDelegations(open = listOf(open)), clock = { 180_000L },
        ) { null }

        val note = provider.runNote()

        assertTrue(note, note.startsWith("Direct Agent (a2a_message_send): Still being handled"))
        assertTrue(note, note.contains("taskId=task-7 「订明天的车位」 in progress for 3 min, steps 1/2 done, latest 「在比价」."))
        assertFalse(provider.listTools().single().description.contains("task-7"))
    }

    private fun callContext(): ToolCallContext = ToolCallContext("session", "run", "request")
}

private class RecordingDelegations(
    private val questions: List<A2aPendingQuestion> = emptyList(),
    private val open: List<DelegationView> = emptyList(),
) : A2aDelegationSink {
    val tracked = mutableListOf<Pair<A2aDelegation, RemoteAgentRef>>()

    override fun pendingQuestions(agentLabel: String): List<A2aPendingQuestion> = questions.filter { it.agentLabel == agentLabel }

    override fun inFlight(agentLabel: String): List<DelegationView> = open.filter { it.agentLabel == agentLabel }

    override suspend fun track(delegation: A2aDelegation, client: A2aClient, remote: RemoteAgentRef) {
        tracked += delegation to remote
    }
}

private class FakeA2aClient(
    private val sendMessageResult: A2aResult<A2aSendMessageResult>,
    private val sendMessageFailure: Throwable? = null,
) : A2aClient {
    val sentMessages = mutableListOf<Pair<RemoteAgentRef, A2aSendMessageRequest>>()

    override suspend fun getAgentCard(remote: RemoteAgentRef): A2aResult<A2aAgentCard> = unsupported()

    override suspend fun sendMessage(
        remote: RemoteAgentRef,
        request: A2aSendMessageRequest,
    ): A2aResult<A2aSendMessageResult> {
        sentMessages += remote to request
        sendMessageFailure?.let { throw it }
        return sendMessageResult
    }

    override fun streamMessage(remote: RemoteAgentRef, request: A2aSendMessageRequest): Flow<A2aStreamEvent> =
        emptyFlow()

    override suspend fun getTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> = unsupported()

    override suspend fun cancelTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> = unsupported()

    override fun resubscribeTask(remote: RemoteAgentRef, taskId: String): Flow<A2aStreamEvent> = emptyFlow()

    override fun close() = Unit

    private fun unsupported(): A2aResult.Failure =
        A2aResult.Failure(A2aClientError.Configuration("unsupported_in_fake"))
}
