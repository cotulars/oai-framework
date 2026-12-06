package dev.oai.agents

import dev.oai.client.models.AutoCodeInterpreterToolParam
import dev.oai.client.models.CodeInterpreterTool
import dev.oai.client.models.CodeInterpreterToolContainer
import dev.oai.client.models.FileSearchTool
import dev.oai.client.models.ImageGenTool
import dev.oai.client.models.MCPTool
import dev.oai.client.models.ProgrammaticToolCallingParam
import dev.oai.client.models.ToolSearchToolParam
import dev.oai.client.models.WebSearchTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Hosted File Search. As in the Python SDK, zero selects the service default. */
fun AgentBuilder<*, *>.fileSearch(tool: FileSearchTool, includeSearchResults: Boolean = false) {
    val maximum = tool.maxNumResults
    require(maximum == null || maximum in 0L..50L) { "Expected maxNumResults between 0 and 50" }
    hostedTools += if (maximum == 0L) JsonObject(tool.json - "max_num_results") else tool.json
    if (includeSearchResults) toolIncludes.add("file_search_call.results")
}

data class WebSearchImageSettings(val maxResults: Int? = null, val caption: Boolean? = null)

/** Requesting image results also includes web_search_call.results in the Responses output. */
fun AgentBuilder<*, *>.webSearch(
    tool: WebSearchTool = WebSearchTool(type = "web_search"),
    searchContentTypes: List<String>? = null,
    imageSettings: WebSearchImageSettings? = null
) {
    val config = buildJsonObject {
        put("search_context_size", "medium")
        tool.json.forEach { (k, v) -> put(k, v) }
        searchContentTypes?.let { put("search_content_types", JsonArray(it.map(::JsonPrimitive))) }
        imageSettings?.let { options ->
            put("image_settings", buildJsonObject {
                options.maxResults?.let { put("max_results", it) }
                options.caption?.let { put("caption", it) }
            })
        }
    }
    hostedTools += config
    if ((config["search_content_types"] as? JsonArray)?.contains(JsonPrimitive("image")) == true) {
        toolIncludes.add("web_search_call.results")
    }
}

/** Runs code in a hosted Responses container. No local interpreter is started. */
fun AgentBuilder<*, *>.codeInterpreter(
    tool: CodeInterpreterTool = CodeInterpreterTool(container = CodeInterpreterToolContainer(AutoCodeInterpreterToolParam()))
) {
    hostedTools += tool.json
}

fun AgentBuilder<*, *>.imageGeneration(tool: ImageGenTool = ImageGenTool()) {
    hostedTools += tool.json
}

/** The Responses service receives this definition, including any supplied MCP credentials. */
fun AgentBuilder<*, *>.hostedMcp(tool: MCPTool) {
    hostedTools += tool.json
}

fun AgentBuilder<*, *>.toolSearch(tool: ToolSearchToolParam = ToolSearchToolParam()) {
    hostedTools += tool.json
}

fun AgentBuilder<*, *>.programmaticToolCalling() {
    hostedTools += ProgrammaticToolCallingParam().json
}

internal fun AgentBuilder<*, *>.includingToolResults(): JsonObject {
    if (toolIncludes.isEmpty()) return settings
    val requested = (settings["include"] as? JsonArray).orEmpty() + toolIncludes.map(::JsonPrimitive)
    return JsonObject(settings + ("include" to JsonArray(requested.distinct())))
}
