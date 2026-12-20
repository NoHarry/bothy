@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.TodoItem
import cc.noharry.bothy.client.state.TodoStatus
import cc.noharry.bothy.client.state.answerQuestion
import cc.noharry.bothy.client.state.loadSessionsForSearch
import cc.noharry.bothy.client.state.refreshWorkspaceStatus
import cc.noharry.bothy.client.state.setPlanMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class ClientUpgradesTest {

    @Test
    fun steerMessageRejectsNonAcceptedOutcomesAndPreservesDraftWithError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var steerOutcome = "REJECTED"
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(sampleSessionSummary("s1")))) }
                    "session/read" -> sampleSessionRead(sampleSessionSummary("s1"), emptyList())
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 1L) }
                    "turn/steer" -> buildJsonObject {
                        put("sessionId", params["sessionId"]?.jsonPrimitive?.content ?: "s1")
                        put("turnId", "t-1")
                        put("outcome", steerOutcome)
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        assertFalse(store.steerMessage("try steering rejected"))
        assertTrue(store.currentState.items.isEmpty())
        assertNotNull(store.lastActionError)
        store.clearActionError()

        steerOutcome = "NOT_RUNNING"
        assertFalse(store.steerMessage("try steering idle"))
        assertTrue(store.currentState.items.isEmpty())
        assertNotNull(store.lastActionError)
        store.clearActionError()

        steerOutcome = "ACCEPTED"
        assertTrue(store.steerMessage("accepted steer"))
        assertNull(store.lastActionError)
        val row = store.currentState.items.single() as UserMessageItem
        assertTrue(row.isSteering)
        assertEquals("t-1", row.turnId)
        store.close()
    }

    @Test
    fun answerQuestionVerifiesServerAcceptedBeforeDroppingPendingQuestion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var acceptAnswer = false
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(sampleSessionSummary("s1")))) }
                    "session/read" -> sampleSessionRead(sampleSessionSummary("s1"), emptyList())
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 1L) }
                    "question/answer" -> buildJsonObject { put("accepted", acceptAnswer) }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        transport.emitNotification(
            "question/asked",
            buildJsonObject {
                put("sessionId", "s1")
                put("turnId", "t-1")
                put("questionId", "q-42")
                put("text", "Proceed?")
            },
        )
        advanceUntilIdle()
        assertEquals(1, store.currentState.pendingQuestions.size)

        val q = UserQuestion("q-42", "t-1", "s1", "Proceed?", emptyList(), "pending")
        assertFalse(store.answerQuestion(q, "Yes"))
        assertEquals(1, store.currentState.pendingQuestions.size)
        assertNotNull(store.lastActionError)
        store.clearActionError()

        acceptAnswer = true
        assertTrue(store.answerQuestion(q, "Yes"))
        assertTrue(store.currentState.pendingQuestions.isEmpty())
        assertNull(store.lastActionError)
        store.close()
    }

    @Test
    fun reducerDoesNotInflateRequestCountOnProvisionalUsageUpdates() {
        var state = initialReducerState()
        repeat(4) { idx ->
            state = state.applyNotification(
                JsonRpcNotification(
                    method = "usage/updated",
                    params = buildJsonObject {
                        put("sessionId", "s1")
                        put("turnId", "t-1")
                        put(
                            "usage",
                            buildJsonObject {
                                put("inputTokens", 1_000 + idx * 100)
                                put("outputTokens", 50 + idx * 25)
                                put("reasoningTokens", 20)
                                put("cacheReadTokens", 400)
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(0, state.tokenUsage.requestCount)
        assertEquals(1_300, state.tokenUsage.inputTokens)
        assertEquals(125, state.tokenUsage.outputTokens)
        assertEquals(1_425, state.tokenUsage.totalTokens)
        assertEquals(1_300L, state.contextUsage.inputTokens)
        assertEquals(4L, state.usageRevision)

        state = state.applyNotification(
            JsonRpcNotification(
                method = "turn/completed",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("turnId", "t-1")
                    put("usage", buildJsonObject { put("inputTokens", 4_600); put("outputTokens", 350) })
                },
            ),
        )
        assertEquals(1, state.tokenUsage.requestCount)
        assertEquals(1_300L, state.contextUsage.inputTokens)
    }

    @Test
    fun reducerTracksUpdateTodoAndIgnoresFailedCalls() {
        var state = initialReducerState()
        val runningTodo = todoToolNotification("tc-todo-1", "IN_PROGRESS", """{"todos":[{"id":"1","content":"Draft plan","status":"in_progress"}]}""")
        state = state.applyNotification(JsonRpcNotification("item/started", runningTodo))
        assertTrue(state.todos.isEmpty())

        val completedTodo = todoToolNotification(
            itemId = "tc-todo-1",
            status = "COMPLETED",
            argsJson = """{"todos":[{"id":"1","content":"Draft plan","status":"in_progress"}]}""",
            outputJson = """{"ok":true,"todos":[{"id":"1","content":"Draft plan","status":"completed"},{"id":"2","content":"Implement","status":"in_progress"}]}""",
        )
        state = state.applyNotification(JsonRpcNotification("item/completed", completedTodo))
        assertEquals(
            listOf(
                TodoItem("1", "Draft plan", TodoStatus.COMPLETED),
                TodoItem("2", "Implement", TodoStatus.IN_PROGRESS),
            ),
            state.todos,
        )

        val failedTodo = todoToolNotification("tc-todo-2", "FAILED", """{"todos":[{"id":"x","content":"Broken","status":"pending"}]}""")
        state = state.applyNotification(JsonRpcNotification("item/completed", failedTodo))
        assertEquals(2, state.todos.size)
        assertEquals("Implement", state.todos[1].content)
    }

    @Test
    fun reducerFallsBackToBoardTasksWhenNoExplicitTodosExist() {
        var boardState = initialReducerState().copy(
            swarmStatus = SwarmStatusResult("s1", "tree-1", 1L),
        )
        boardState = boardState.applyNotification(
            JsonRpcNotification(
                method = "board/updated",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("treeId", "tree-1")
                    put("headSeq", 2L)
                    put(
                        "task",
                        ProtocolJson.encodeToJsonElement(
                            BoardTaskDto.serializer(),
                            BoardTaskDto("bt-1", "Run tests", "IN_PROGRESS", "verifier", "", 100L),
                        ),
                    )
                },
            ),
        )
        assertEquals(listOf(TodoItem("bt-1", "Run tests (@verifier)", TodoStatus.IN_PROGRESS)), boardState.todos)
    }

    private fun todoToolNotification(
        itemId: String,
        status: String,
        argsJson: String,
        outputJson: String? = null,
    ): JsonObject = buildJsonObject {
        put("sessionId", "s1")
        put(
            "item",
            buildJsonObject {
                put("itemId", itemId)
                put("kind", "TOOL_CALL")
                put("status", status)
                put("tool", "update_todo")
                put("argumentsJson", argsJson)
                if (outputJson != null) put("output", outputJson)
            },
        )
    }

    @Test
    fun workspaceStatusPlanModeAndCrossPageSessionPaginationWorkEndToEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var serverPlanMode = false
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "config/setOption" -> {
                        if (params["key"]?.jsonPrimitive?.content == "planMode") {
                            serverPlanMode = params["value"]?.jsonPrimitive?.booleanOrNull == true
                        }
                        sampleConfigSnapshot()
                    }
                    "workspace/status" -> buildJsonObject {
                        put("workspaceRoot", "/repo")
                        put("contextWindowTokens", 128_000L)
                        put("planMode", serverPlanMode)
                    }
                    "session/list" -> pagedSessionsResponse(params["cursor"]?.jsonPrimitive?.content)
                    "session/read" -> sampleSessionRead(sampleSessionSummary("s-1"), emptyList())
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 1L) }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        assertTrue(store.currentState.hasMoreSessions)
        assertEquals(listOf("s-1"), store.currentState.sessions.map { it.sessionId })

        val added = store.loadSessionsForSearch()
        assertEquals(2, added)
        assertFalse(store.currentState.hasMoreSessions)
        assertEquals(listOf("s-1", "s-51", "s-101"), store.currentState.sessions.map { it.sessionId })

        assertTrue(store.refreshWorkspaceStatus())
        assertEquals(128_000L, store.currentState.contextUsage.windowTokens)
        assertFalse(store.currentState.planMode)

        assertTrue(store.setPlanMode(true))
        assertTrue(store.currentState.planMode)
        store.close()
    }

    private fun pagedSessionsResponse(cursor: String?): JsonObject = when (cursor) {
        null -> buildJsonObject {
            put("items", buildJsonArray { add(sampleSessionSummary("s-1", title = "Recent Session")) })
            put("nextCursor", "page-2")
        }
        "page-2" -> buildJsonObject {
            put("items", buildJsonArray { add(sampleSessionSummary("s-51", title = "Older Auth Refactor")) })
            put("nextCursor", "page-3")
        }
        else -> buildJsonObject {
            put("items", buildJsonArray { add(sampleSessionSummary("s-101", title = "Ancient Migration")) })
        }
    }

    private fun initialReducerState(): BothyState {
        val read = ProtocolJson.decodeFromJsonElement(
            SessionReadResult.serializer(),
            sampleSessionRead(sampleSessionSummary("s1"), emptyList()),
        )
        return BothyState.fromInitialize(
            ProtocolJson.decodeFromJsonElement(InitializeResult.serializer(), sampleInitializeResult()),
            sessions = listOf(read.summary),
            focusedRead = read,
        )
    }
}
