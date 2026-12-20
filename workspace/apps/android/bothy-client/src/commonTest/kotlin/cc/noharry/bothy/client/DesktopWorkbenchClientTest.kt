@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.client.state.closeSwarm
import cc.noharry.bothy.client.state.diffWorktree
import cc.noharry.bothy.client.state.discardWorktree
import cc.noharry.bothy.client.state.forkThread
import cc.noharry.bothy.client.state.integrateWorktree
import cc.noharry.bothy.client.state.postSwarmMessage
import cc.noharry.bothy.client.state.refreshCheckpoints
import cc.noharry.bothy.client.state.refreshSwarmBoard
import cc.noharry.bothy.client.state.refreshSwarmStatus
import cc.noharry.bothy.client.state.renameThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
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

class DesktopWorkbenchClientTest {
    @Test
    fun appPreferencesPersistsWorkspacesAndPinnedSessions() = runTest {
        val storage = InMemoryPreferencesStorage()
        val prefs = AppPreferences(storage)

        prefs.addWorkspace("  ")
        prefs.addWorkspace("/Users/dev/alpha/")
        assertEquals(listOf("/Users/dev/alpha"), prefs.workspaces)
        assertEquals("/Users/dev/alpha", prefs.activeWorkspace)

        prefs.addWorkspace("/Users/dev/beta")
        assertEquals(listOf("/Users/dev/beta", "/Users/dev/alpha"), prefs.workspaces)
        assertEquals("/Users/dev/alpha", prefs.activeWorkspace)

        prefs.addWorkspace("/Users/dev/alpha")
        assertEquals(listOf("/Users/dev/alpha", "/Users/dev/beta"), prefs.workspaces)

        prefs.setActiveWorkspace("/Users/dev/beta")
        assertEquals("/Users/dev/beta", prefs.activeWorkspace)
        assertEquals(listOf("/Users/dev/alpha", "/Users/dev/beta"), prefs.workspaces)

        prefs.setActiveWorkspace("/Users/dev/gamma")
        assertEquals("/Users/dev/gamma", prefs.activeWorkspace)
        assertEquals(listOf("/Users/dev/gamma", "/Users/dev/alpha", "/Users/dev/beta"), prefs.workspaces)

        prefs.togglePinnedSession("s-1")
        prefs.togglePinnedSession("s-2")
        prefs.togglePinnedSession("s-1")
        assertEquals(setOf("s-2"), prefs.pinnedSessionIds)

        val reloaded = AppPreferences(storage).apply { load() }
        assertEquals(listOf("/Users/dev/gamma", "/Users/dev/alpha", "/Users/dev/beta"), reloaded.workspaces)
        assertEquals("/Users/dev/gamma", reloaded.activeWorkspace)
        assertEquals(setOf("s-2"), reloaded.pinnedSessionIds)

        reloaded.removeWorkspace("/Users/dev/gamma")
        assertEquals(listOf("/Users/dev/alpha", "/Users/dev/beta"), reloaded.workspaces)
        assertEquals("/Users/dev/alpha", reloaded.activeWorkspace)
        reloaded.removeWorkspace("/Users/dev/alpha")
        reloaded.removeWorkspace("/Users/dev/beta")
        assertTrue(reloaded.workspaces.isEmpty())
        assertEquals("", reloaded.activeWorkspace)
    }

    @Test
    fun renameThreadAndForkThreadUpdateSessionsAndFocus() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = DesktopStoreHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        assertFalse(harness.store.renameThread("session-1", "   "))
        assertTrue(harness.store.renameThread("session-1", "Refactored Auth"))
        assertEquals("Refactored Auth", harness.store.currentState.sessions.first { it.sessionId == "session-1" }.title)
        assertTrue(harness.lastRenameUserSet)

