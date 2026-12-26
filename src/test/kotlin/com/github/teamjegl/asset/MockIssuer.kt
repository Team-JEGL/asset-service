package com.github.teamjegl.asset

import com.github.teamjegl.asset.domain.newId
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant

object MockIssuer {
    private val key = RSAKeyGenerator(2048).keyID("asset-test-key").generate()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/jwks") { exchange ->
                val json = JWKSet(key.toPublicJWK()).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, json.size.toLong())
                exchange.responseBody.use { it.write(json) }
            }
            start()
        }

    val issuer: String = "http://127.0.0.1:${server.address.port}"
    val jwks: String = "$issuer/jwks"

    fun userToken(
        userId: String,
        scope: String,
        mfa: Boolean = false,
        overrides: Map<String, Any> = emptyMap(),
        kid: String = key.keyID,
    ): String {
        val now = Instant.now().epochSecond
        val claims =
            mutableMapOf<String, Any>(
                "iss" to issuer,
                "sub" to userId,
                "aud" to listOf("asset-service", "another-service"),
                "exp" to now + 600,
                "iat" to now,
                "jti" to newId().toString(),
                "scope" to scope,
                "client_id" to "web-bff",
                "roles" to if (mfa) listOf("ADMIN") else listOf("MEMBER"),
                "sid" to newId().toString(),
                "auth_time" to now,
                "amr" to if (mfa) listOf("pwd", "mfa") else listOf("pwd"),
            )
        claims.putAll(overrides)
        return sign(claims, kid)
    }

    fun serviceToken(
        clientId: String,
        scope: String,
        overrides: Map<String, Any> = emptyMap(),
        kid: String = key.keyID,
    ): String {
        val now = Instant.now().epochSecond
        val claims =
            mutableMapOf<String, Any>(
                "iss" to issuer,
                "sub" to clientId,
                "aud" to listOf("asset-service"),
                "exp" to now + 600,
                "iat" to now,
                "jti" to newId().toString(),
                "scope" to scope,
                "client_id" to clientId,
            )
        claims.putAll(overrides)
        return sign(claims, kid)
    }

    private fun sign(
        claims: Map<String, Any>,
        kid: String,
    ): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID(kid)
                .type(JOSEObjectType("at+jwt"))
                .build()
        return JWSObject(header, Payload(claims)).apply { sign(RSASSASigner(key)) }.serialize()
    }
}
