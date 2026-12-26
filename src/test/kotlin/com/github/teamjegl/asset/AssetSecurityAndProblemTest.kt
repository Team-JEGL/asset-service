package com.github.teamjegl.asset

import com.github.teamjegl.asset.adapter.kafka.AssetOutboxRelay
import com.github.teamjegl.asset.domain.newId
import org.apache.kafka.clients.producer.ProducerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AssetSecurityAndProblemTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var db: JdbcClient

    @Autowired
    private lateinit var txTemplate: TransactionTemplate

    @Autowired
    private lateinit var mapper: ObjectMapper

    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `missing, invalid, wrong audience, expired, and bad-lifetime tokens return 401`() {
        val noAuth = send("GET", "/api/v1/me/inventory", null)
        assertEquals(401, noAuth.statusCode())
        assertEquals("Bearer", noAuth.headers().firstValue("WWW-Authenticate").orElse(""))
        assertEquals("AUTH_UNAUTHENTICATED", mapper.readTree(noAuth.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(noAuth.body()))

        val malformed = send("GET", "/api/v1/me/inventory", "not.a.jwt")
        assertEquals(401, malformed.statusCode())
        assertEquals("Bearer error=\"invalid_token\"", malformed.headers().firstValue("WWW-Authenticate").orElse(""))

        val now = Instant.now().epochSecond
        val wrongAud =
            MockIssuer.userToken(
                newId().toString(),
                "asset.inventory:read",
                overrides = mapOf("aud" to listOf("other-service")),
            )
        val expired =
            MockIssuer.userToken(
                newId().toString(),
                "asset.inventory:read",
                overrides = mapOf("iat" to now - 600, "exp" to now - 120),
            )
        val tooLongLived =
            MockIssuer.userToken(
                newId().toString(),
                "asset.inventory:read",
                overrides = mapOf("iat" to now, "exp" to now + 901),
            )
        val blankKid = MockIssuer.userToken(newId().toString(), "asset.inventory:read", kid = " ")

        listOf(wrongAud, expired, tooLongLived, blankKid).forEach { token ->
            val res = send("GET", "/api/v1/me/inventory", token)
            assertEquals(401, res.statusCode())
            assertEquals("AUTH_UNAUTHENTICATED", mapper.readTree(res.body()).get("code").asString())
            assertEquals(emptyList<String>(), ProblemContract.violations(res.body()))
        }
    }

    @Test
    fun `missing scope, service token on user or admin paths, and missing MFA return 403`() {
        val noScopeUser = MockIssuer.userToken(newId().toString(), "profile:read")
        val missingReadScope = send("GET", "/api/v1/me/inventory", noScopeUser)
        assertEquals(403, missingReadScope.statusCode())
        assertEquals("AUTH_INSUFFICIENT_SCOPE", mapper.readTree(missingReadScope.body()).get("code").asString())
        val wwwAuth = missingReadScope.headers().firstValue("WWW-Authenticate").orElse("")
        assertTrue(wwwAuth.contains("insufficient_scope") && wwwAuth.contains("asset.inventory:read"))
        assertEquals(emptyList<String>(), ProblemContract.violations(missingReadScope.body()))

        val serviceRead = MockIssuer.serviceToken("community-service", "asset.inventory:read")
        val serviceOnUser = send("GET", "/api/v1/me/inventory", serviceRead)
        assertEquals(403, serviceOnUser.statusCode())
        assertEquals("AUTH_FORBIDDEN", mapper.readTree(serviceOnUser.body()).get("code").asString())

        val serviceGrant = MockIssuer.serviceToken("community-service", "asset.item:grant")
        val serviceOnAdmin = send("POST", "/api/v1/admin/items/grants", serviceGrant)
        assertEquals(403, serviceOnAdmin.statusCode())
        assertEquals("AUTH_FORBIDDEN", mapper.readTree(serviceOnAdmin.body()).get("code").asString())

        val adminNoMfa = MockIssuer.userToken(newId().toString(), "asset.item:grant", mfa = false)
        val mfaRes = send("POST", "/api/v1/admin/items/grants", adminNoMfa)
        assertEquals(403, mfaRes.statusCode())
        assertEquals("AUTH_MFA_REQUIRED", mapper.readTree(mfaRes.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(mfaRes.body()))
    }

    @Test
    fun `decision order evaluates auth and MFA before feature flag OFF`() {
        val unauth = send("POST", "/api/v1/admin/items/grants", null)
        assertEquals(401, unauth.statusCode())

        val wrongScopeToken = MockIssuer.userToken(newId().toString(), "asset.inventory:read")
        val wrongScope = send("POST", "/api/v1/admin/items/grants", wrongScopeToken)
        assertEquals(403, wrongScope.statusCode())
        assertEquals("AUTH_INSUFFICIENT_SCOPE", mapper.readTree(wrongScope.body()).get("code").asString())

        val noMfaToken = MockIssuer.userToken(newId().toString(), "asset.item:grant", mfa = false)
        val noMfa = send("POST", "/api/v1/admin/items/grants", noMfaToken)
        assertEquals(403, noMfa.statusCode())
        assertEquals("AUTH_MFA_REQUIRED", mapper.readTree(noMfa.body()).get("code").asString())

        val withMfaToken = MockIssuer.userToken(newId().toString(), "asset.item:grant", mfa = true)
        val withMfa = send("POST", "/api/v1/admin/items/grants", withMfaToken)
        assertEquals(409, withMfa.statusCode())
        assertEquals("ASSET_FEATURE_DISABLED", mapper.readTree(withMfa.body()).get("code").asString())
    }

    @Test
    fun `unknown paths are denied and traceparent is propagated to Problem traceId`() {
        val token = MockIssuer.userToken(newId().toString(), "asset.inventory:read asset.item:grant", mfa = true)
        val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        val traceparent = "00-$traceId-00f067aa0ba902b7-01"

        val unknownAuthed = send("GET", "/api/v1/unknown", token, traceparent)
        assertEquals(403, unknownAuthed.statusCode())
        val unknownTree = mapper.readTree(unknownAuthed.body())
        assertEquals("AUTH_FORBIDDEN", unknownTree.get("code").asString())
        assertEquals(traceId, unknownTree.get("traceId").asString())
        assertEquals("/api/v1/unknown", unknownTree.get("instance").asString())
        assertEquals("urn:team-jegl:problem:auth-forbidden", unknownTree.get("type").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(unknownAuthed.body()))

        val candidate = MockIssuer.serviceToken("svc-community", "asset.opening:settle asset.opening:compensate")
        assertEquals(403, send("POST", "/api/v1/opening-reservations", candidate).statusCode())
        assertEquals(403, send("POST", "/api/v1/opening-reservations/${newId()}/compensate", candidate).statusCode())

        val deferredWallet = send("POST", "/api/v1/internal/wallets/issuances", token)
        assertEquals(403, deferredWallet.statusCode())
    }

    @Test
    fun `outbox relay publishes pending event with CloudEvents content-type and marks published`() {
        val eventId = newId()
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        db
            .sql(
                """
                INSERT INTO outbox_event (id, topic, partition_key, payload, created_at)
                VALUES (:id, 'asset.transaction.events', 'user-1', '{"specversion":"1.0"}', :createdAt)
                """.trimIndent(),
            ).param("id", eventId)
            .param("createdAt", now)
            .update()

        @Suppress("UNCHECKED_CAST")
        val kafka = mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
        val captured = mutableListOf<ProducerRecord<String, String>>()
        `when`(kafka.send(any<ProducerRecord<String, String>>())).thenAnswer { inv ->
            captured.add(inv.getArgument(0))
            CompletableFuture.completedFuture(mock(SendResult::class.java))
        }

        val relay = AssetOutboxRelay(db, kafka)
        txTemplate.executeWithoutResult { relay.publish() }

        verify(kafka).send(any<ProducerRecord<String, String>>())
        assertEquals(1, captured.size)
        val record = captured.single()
        assertEquals("asset.transaction.events", record.topic())
        assertEquals("user-1", record.key())
        assertEquals(
            "application/cloudevents+json; charset=UTF-8",
            String(record.headers().lastHeader("content-type").value(), Charsets.UTF_8),
        )
        val publishedAt =
            db
                .sql("SELECT published_at FROM outbox_event WHERE id = ?")
                .param(eventId)
                .query(OffsetDateTime::class.java)
                .single()
        assertNotNull(publishedAt)

        // Second call with no pending rows is a safe no-op
        txTemplate.executeWithoutResult { relay.publish() }
    }

    private fun send(
        method: String,
        path: String,
        token: String?,
        traceparent: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (traceparent != null) builder.header("traceparent", traceparent)
        when (method) {
            "GET" -> builder.GET()
            "POST" -> builder.POST(HttpRequest.BodyPublishers.noBody())
            else -> error("Unsupported method: $method")
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun register(registry: DynamicPropertyRegistry) {
            TestDatabase.register(registry)
        }
    }
}
