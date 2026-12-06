package dev.oai.agents

import kotlinx.serialization.json.*

/**
 * Opt-in handler for a Responses tool with a protocol-specific result.
 * The SDK does not run commands or acknowledge safety checks on the application's behalf.
 */
class NativeTool<C>(
    val definition: JsonObject,
    val needsApproval: Boolean = true,
    val timeoutMillis: Long? = null,
    private val execute: suspend (context: C, item: JsonObject) -> JsonObject,
) {
    val type: String = definition.requireStr("type")
    private val named = type == "custom" || type == "function"
    val name: String = if (named) definition.requireStr("name") else type
    internal val callType = when (type) {
        "function" -> "function_call"
        "custom" -> "custom_tool_call"
        "computer", "computer_use_preview" -> "computer_call"
        "apply_patch" -> "apply_patch_call"
        "shell" -> "shell_call"
        "local_shell" -> "local_shell_call"
        else -> throw IllegalArgumentException("Unsupported local tool: $type")
    }

    internal fun matches(item: JsonObject) =
        item.str("type") == callType && (!named || item.str("name") == name)

    internal suspend fun result(context: C, call: Approval): JsonObject =
        JsonObject(callWithTimeout(name, timeoutMillis) { execute(context, call.arguments) } + mapOf(
            "type" to JsonPrimitive("${callType}_output"), "call_id" to JsonPrimitive(call.id),
        ))
}

/** Some tool protocols cannot express a declined action as a valid output. */
class NativeToolRejected(val call: Approval) : RuntimeException("Local tool was declined")
