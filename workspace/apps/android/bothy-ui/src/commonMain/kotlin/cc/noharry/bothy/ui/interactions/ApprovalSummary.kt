package cc.noharry.bothy.ui.interactions

import cc.noharry.bothy.client.state.ApprovalEvidence
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.LosslessJsonObject
import cc.noharry.bothy.client.state.LosslessJsonString
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.client.state.formatLosslessJson
import cc.noharry.bothy.client.state.tryParseLosslessJson

private val COMMAND_KEYS: List<String> = listOf("command", "cmd", "script", "shell")
private val PATH_KEYS: List<String> = listOf("path", "file_path", "filePath", "target", "target_path", "uri", "url")

/** Structured, human-readable summary derived from [PendingApproval], [ApprovalEvidence], and reverse RPC metadata. */
data class ApprovalDisplaySummary(
    val toolName: String,
    val domain: String,
    val riskLevel: String?,
    val description: String?,
    val command: String?,
    val path: String?,
    val formattedArgs: String?,
) {
    val hasExtractedDetails: Boolean
        get() = !command.isNullOrEmpty() || !path.isNullOrEmpty() || !description.isNullOrEmpty()
}

/** Builds an [ApprovalDisplaySummary] without lossy numeric conversion. */
fun buildApprovalSummary(
    state: BothyState,
    approval: PendingApproval,
): ApprovalDisplaySummary {
    val evidence: ApprovalEvidence? = state.approvalEvidenceFor(approval.threadId, approval.pendingId)
    val reverseReq = state.reverseApprovalFor(approval.threadId, approval.pendingId)
    val rawArgs = approval.argumentsJson?.trim()?.takeIf { it.isNotEmpty() }
    val parsed = rawArgs?.let { tryParseLosslessJson(it) } as? LosslessJsonObject
    val description = reverseReq?.reason?.trim()?.takeIf { it.isNotEmpty() }
        ?: evidence?.observedDescription?.trim()?.takeIf { it.isNotEmpty() }
    val riskLevel = evidence?.observedRiskLevel?.trim()?.takeIf { it.isNotEmpty() }

    return ApprovalDisplaySummary(
        toolName = approval.toolName.trim().ifEmpty { evidence?.observedToolName?.trim().orEmpty() },
        domain = approval.domain.trim().ifEmpty { evidence?.observedDomain?.trim().orEmpty() },
        riskLevel = riskLevel,
        description = description,
        command = extractFirstString(parsed, COMMAND_KEYS),
        path = extractFirstString(parsed, PATH_KEYS),
        formattedArgs = rawArgs?.let { prettyApprovalJson(it) },
    )
}

private fun extractFirstString(obj: LosslessJsonObject?, keys: List<String>): String? {
    if (obj == null) return null
    for (key in keys) {
        val value = obj.entries.firstOrNull { it.first == key }?.second as? LosslessJsonString
        val trimmed = value?.value?.trim()
        if (!trimmed.isNullOrEmpty()) return trimmed
    }
    return null
}

private fun prettyApprovalJson(raw: String): String = try {
    formatLosslessJson(raw)
} catch (_: Throwable) {
    // Preserve raw arguments text verbatim when lossless JSON formatting fails.
    raw
}
