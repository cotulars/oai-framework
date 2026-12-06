package dev.oai.examples

import dev.oai.agents.*
import dev.oai.client.*
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneOffset

fun main(args: Array<String>) = runBlocking {
    val model = System.getenv("OPENAI_MODEL") ?: "gpt-4.1-mini"
    OpenAIClient().use { client ->
        if (args.firstOrNull() == "agent") {
            val calendar = agent<Unit>("Calendar", model) {
                instructions = "Use today to get the current date in UTC."
                tool("today", "Read today's UTC date") { _, _ -> LocalDate.now(ZoneOffset.UTC).toString() }
            }
            when (val result = Runner(client).run(calendar, "What day is it?", Unit)) {
                is RunResult.Completed -> println(result.output)
                is RunResult.Pending -> error("Unexpected approval request")
            }
        } else {
            client.responses.stream(model, args.joinToString(" ").ifEmpty { "Say hello." }).collect {
                if (it is ResponsesEvent.TextDelta) print(it.delta)
            }
            println()
        }
    }
}
