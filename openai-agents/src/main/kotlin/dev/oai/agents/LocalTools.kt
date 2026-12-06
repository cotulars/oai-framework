package dev.oai.agents

import dev.oai.client.models.ApplyPatchToolCall
import dev.oai.client.models.ApplyPatchToolParam
import dev.oai.client.models.LocalShellToolCall
import dev.oai.client.models.LocalShellToolParam
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Register an application-owned handler for the legacy local_shell protocol. Never starts a process. */
fun <C> AgentBuilder<C, *>.localShell(
    needsApproval: Boolean = true,
    timeoutMillis: Long? = null,
    handler: suspend (C, LocalShellToolCall) -> String
) {
    nativeTools += NativeTool(LocalShellToolParam().json, needsApproval, timeoutMillis) { context, item ->
        val call = LocalShellToolCall(item)
        require(call.action?.type == "exec" && !call.action?.command.isNullOrEmpty()) { "Invalid local shell action" }
        val output = handler(context, call)
        buildJsonObject { put("output", output) }
    }
}

data class ApplyPatchResult(val success: Boolean, val output: String? = null)

/** The handler resolves and validates the target and chooses whether to persist the result of [applyDiff]. */
fun <C> AgentBuilder<C, *>.applyPatch(
    tool: ApplyPatchToolParam = ApplyPatchToolParam(),
    needsApproval: Boolean = true,
    timeoutMillis: Long? = null,
    handler: suspend (C, ApplyPatchToolCall) -> ApplyPatchResult
) {
    require(tool.type == "apply_patch")
    nativeTools += NativeTool(tool.json, needsApproval, timeoutMillis) { context, item ->
        val call = ApplyPatchToolCall(item)
        requireNotNull(call.operation?.variant) { "Unsupported apply_patch operation" }
        val result = handler(context, call)
        buildJsonObject {
            put("status", if (result.success) "completed" else "failed")
            result.output?.let { put("output", it) }
        }
    }
}
