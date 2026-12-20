package dev.oai.client

import dev.oai.client.models.CreateSessionEventsParams
import dev.oai.client.models.OutcomeInput
import dev.oai.client.models.OutcomeParams
import dev.oai.client.models.SessionInputParam
import dev.oai.client.models.SessionInputParamAgentSessionInputClearOutcome
import dev.oai.client.models.SessionInputParamAgentSessionInputSetOutcome

/** Set or replace the evaluator for this hosted session. Each evaluation can consume tokens. */
suspend fun BetaAgentsSessionsResource.setOutcome(
    sessionId: String, model: String, criteria: String, maxIterations: Int = 1,
    options: RequestOptions = RequestOptions(),
): ApiResponse {
    require(maxIterations in 1..10 && criteria.isNotBlank() && model.isNotBlank())
    val outcome = OutcomeParams(model, OutcomeInput(criteria), maxIterations.toLong())
    val event = SessionInputParam(SessionInputParamAgentSessionInputSetOutcome(outcome = outcome))
    return events.create(sessionId, CreateSessionEventsParams(listOf(event)), options = options)
}

/** Stop pending evaluations and allow the writer to continue. */
suspend fun BetaAgentsSessionsResource.clearOutcome(
    sessionId: String, options: RequestOptions = RequestOptions(),
): ApiResponse {
    val event = SessionInputParam(SessionInputParamAgentSessionInputClearOutcome())
    return events.create(sessionId, CreateSessionEventsParams(listOf(event)), options = options)
}