        assertNull(harness.store.forkThread("   "))
        val forkedId = harness.store.forkThread("session-1")
        advanceUntilIdle()
        assertEquals("session-fork-1", forkedId)
        assertEquals("session-fork-1", harness.store.currentState.focusedSessionId)
        assertEquals("session-fork-1", harness.prefs.lastThreadId)
        assertTrue(harness.store.currentState.sessions.any { it.sessionId == "session-fork-1" })
        harness.store.close()
    }

    @Test
    fun refreshCheckpointsPopulatesState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = DesktopStoreHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        assertTrue(harness.store.refreshCheckpoints())
        val checkpoints = harness.store.currentState.checkpoints
        assertEquals(1, checkpoints.size)
        assertEquals("turn-7", checkpoints.single().turnId)
        assertEquals(listOf("src/App.kt"), checkpoints.single().files)
        assertEquals("session-1", harness.lastCheckpointSession)
        harness.store.close()
    }

    @Test
    fun worktreeDiffIntegrateAndDiscardActions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = DesktopStoreHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        val diff = assertNotNull(harness.store.diffWorktree("wt-1"))
        assertTrue(diff.ok)
        assertEquals("wt-1", diff.workspaceId)
        assertTrue("+val desktop = true" in diff.diff)

        val integrated = assertNotNull(harness.store.integrateWorktree("wt-1"))
        assertTrue(integrated.ok)
        assertEquals("abc123", integrated.mergedSha)
        assertEquals(1, harness.worktreeListCalls)
        assertEquals(listOf("wt-2"), harness.store.currentState.worktrees.map { it.workspaceId })

        assertFalse(harness.store.discardWorktree("wt-locked"))
        assertNotNull(harness.store.lastActionError)
        harness.store.clearActionError()

        assertTrue(harness.store.discardWorktree("wt-2"))
        assertEquals(2, harness.worktreeListCalls)
        assertTrue(harness.store.currentState.worktrees.isEmpty())
        harness.store.close()
    }

    @Test
    fun swarmBoardRefreshPostCloseAndLiveNotification() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = DesktopStoreHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        assertTrue(harness.store.refreshSwarmStatus())
        assertTrue(harness.store.refreshSwarmBoard())
        assertEquals(1, harness.store.currentState.swarmBoardMessages.size)
        assertEquals("Initial status", harness.store.currentState.swarmBoardMessages.single().body)

        assertTrue(harness.store.postSwarmMessage("@worker check build"))
        assertEquals(2, harness.store.currentState.swarmBoardMessages.size)
        assertEquals("@worker check build", harness.store.currentState.swarmBoardMessages.last().body)

        harness.transport.emitNotification(
            "board/updated",
            buildJsonObject {
                put("sessionId", "session-1")
                put("treeId", "tree-1")
                put("headSeq", 3L)
                put("message", sampleBoardMessage(seq = 3L, from = "worker", body = "Build green"))
            },
        )
        advanceUntilIdle()
        assertEquals(3, harness.store.currentState.swarmBoardMessages.size)
        assertEquals(3L, harness.store.currentState.swarmStatus?.boardHeadSeq)

        assertTrue(harness.store.closeSwarm())
        assertEquals("CLOSED", harness.store.currentState.swarmStatus?.members?.single()?.state?.name)
        harness.store.close()
    }

    private class DesktopStoreHarness(dispatcher: CoroutineDispatcher) {
        private val sessions = linkedMapOf("session-1" to sampleSessionSummary("session-1", title = "Initial Thread"))
        private val activeWorktrees = linkedMapOf("wt-1" to sampleWorktree("wt-1"), "wt-2" to sampleWorktree("wt-2"))
        private val boardMessages = mutableListOf(sampleBoardMessage(seq = 1L, from = "coord", body = "Initial status"))
        private var swarmClosed = false

        var lastRenameUserSet: Boolean = false
        var lastCheckpointSession: String? = null
        var worktreeListCalls: Int = 0

        val transport = FixtureTransport(dispatcher = dispatcher, onRequest = ::handleRequest)
        val prefs = AppPreferences(InMemoryPreferencesStorage())
        val store = BothyStore(
            transportFactory = { transport },
            preferences = prefs,
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )

        private fun handleRequest(method: String, params: JsonObject): JsonObject = when (method) {
            "initialize" -> sampleInitializeResult(workspaceRoot = "/repo")
            "config/get" -> sampleConfigSnapshot()
            "session/list" -> buildJsonObject { put("items", JsonArray(sessions.values.toList())) }
            "session/read" -> readSession(params["sessionId"]?.jsonPrimitive?.content ?: "session-1")
            "session/subscribe" -> buildJsonObject { put("cursorSeq", 1L) }
            "session/updateMetadata" -> handleRename(params)
            "session/fork" -> handleFork(params)
            "checkpoint/list" -> handleCheckpoints(params)
            "worktree/list" -> handleWorktreeList()
            "worktree/diff" -> handleWorktreeDiff(params)
            "worktree/integrate" -> handleWorktreeIntegrate(params)
            "worktree/discard" -> handleWorktreeDiscard(params)
            "swarm/status" -> handleSwarmStatus(params)
            "swarm/board" -> handleSwarmBoard(params)
            "swarm/post" -> handleSwarmPost(params)
            "swarm/close" -> handleSwarmClose(params)
            else -> JsonObject(emptyMap())
        }

        private fun readSession(sid: String): JsonObject = sampleSessionRead(
            summary = sessions[sid] ?: sampleSessionSummary(sid),
            items = listOf(sampleSessionItem("$sid-u1", kind = "USER_MESSAGE", text = "Hello $sid")),
        )

        private fun handleRename(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            val title = params["title"]?.jsonPrimitive?.content.orEmpty()
            lastRenameUserSet = params["titleIsUserSet"]?.jsonPrimitive?.booleanOrNull == true
            val updated = sampleSessionSummary(sid, title = title)
            sessions[sid] = updated
            return updated
        }

        private fun handleFork(params: JsonObject): JsonObject {
            val title = params["title"]?.jsonPrimitive?.content ?: "Forked Thread"
            val forked = sampleSessionSummary("session-fork-1", title = title)
            sessions["session-fork-1"] = forked
            return forked
        }

        private fun handleCheckpoints(params: JsonObject): JsonObject {
            lastCheckpointSession = params["sessionId"]?.jsonPrimitive?.content
            return buildJsonObject {
                put(
                    "checkpoints",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("turnId", "turn-7")
                                put("sessionId", lastCheckpointSession ?: "session-1")
                                put("createdAtEpochMillis", 1_700_000_123_000L)
                                put("files", buildJsonArray { add(JsonPrimitive("src/App.kt")) })
                                put("undone", false)
                            },
                        )
                    },
                )
            }
        }

        private fun handleWorktreeList(): JsonObject {
            worktreeListCalls++
            return buildJsonObject { put("worktrees", JsonArray(activeWorktrees.values.toList())) }
        }

        private fun handleWorktreeDiff(params: JsonObject): JsonObject {
            val id = params["workspaceId"]?.jsonPrimitive?.content.orEmpty()
            return buildJsonObject {
                put("ok", true)
                put("workspaceId", id)
                put("branch", "swarm/$id")
                put("baseSha", "000111")
                put("changedFiles", buildJsonArray { add(JsonPrimitive("src/Desktop.kt")) })
                put("diff", "@@ -1 +1 @@\n+val desktop = true")
            }
        }

        private fun handleWorktreeIntegrate(params: JsonObject): JsonObject {
            val id = params["workspaceId"]?.jsonPrimitive?.content.orEmpty()
            val confirmed = params["confirm"]?.jsonPrimitive?.booleanOrNull == true
            if (!confirmed) {
                return buildJsonObject {
                    put("ok", false)
                    put("workspaceId", id)
                    put("requiresConfirmation", true)
                    put("message", "Confirmation required")
                }
            }
            activeWorktrees.remove(id)
            return buildJsonObject {
                put("ok", true)
                put("workspaceId", id)
                put("mergedSha", "abc123")
                put("message", "Merged")
            }
        }

        private fun handleWorktreeDiscard(params: JsonObject): JsonObject {
            val id = params["workspaceId"]?.jsonPrimitive?.content.orEmpty()
            val confirmed = params["confirm"]?.jsonPrimitive?.booleanOrNull == true
            if (id == "wt-locked" || !confirmed) {
                return buildJsonObject {
                    put("ok", false)
                    put("workspaceId", id)
                    put("discarded", false)
                    put("message", "Worktree is locked")
                }
            }
            activeWorktrees.remove(id)
            return buildJsonObject {
                put("ok", true)
                put("workspaceId", id)
                put("discarded", true)
                put("message", "Discarded")
            }
        }

        private fun handleSwarmStatus(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            val state = if (swarmClosed) "CLOSED" else "RUNNING"
            return buildJsonObject {
                put("sessionId", sid)
                put("treeId", "tree-1")
                put("boardHeadSeq", boardMessages.size.toLong())
                put(
                    "members",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("memberId", "m-1")
                                put("name", "worker")
                                put("preset", "coder")
                                put("sessionId", "s-worker")
                                put("state", state)
                            },
                        )
                    },
                )
            }
        }

        private fun handleSwarmBoard(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            return buildJsonObject {
                put("sessionId", sid)
                put("treeId", "tree-1")
                put("headSeq", boardMessages.size.toLong())
                put("messages", JsonArray(boardMessages.toList()))
            }
        }

        private fun handleSwarmPost(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            val body = params["body"]?.jsonPrimitive?.content.orEmpty()
            val nextSeq = boardMessages.size.toLong() + 1L
            boardMessages += sampleBoardMessage(seq = nextSeq, from = "user", body = body)
            return buildJsonObject {
                put("sessionId", sid)
                put("treeId", "tree-1")
                put("seq", nextSeq)
            }
        }

        private fun handleSwarmClose(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            swarmClosed = true
            return buildJsonObject {
                put("sessionId", sid)
                put("closedMemberIds", buildJsonArray { add(JsonPrimitive("m-1")) })
            }
        }
    }
}

private fun sampleWorktree(id: String): JsonObject = buildJsonObject {
    put("workspaceId", id)
    put("swarmId", "swarm-1")
    put("memberId", "m-1")
    put("role", "worker")
    put("baseSha", "000111")
    put("branch", "swarm/$id")
    put("checkoutPath", "/tmp/$id")
    put("state", "active")
    put("dirty", true)
    put("changedFiles", buildJsonArray { add(JsonPrimitive("src/Desktop.kt")) })
}

private fun sampleBoardMessage(seq: Long, from: String, body: String): JsonObject = buildJsonObject {
    put("seq", seq)
    put("fromMemberId", "member-$from")
    put("fromName", from)
    put("body", body)
    put("createdAtEpochMillis", 1_700_000_000_000L + seq)
}
