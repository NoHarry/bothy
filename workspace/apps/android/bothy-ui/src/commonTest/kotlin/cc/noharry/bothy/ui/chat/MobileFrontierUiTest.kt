package cc.noharry.bothy.ui.chat

import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.TodoItem
import cc.noharry.bothy.client.state.TodoStatus
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobileFrontierUiTest {
    @Test
    fun summarizeMobileTodosComputesCountsPreviewAndStatusSymbols() {
        val empty = summarizeMobileTodos(emptyList())
        assertEquals(0, empty.total)
        assertEquals(0f, empty.fraction)
        assertFalse(empty.allCompleted)
        assertNull(resolveTodoCollapsedPreview(empty, isZh = false))

        val activeList = listOf(
            TodoItem("1", "Inspect files", TodoStatus.COMPLETED),
            TodoItem("2", "Implement Plan Mode", TodoStatus.IN_PROGRESS),
            TodoItem("3", "Verify iOS simulator", TodoStatus.PENDING),
        )
        val activeSummary = summarizeMobileTodos(activeList)
        assertEquals(3, activeSummary.total)
        assertEquals(1, activeSummary.completed)
        assertEquals(1, activeSummary.inProgress)
        assertEquals(1, activeSummary.pending)
        assertEquals("Implement Plan Mode", activeSummary.activeItem?.content)
        assertEquals("Tasks · 1/3", formatTodoHeaderTitle(activeSummary, isZh = false))
        assertEquals("任务 · 1/3", formatTodoHeaderTitle(activeSummary, isZh = true))
        assertEquals("Implement Plan Mode", resolveTodoCollapsedPreview(activeSummary, isZh = false))

        val doneSummary = summarizeMobileTodos(
            listOf(
                TodoItem("1", "Inspect", TodoStatus.COMPLETED),
                TodoItem("2", "Verify", TodoStatus.COMPLETED),
            ),
        )
        assertTrue(doneSummary.allCompleted)
        assertEquals(1f, doneSummary.fraction)
        assertEquals("All completed", resolveTodoCollapsedPreview(doneSummary, isZh = false))
        assertEquals("全部已完成", resolveTodoCollapsedPreview(doneSummary, isZh = true))

        assertEquals("✓", todoStatusIndicator(TodoStatus.COMPLETED))
        assertEquals("●", todoStatusIndicator(TodoStatus.IN_PROGRESS))
        assertEquals("○", todoStatusIndicator(TodoStatus.PENDING))
    }

    @Test
    fun resolveComposerPlanModeStateReflectsModeRunningAndLocale() {
        val agentEn = resolveComposerPlanModeState(planMode = false, isRunning = false, strings = AppStrings.EN)
        assertEquals("Agent", agentEn.modeLabel)
        assertNull(agentEn.badgeLabel)
        assertFalse(agentEn.accentActive)
        assertEquals(AppStrings.EN.composerHint, agentEn.placeholderHint)

        val planEn = resolveComposerPlanModeState(planMode = true, isRunning = false, strings = AppStrings.EN)
        assertEquals("Plan", planEn.modeLabel)
        assertEquals("Plan · Read-only", planEn.badgeLabel)
        assertTrue(planEn.accentActive)
        assertTrue(planEn.placeholderHint.contains("plan", ignoreCase = true))

        val planRunningEn = resolveComposerPlanModeState(planMode = true, isRunning = true, strings = AppStrings.EN)
        assertEquals(AppStrings.EN.composerSteerHint, planRunningEn.placeholderHint)

        val planZh = resolveComposerPlanModeState(planMode = true, isRunning = false, strings = AppStrings.ZH)
        assertEquals("规划", planZh.modeLabel)
        assertEquals("规划模式 · 只读", planZh.badgeLabel)
        assertTrue(planZh.accentActive)
    }

    @Test
    fun executeComposerSubmissionPreservesDraftWhenSteerRejectedAndClearsWhenAccepted() = runSuspend {
        var draft = "Focus on iOS tests first"
        var cleared = false
        val rejected = executeComposerSubmission(
            submittedText = draft,
            isRunning = true,
            currentText = { draft },
            onClearText = {
                cleared = true
                draft = ""
            },
            onSend = { error("onSend should not be called while running") },
            onSteer = { false },
        )
        assertFalse(rejected)
        assertFalse(cleared)
        assertEquals("Focus on iOS tests first", draft)

        val accepted = executeComposerSubmission(
            submittedText = draft,
            isRunning = true,
            currentText = { draft },
            onClearText = {
                cleared = true
                draft = ""
            },
            onSend = { error("onSend should not be called while running") },
            onSteer = { true },
        )
        assertTrue(accepted)
        assertTrue(cleared)
        assertEquals("", draft)
    }

    @Test
    fun executeComposerSubmissionPreservesEditedOrFailedDraftAndDispatchesIdleSend() = runSuspend {
        var editedDraft = "Initial steer"
        var editedCleared = false
        val acceptedWhileEdited = executeComposerSubmission(
            submittedText = "Initial steer",
            isRunning = true,
            currentText = { editedDraft },
            onClearText = { editedCleared = true },
            onSend = { false },
            onSteer = {
                editedDraft = "User kept typing new text"
                true
            },
        )
        assertTrue(acceptedWhileEdited)
        assertFalse(editedCleared)
        assertEquals("User kept typing new text", editedDraft)

        var failedDraft = "Keep this on error"
        assertFailsWith<IllegalStateException> {
            executeComposerSubmission(
                submittedText = failedDraft,
                isRunning = true,
                currentText = { failedDraft },
                onClearText = { failedDraft = "" },
                onSend = { false },
                onSteer = { throw IllegalStateException("network dropped") },
            )
        }
        assertEquals("Keep this on error", failedDraft)

        var sendDraft = "Hello"
        val sent = executeComposerSubmission(
            submittedText = sendDraft,
            isRunning = false,
            currentText = { sendDraft },
            onClearText = { sendDraft = "" },
            onSend = { it == "Hello" },
            onSteer = { error("onSteer should not be called while idle") },
        )
        assertTrue(sent)
        assertEquals("", sendDraft)
    }

    private fun runSuspend(block: suspend () -> Unit) {
        var outcome: Result<Unit>? = null
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Unit>) {
                    outcome = result
                }
            },
        )
        checkNotNull(outcome) { "Expected synchronous coroutine completion." }.getOrThrow()
    }
}
