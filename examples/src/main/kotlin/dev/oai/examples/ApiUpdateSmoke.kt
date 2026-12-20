package dev.oai.examples

import dev.oai.client.*
import dev.oai.client.models.*
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin

/** One short decision request. The three answer variants exercise the typed parser. */
internal suspend fun checkDecisions(client: OpenAIClient) {
    val response = client.decisions.create(DecisionRequest(
        model = "gpt-6-luna",
        input = DecisionInput("The blue lamp arrived broken. It does not turn on."),
        questions = listOf(
            QuestionParam(QuestionParamPredicate(name = "broken",
                instructions = QuestionParamPredicateInstructions("Is the item broken?"))),
            QuestionParam(QuestionParamChoice(name = "color",
                instructions = QuestionParamChoiceInstructions("What color is the lamp?"),
                choices = listOf("red", "blue").map { ChoiceOptionParam(ChoiceValueParam(it)) })),
            QuestionParam(QuestionParamScore(name = "severity",
                instructions = QuestionParamScoreInstructions("How severe is the damage?"),
                levels = listOf("undamaged", "cosmetic", "unusable").map { ScoreLevelParam(it) })),
        ),
    ))
    println("Decisions usage " + response.usage?.json)
    val answers = requireNotNull(response.answers).map { it.variant }
    check((answers[0] as AnswerResourcePredicate).probability!! > 0.5)
    check((answers[1] as AnswerResourceChoice).choice?.asString() == "blue")
    check((answers[2] as AnswerResourceScore).score!! > 1.0)
}

private val format = InputAudioFormat(RawAudioFormatParam(sampleRate = 24_000))

/** One second of synthetic PCM. Does not record or read a file. */
private fun tone(): ByteArray {
    val buffer = ByteBuffer.allocate(48_000).order(ByteOrder.LITTLE_ENDIAN)
    repeat(24_000) { buffer.putShort((8_000 * sin(2 * PI * it * 440 / 24_000)).toInt().toShort()) }
    return buffer.array()
}

internal suspend fun checkAudioInput(client: OpenAIClient) {
    val audio = InputAudioUrlParam(
        audioUrl = "data:audio/pcm;base64," + Base64.getEncoder().encodeToString(tone()), format = format,
    )
    val message = ResponsesAudioUserMessage(content = listOf(
        ResponsesUserInputContent(InputTextContentParam(text = "Is this a tone or speech? Answer one word.")),
        ResponsesUserInputContent(InputAudioParam(audio)),
    ))
    val response = client.responses.create(CreateResponse(
        model = "gpt-6.3-astra", store = false, maxOutputTokens = 256, reasoning = Reasoning(effort = "low"),
        input = InputParam.fromListOfResponsesAudioInputItem(listOf(ResponsesAudioInputItem(message))),
    ))
    println("Astra usage " + response.usage?.json)
    check(response.status == "completed" && response.outputText.contains("tone", ignoreCase = true))
}

internal suspend fun checkAudioBuffer(client: OpenAIClient) {
    client.responses.connect().use { session ->
        suspend fun expect(bufferId: String, type: String) {
            val event = session.receive()
            check(event.type == type && event.raw["buffer_id"] == JsonPrimitive(bufferId)) {
                "Unexpected Responses buffer event " + event.type
            }
        }
        session.createAudioBuffer("clip", format)
        expect("clip", "content_part_buffer.created")
        session.appendAudioBuffer("clip", tone())
        expect("clip", "content_part_buffer.appended")
        session.deleteAudioBuffer("clip")
        expect("clip", "content_part_buffer.deleted")

        session.createAudioBuffer("tone", format)
        expect("tone", "content_part_buffer.created")
        val pcm = tone()
        for (offset in pcm.indices step 24_000) {
            session.appendAudioBuffer("tone", pcm.copyOfRange(offset, offset + 24_000))
            expect("tone", "content_part_buffer.appended")
        }
        session.create(ResponsesClientEventResponseCreate(
            model = "gpt-6.3-astra", store = false, maxOutputTokens = 256, reasoning = Reasoning(effort = "low"),
            input = bufferedAudioInput("tone", "Is this a tone or speech? Answer one word."),
        ))
        while (true) {
            when (val event = session.receive()) {
                is ResponsesEvent.Completed -> {
                    val response = Response(event.response)
                    println("Buffered audio usage " + response.usage?.json)
                    check(response.outputText.contains("tone", ignoreCase = true))
                    break
                }
                is ResponsesEvent.Error, is ResponsesEvent.Failed, is ResponsesEvent.Incomplete ->
                    error("Buffered audio failed: " + event.type)
                else -> Unit
            }
        }
    }
}
