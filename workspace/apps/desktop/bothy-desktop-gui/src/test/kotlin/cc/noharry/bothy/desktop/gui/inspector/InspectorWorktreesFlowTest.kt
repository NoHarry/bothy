package cc.noharry.bothy.desktop.gui.inspector

import cc.noharry.bothy.client.protocol.WorktreeIntegrateResult
import cc.noharry.bothy.client.protocol.WorktreeSummaryDto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectorWorktreesFlowTest {

    @Test
    fun integrateRequestsConfirmationBeforeSendingConfirmTrue() = runBlocking {
        val wt = WorktreeSummaryDto(
            workspaceId = "wt-1",
            swarmId = "sw-1",
            memberId = "worker-a",
            role = "worker",
            baseSha = "000111",
            branch = "swarm/worker-a",
            checkoutPath = "/tmp/wt-1",
            state = "active",
            dirty = true,
            changedFiles = listOf("src/Main.kt", "src/Util.kt"),
        )
        val recordedCalls = mutableListOf<Pair<String, Boolean>>()
        val fakeIntegrate: suspend (String, Boolean) -> WorktreeIntegrateResult = { id, confirm ->
            recordedCalls += id to confirm
            if (!confirm) {
                WorktreeIntegrateResult(
                    ok = false,
                    workspaceId = id,
                    requiresConfirmation = true,
                    message = "Worktree has 2 uncommitted files.",
                )
            } else {
                WorktreeIntegrateResult(
                    ok = true,
                    workspaceId = id,
                    mergedSha = "deadbeef1234",
                    message = "Merged cleanly",
                )
            }
        }

        val first = runWorktreeIntegrateAttempt(wt, confirm = false, isZh = false, integrate = fakeIntegrate)
        assertEquals(listOf("wt-1" to false), recordedCalls)
        val needsConfirm = first as WorktreeIntegrateOutcome.NeedsConfirmation
        assertEquals(listOf("src/Main.kt", "src/Util.kt"), needsConfirm.pending.changedFiles)
        assertEquals("Worktree has 2 uncommitted files.", needsConfirm.pending.message)

        val second = runWorktreeIntegrateAttempt(wt, confirm = true, isZh = false, integrate = fakeIntegrate)
        assertEquals(listOf("wt-1" to false, "wt-1" to true), recordedCalls)
        val completed = second as WorktreeIntegrateOutcome.Completed
        assertTrue(completed.refreshGit)
        assertTrue("deadbeef" in completed.notice)
    }

    @Test
    fun integrateSurfacesMergeConflictsCleanlyOnFailure() = runBlocking {
        val wt = WorktreeSummaryDto(
            workspaceId = "wt-conflict",
            swarmId = "sw-1",
            memberId = "worker-b",
            role = "worker",
            baseSha = "000111",
            branch = "swarm/worker-b",
            checkoutPath = "/tmp/wt-conflict",
            state = "active",
        )
        val outcome = runWorktreeIntegrateAttempt(wt, confirm = true, isZh = false) { id, _ ->
            WorktreeIntegrateResult(
                ok = false,
                workspaceId = id,
                conflicts = listOf("src/App.kt"),
                preserved = true,
                message = "Merge conflict",
            )
        }
        val failed = outcome as WorktreeIntegrateOutcome.Failed
        assertTrue("src/App.kt" in failed.notice)
    }
}
