package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.QuestionAnswerMode
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.bothy.client.state.QuestionCardEntry
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/** Displays active or late-answerable `QuestionCards` projected from server state. */
@Composable
fun QuestionCardsWidget(
    entries: List<QuestionCardEntry>,
    onAnswer: suspend (UserQuestion, String) -> Boolean,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        entries.forEach { entry ->
            val q = entry.question
            key("${q.sessionId}:${q.runId}:${q.id}") {
                SingleQuestionCard(entry = entry, onAnswer = onAnswer)
            }
        }
    }
}

@Composable
private fun SingleQuestionCard(
    entry: QuestionCardEntry,
    onAnswer: suspend (UserQuestion, String) -> Boolean,
) {
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    val question = entry.question
    val mode = entry.mode
    var answerText by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }

    fun submitAnswer(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || submitting) return
        submitting = true
        scope.launch {
            try {
                if (onAnswer(question, trimmed) && answerText.trim() == trimmed) answerText = ""
            } finally {
                submitting = false
            }
        }
    }

    BothyCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = colors.elevated,
        borderColor = if (mode == QuestionAnswerMode.NONE) colors.border else colors.accent,
        contentPadding = PaddingValues(14.dp),
    ) {
        QuestionHeaderRow(title = question.title)
        Spacer(modifier = Modifier.height(6.dp))
        if (mode != QuestionAnswerMode.NONE) {
            QuestionAnswerForm(
                mode = mode,
                options = question.options,
                text = answerText,
                submitting = submitting,
                onTextChange = { answerText = it },
                onSubmit = ::submitAnswer,
            )
        } else {
            QuestionResolvedText(state = question.state)
        }
    }
}

@Composable
private fun QuestionResolvedText(state: String) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val statusText = if (state == "ANSWERED" || state == "ANSWER_RECEIVED") {
        strings.questionAnswered
    } else {
        strings.questionClosed
    }
    Text(
        text = statusText,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
        color = colors.muted,
    )
}

@Composable
private fun QuestionHeaderRow(title: String) {
    val colors = LocalBothyColors.current
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionAnswerForm(
    mode: QuestionAnswerMode,
    options: List<String>,
    text: String,
    submitting: Boolean,
    onTextChange: (String) -> Unit,
    onSubmit: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    Text(
        text = if (mode == QuestionAnswerMode.ACTIVE) strings.questionRunningHint else strings.questionEndedHint,
        style = MaterialTheme.typography.bodySmall,
    )
    if (options.isNotEmpty()) {
        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                AssistChip(
                    onClick = { onSubmit(option) },
                    enabled = !submitting,
                    label = { Text(option) },
                    colors = AssistChipDefaults.assistChipColors(containerColor = colors.accentSoft),
                    border = BorderStroke(1.dp, colors.border),
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(10.dp))
    QuestionInputRow(
        text = text,
        submitting = submitting,
        onTextChange = onTextChange,
        onSubmit = { onSubmit(text) },
    )
}

@Composable
private fun QuestionInputRow(
    text: String,
    submitting: Boolean,
    onTextChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            enabled = !submitting,
            singleLine = true,
            placeholder = { Text(strings.questionInputLabel, style = MaterialTheme.typography.bodyMedium) },
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.panel,
                unfocusedContainerColor = colors.panel,
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.border,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSubmit() }),
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Button(
            onClick = onSubmit,
            enabled = !submitting && text.isNotBlank(),
        ) {
            Text(strings.questionSubmit)
        }
    }
}
