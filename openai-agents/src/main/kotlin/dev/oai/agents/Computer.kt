package dev.oai.agents

import dev.oai.client.models.ComputerAction
import dev.oai.client.models.ComputerCallSafetyCheckParam
import dev.oai.client.models.ComputerScreenshotImage
import dev.oai.client.models.ComputerTool
import dev.oai.client.models.ComputerToolCall
import dev.oai.client.models.ComputerToolCallOutput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A lease on the application's own isolated computer. Closing releases the lease after one batch. */
interface Computer : AutoCloseable {
    suspend fun perform(action: ComputerAction)
    suspend fun screenshot(): ComputerScreenshotImage
}

/** No built-in desktop access. Call approval and pending safety checks are separate decisions. */
fun <C> AgentBuilder<C, *>.computer(
    needsApproval: Boolean = true,
    timeoutMillis: Long? = null,
    approveChecks: suspend (C, ComputerToolCall, List<ComputerCallSafetyCheckParam>) -> Boolean = { _, _, _ -> false },
    acquire: suspend (C) -> Computer,
) {
    nativeTools += NativeTool(ComputerTool().json, needsApproval, timeoutMillis) { context, item ->
        val call = ComputerToolCall(item)
        val id = requireNotNull(call.callId)
        require(call.action == null || call.actions == null) { "Ambiguous computer action batch" }
        val actions = call.actions ?: listOfNotNull(call.action)
        require(actions.isNotEmpty() && actions.all { it.variant != null }) { "Unknown or missing computer action" }
        val checks = call.pendingSafetyChecks.orEmpty()
        if (checks.isNotEmpty()) {
            require(checks.all { !it.id.isNullOrBlank() })
            if (!approveChecks(context, call, checks)) throw SecurityException("Computer safety checks were declined")
        }
        currentCoroutineContext().ensureActive()
        acquire(context).use { computer ->
            for (action in actions) {
                currentCoroutineContext().ensureActive()
                computer.perform(action)
            }
            val image = computer.screenshot()
            require(image.imageUrl.isNullOrBlank() xor image.fileId.isNullOrBlank()) {
                "Supply either a screenshot URL or a file ID"
            }
            ComputerToolCallOutput(callId = id, output = image, acknowledgedSafetyChecks = checks).json
        }
    }
}
