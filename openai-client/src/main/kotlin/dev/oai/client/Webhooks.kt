package dev.oai.client

import java.security.MessageDigest
import java.time.Clock
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.*

class InvalidWebhookSignature(message: String) : SecurityException(message)

private fun defaultSecret(): String = requireNotNull(System.getenv("OPENAI_WEBHOOK_SECRET")) {
    "Supply a webhook secret or set OPENAI_WEBHOOK_SECRET"
}

/** Verify the unmodified HTTP body before parsing it. Deduplicate deliveries by webhook-id separately. */
fun WebhooksResource.verifySignature(
    payload: ByteArray,
    headers: Map<String, String>,
    secret: String = defaultSecret(),
    toleranceSeconds: Int = 300,
    clock: Clock = Clock.systemUTC(),
) {
    require(toleranceSeconds >= 0)
    fun header(name: String) = headers.entries.singleOrNull { it.key.equals(name, true) }?.value
        ?.takeIf { it.isNotBlank() } ?: throw InvalidWebhookSignature("Missing or ambiguous $name")
    val timestamp = header("webhook-timestamp")
    val now = clock.instant().epochSecond
    val time = timestamp.toLongOrNull() ?: throw InvalidWebhookSignature("Invalid timestamp")
    if (time !in now - toleranceSeconds..now + toleranceSeconds)
        throw InvalidWebhookSignature("Timestamp outside replay window")

    val key = if (secret.startsWith("whsec_")) Base64.getDecoder().decode(secret.substring(6))
              else secret.encodeToByteArray()
    require(key.isNotEmpty()) { "Empty webhook secret" }
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    mac.update("${header("webhook-id")}.$timestamp.".encodeToByteArray())
    val expected = Base64.getEncoder().encode(mac.doFinal(payload))
    if (header("webhook-signature").split(Regex("\\s+")).none {
        MessageDigest.isEqual(expected, it.removePrefix("v1,").encodeToByteArray())
    }) throw InvalidWebhookSignature("Webhook signature mismatch")
    payload.decodeToString(throwOnInvalidSequence = true)
}

fun WebhooksResource.unwrap(
    payload: ByteArray,
    headers: Map<String, String>,
    secret: String = defaultSecret(),
    toleranceSeconds: Int = 300,
    clock: Clock = Clock.systemUTC(),
): JsonObject {
    val body = payload.copyOf()
    verifySignature(body, headers, secret, toleranceSeconds, clock)
    return Json.parseToJsonElement(body.decodeToString()).jsonObject
}

/** Known event types expose a typed variant. Unknown events still retain the signed JSON. */
fun WebhooksResource.unwrapEvent(
    payload: ByteArray,
    headers: Map<String, String>,
    secret: String = defaultSecret(),
    toleranceSeconds: Int = 300,
    clock: Clock = Clock.systemUTC(),
): dev.oai.client.models.WebhookEvent =
    dev.oai.client.models.WebhookEvent(unwrap(payload, headers, secret, toleranceSeconds, clock))
