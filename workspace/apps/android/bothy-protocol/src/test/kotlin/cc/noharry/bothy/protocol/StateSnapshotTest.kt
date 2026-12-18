package cc.noharry.bothy.protocol

import cc.noharry.agent.appserver.protocol.A2aClientItem
import cc.noharry.agent.appserver.protocol.A2aClientState
import cc.noharry.agent.appserver.protocol.A2aInputSource
import cc.noharry.agent.appserver.protocol.A2aModuleState
import cc.noharry.agent.appserver.protocol.A2aProfile
import cc.noharry.agent.appserver.protocol.A2aTaskStatus
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigChangedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationStep
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.appserver.protocol.ExtensionSection
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ItemDeltaNotification
import cc.noharry.agent.appserver.protocol.ItemNotification
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.PlanWatch
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import cc.noharry.agent.appserver.protocol.QUESTION_PENDING
import cc.noharry.agent.appserver.protocol.REPORT_QUEUED
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SubagentLane
import cc.noharry.agent.appserver.protocol.SubagentRunState
import cc.noharry.agent.appserver.protocol.SubscriptionState
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.appserver.protocol.WatchOp
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.CardItem
import cc.noharry.agent.appserver.protocol.view.CardItemKind
import cc.noharry.agent.appserver.protocol.view.CardLayout
import cc.noharry.agent.appserver.protocol.view.CardProgress
import cc.noharry.agent.appserver.protocol.view.ChoiceOffer
import cc.noharry.agent.appserver.protocol.view.ChoiceOption
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.OfferOption
import cc.noharry.agent.appserver.protocol.view.SliderOffer
import cc.noharry.agent.appserver.protocol.view.SwitchOffer
import cc.noharry.agent.appserver.protocol.view.WidgetCard
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class StateSnapshotTest {
    @Test
    fun domainStateRoundTripsOnWire() {
        val domain = sampleDomain()
        val wire = ProtocolJson.encodeToString(BothyHostDomainState.serializer(), domain)
        val back = ProtocolJson.decodeFromString(BothyHostDomainState.serializer(), wire)
        assertEquals(domain, back)
    }

    @Test
    fun protocolV3NotificationsProjectIntoBothyState() {
        val summary = SessionSummaryDto(sessionId = "s1", title = "去世界之窗", status = SessionStatus.IDLE, headSeq = 1L)
        val init = InitializeResult(protocolVersion = PROTOCOL_VERSION, serverName = "bothy", features = setOf("memory"))
        val read = SessionReadResult(
            summary = summary,
            cursorSeq = 1L,
            items = listOf(SessionItemDto(itemId = "u-1", turnId = "t1", kind = "user_message", text = "去世界之窗")),
        )
        var state = BothyState.fromInitialize(init, sessions = listOf(summary), focusedRead = read, domain = sampleDomain())
        assertEquals("s1", state.focusedSessionId)
        assertEquals(1, state.items.size)
        assertEquals(0.4f, state.speechLevel)
        assertEquals(true, state.checks.running)

        state = applySampleV3Notifications(state)

        val assistant = state.items.last() as ConversationItem.MessageItem
        assertEquals("好的，马上", assistant.content)
        assertEquals(ConfirmationMode.ALLOW_ALL_SESSION, state.confirmationMode)
        assertEquals("high", state.reasoningEffort)
        assertEquals(0.8f, state.speechLevel)
    }

    private fun applySampleV3Notifications(initial: BothyState): BothyState = initial.after(
        JsonRpcNotification(
            ServerNotifications.ITEM_STARTED.name,
            ProtocolJson.encodeToJsonElement(
                ItemNotification.serializer(),
                ItemNotification("s1", "t1", 2L, SessionItemDto("m-2", "t1", "agent_message", "IN_PROGRESS", text = "好的")),
            ),
        ),
    ).after(
        JsonRpcNotification(
            ServerNotifications.ITEM_DELTA.name,
            ProtocolJson.encodeToJsonElement(ItemDeltaNotification.serializer(), ItemDeltaNotification("s1", "t1", "m-2", "，马上")),
        ),
    ).after(
        JsonRpcNotification(
            ServerNotifications.CONFIG_CHANGED.name,
            ProtocolJson.encodeToJsonElement(
                ConfigChangedNotification.serializer(),
                ConfigChangedNotification(ConfigSnapshotDto(revision = 2L, model = "deepseek-reasoner", approvalMode = ApprovalMode.APPROVE_ALL, reasoningEffort = "high")),
            ),
        ),
    ).after(
        JsonRpcNotification(
            BothyStateNotifications.DOMAIN_CHANGED.name,
            ProtocolJson.encodeToJsonElement(
                BothyDomainChanged.serializer(),
                BothyDomainChanged(extension = ExtensionSection.of(BothyExtensions.SPEECH, SpeechSection.serializer(), SpeechSection(0.8f))),
            ),
        ),
    )

    private fun sampleDomain(): BothyHostDomainState = BothyHostDomainState(
        providerLabel = "DeepSeek",
        configEditor = ProviderEditState(
            model = "deepseek-v4-flash",
            baseUrl = "https://example.invalid",
            provider = ModelProvider.OPENAI,
            endpoint = ProviderEndpoint.RESPONSES,
            profileOptions = listOf(
                ProviderProfileOption("p", "DeepSeek", ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "flash", selected = true, canDelete = false),
            ),
        ),
        confirmationMode = ConfirmationMode.ASK_EVERY_TIME,
        mcpProviders = listOf(McpProviderState("m", "Cabin", true, McpServer("m", "Cabin", McpServerKind.HTTP, true, "http://127.0.0.1:8790"))),
        a2aClients = A2aModuleState(
            profiles = listOf(A2aProfile("a", "NAS", "direct", "https://nas.invalid/a2a", true, false)),
            enabledProfileIds = setOf("a"),
        ),
        a2aClient = A2aClientState(
            enabled = true,
            activeTaskId = "t1",
            items = listOf(
                A2aClientItem.User(1, "整理周报", A2aInputSource.CONSOLE, A2aClientItem.User.Kind.MESSAGE),
                A2aClientItem.Question(2, "t1", "q", "发给谁？", listOf("我", "组长"), QUESTION_PENDING),
                A2aClientItem.Terminal(3, "t1", A2aTaskStatus.COMPLETED, "好了", 2_000),
            ),
        ),
        plans = listOf(samplePlan()),
        planHistory = listOf(PlanFiring("p1", "降价提醒", 5, finding(FindingCode.PLANS_NOTE_REMINDED))),
        planFeeds = mapOf("p1" to SubscriptionState.NO_PUSH),
        delegations = listOf(DelegationView("a", "NAS", "t9", "整理周报", 6, DelegationStage.WORKING, steps = listOf(DelegationStep("读日志", "doing")))),
        memory = MemoryView(listOf(UserMemory("m1", MemoryCategory.IDENTITY, "叫我老王", MemorySource.SAID, "叫我老王吧", 1, 2)), enabled = false),
        offers = mapOf("s1" to sampleOffer()),
        offerPictures = mapOf("task-7" to GeneratedPicture("generated-images/YTJh/img-a.jpg", "猫")),
        subagents = mapOf("s1" to listOf(SubagentLane("sub-1", "查油价", SubagentRunState.RUNNING, 1, 2, 0, 3, latest = "web_search"))),
        subagentDeliveries = mapOf("s1/sub-1" to REPORT_QUEUED),
        usageRevision = 7,
        extensions = listOf(
            ExtensionSection.of(
                BothyExtensions.ON_DEVICE,
                OnDeviceSection.serializer(),
                OnDeviceSection(
                    OnDeviceView(
                        models = listOf(OnDeviceModelView("qwen3-4b", "Qwen3 4B", sizeBytes = 2_500_000_000, onDiskBytes = 10, download = ModelDownloadView(DownloadPhase.DOWNLOADING, 10, 20, "hf"))),
                        server = InferenceServerView(InferenceServerPhase.STARTING, "qwen3-4b", "CPU"),
                    ),
                ),
            ),
            ExtensionSection.of(
                BothyExtensions.CHECKS,
                ChecksSection.serializer(),
                ChecksSection(
                    ChecksView(
                        checks = listOf(CheckView(CheckId.WAKE, CheckGroup.VOICE, CheckStatus.FAIL, finding(BothyFindingCode.CHECKS_WAKE_OFF), CheckFixKind.WAKE_ON)),
                        running = true,
                        checkedAtEpochMillis = 1_700_000_000_000,
                    ),
                ),
            ),
            ExtensionSection.of(BothyExtensions.SPEECH, SpeechSection.serializer(), SpeechSection(0.4f)),
        ),
    )

    private fun samplePlan() = Plan(
        id = "p1",
        title = "降价提醒",
        message = "机票降到 800 元以下了",
        instruction = null,
        trigger = PlanTrigger.Watch(
            PlanWatch("flights", "", "itineraries.0.price", WatchOp.BELOW, JsonPrimitive(800), "低于 800 元时", tool = "search", arguments = buildJsonObject { put("to", "成都") }),
            holdSeconds = 0,
            repeat = false,
        ),
        enabled = true,
        createdAtMillis = 1,
    )

    private fun sampleOffer(): Offer {
        val call = BoundCall("car", "car_climate", "mcp__car__car_climate", """{"zone":"driver"}""")
        return Offer(
            sessionId = "s1",
            turnId = "r1",
            options = listOf(OfferOption("打开空调", call, icon = "ac")),
            createdAtMillis = 5,
            controls = listOf(
                SliderOffer("温度", call, "temperature", 16.0, 30.0, 0.5, 22.0, "℃", integer = false),
                SwitchOffer("座椅加热", call, call.copy(argumentsJson = "{}"), value = true),
                ChoiceOffer("模式", listOf(ChoiceOption("自动", call)), value = listOf(0), multiple = false),
            ),
            cards = listOf(
                WidgetCard(
                    "上海天气", "sunny", "22°", null, listOf("湿度" to "40%"),
                    listOf(CardItem("rain", "明天", "小雨", kind = CardItemKind.WEATHER)),
                    layout = CardLayout.STRIP,
                    progress = listOf(CardProgress("电量", 0.8, 1.0, null)),
                ),
            ),
        )
    }
}
