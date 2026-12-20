package dev.oai.client.chatgpt

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyOperation
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import java.time.Instant

/** Use the issuer, clientId and subject together to look up a local user. */
class ChatGPTIdentity internal constructor(
    val clientId: String,
    val subject: String,
    val email: String?,
    val emailVerified: Boolean,
    val name: String?,
    val picture: String?,
    val sessionId: String?,
) {
    val issuer: String get() = ISSUER
}

/** Only server-published keys are trusted. No key or URL from the JWT header is used as a trust anchor. */
internal fun verifyIdentity(
    idToken: String,
    jwks: String,
    clientId: String,
    nonce: String,
    now: Instant,
    refreshing: Boolean,
): ChatGPTIdentity = try {
    val token = SignedJWT.parse(idToken)
    val header = token.header
    require(header.algorithm == JWSAlgorithm.RS256 && !header.keyID.isNullOrBlank())
    val key = JWKSet.parse(jwks).keys.single { it.keyID == header.keyID } as RSAKey
    require(!key.isPrivate && key.size() >= 2048)
    require(key.keyUse == null || key.keyUse == KeyUse.SIGNATURE)
    require(key.keyOperations == null || KeyOperation.VERIFY in key.keyOperations)
    require(key.algorithm == null || key.algorithm == JWSAlgorithm.RS256)
    require(token.verify(RSASSAVerifier(key.toRSAPublicKey())))

    val claims = token.jwtClaimsSet
    require(claims.issuer == ISSUER && claims.audience == listOf(clientId))
    if ("azp" in claims.claims) require(claims.getStringClaim("azp") == clientId)
    require(!claims.subject.isNullOrBlank())
    val issued = requireNotNull(claims.issueTime).toInstant()
    val expiry = requireNotNull(claims.expirationTime).toInstant()
    require(issued <= now.plusSeconds(5) && expiry > now.minusSeconds(5) && issued < expiry)
    claims.notBeforeTime?.let { require(it.toInstant() <= now.plusSeconds(5)) }
    if (!refreshing || "nonce" in claims.claims) require(claims.getStringClaim("nonce") == nonce)
    val sid = claims.getStringClaim("sid")
    if ("sid" in claims.claims) require(!sid.isNullOrBlank())
    ChatGPTIdentity(clientId, claims.subject, claims.getStringClaim("email"),
        claims.getBooleanClaim("email_verified") == true, claims.getStringClaim("name"),
        claims.getStringClaim("picture"), sid)
} catch (_: Exception) {
    // Never expose the JWT or the parser's diagnostics.
    throw ChatGPTAuthException("invalid_id_token")
}
