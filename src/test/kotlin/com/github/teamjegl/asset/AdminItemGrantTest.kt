package com.github.teamjegl.asset

import com.github.teamjegl.asset.application.AdminAuditStore
import com.github.teamjegl.asset.application.AdminGrantService
import com.github.teamjegl.asset.application.IdempotencyScope
import com.github.teamjegl.asset.application.IdempotencyStore
import com.github.teamjegl.asset.application.ItemStore
import com.github.teamjegl.asset.domain.AdminGrantCommand
import com.github.teamjegl.asset.domain.EntitlementEffectType
import com.github.teamjegl.asset.domain.GrantOutcome
import com.github.teamjegl.asset.domain.GrantReasonCode
import com.github.teamjegl.asset.domain.ItemActionPolicies
import com.github.teamjegl.asset.domain.ItemBinding
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.ItemInstanceType
import com.github.teamjegl.asset.domain.ItemKind
import com.github.teamjegl.asset.domain.ItemLedgerAction
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminItemGrantFlagOffTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var db: JdbcClient

    @Autowired
    private lateinit var mapper: ObjectMapper

    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `flag is OFF by default and returns 409 ASSET_FEATURE_DISABLED with zero DB writes`() {
        val itemsBefore = countRows("inventory_item")
        val ledgerBefore = countRows("item_ledger_entry")
        val auditBefore = countRows("admin_audit_record")
        val idemBefore = countRows("idempotency_record")

        val adminToken = MockIssuer.userToken(newId().toString(), "asset.item:grant", mfa = true)
        val noKeyRes =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/admin/items/grants"))
                    .header("Authorization", "Bearer $adminToken")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(409, noKeyRes.statusCode())
        assertEquals("ASSET_FEATURE_DISABLED", mapper.readTree(noKeyRes.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(noKeyRes.body()))

        assertEquals(itemsBefore, countRows("inventory_item"))
        assertEquals(ledgerBefore, countRows("item_ledger_entry"))
        assertEquals(auditBefore, countRows("admin_audit_record"))
        assertEquals(idemBefore, countRows("idempotency_record"))
    }

    private fun countRows(table: String): Long =
        db.sql("SELECT COUNT(*) FROM $table").query(Long::class.javaObjectType).single()

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun register(registry: DynamicPropertyRegistry) {
            TestDatabase.register(registry)
        }
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.admin-item-grant.enabled=true",
        "asset.admin-item-grant.allowed-definition-ids=" +
            "0195789a-2000-7000-8000-000000000001,0195789a-2000-7000-8000-000000000099",
    ],
)
class AdminItemGrantTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var itemStore: ItemStore

    @Autowired
    private lateinit var idempotencyStore: IdempotencyStore

    @Autowired
    private lateinit var adminAuditStore: AdminAuditStore

    @Autowired
    private lateinit var db: JdbcClient

    @Autowired
    private lateinit var txTemplate: TransactionTemplate

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var clock: Clock

    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `grant creates item, ledger, V41-C2 audit without note, and append-only triggers block mutation`() {
        ensureDefinition(ALLOWED_DEF_ID, "opening-ticket-allowed", active = true)
        val adminId = newId()
        val recipientId = newId()
        val grantId = newId()
        val secretNote = "internal operator note that must never reach audit"
        val body = grantPayload(recipientId, ALLOWED_DEF_ID, "E2E_TEST_SETUP", secretNote)

        val res = postGrant(adminId, grantId, body)
        assertEquals(201, res.statusCode())
        val cacheControl = res.headers().firstValue("Cache-Control").orElse("")
        assertTrue(cacheControl.contains("no-store"))
        assertEquals(emptyList<String>(), OpenApiContract.violations("ItemGranted", res.body()))

        val grantedJson = mapper.readTree(res.body())
        val itemId = UUID.fromString(grantedJson.get("itemId").asString())
        assertEquals("GRANTED", grantedJson.get("result").asString())
        assertEquals(grantId.toString(), grantedJson.get("grantId").asString())

        val ledger = itemStore.listLedgerEntriesByItem(itemId)
        assertEquals(1, ledger.size)
        assertEquals(ItemLedgerAction.GRANT, ledger.single().action)
        assertEquals(grantId, ledger.single().idempotencyKey)

        val audits = adminAuditStore.findByTarget(ResourceRef("asset", "item", itemId.toString()))
        assertEquals(1, audits.size)
        val audit = audits.single()
        val auditJson = audit.toV41C2Json(mapper)
        assertEquals(emptyList<String>(), AdminAuditContract.violations(auditJson))
        assertFalse(auditJson.contains(secretNote))
        assertNull(audit.beforeState)
        assertEquals("ITEM_AVAILABLE", audit.afterState)
        assertEquals(audit, adminAuditStore.findById(audit.id))

        assertThrows(DataIntegrityViolationException::class.java) {
            db
                .sql("UPDATE item_ledger_entry SET reason_code = 'CHANGED_CODE' WHERE id = ?")
                .param(ledger.single().id)
                .update()
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            db.sql("DELETE FROM item_ledger_entry WHERE id = ?").param(ledger.single().id).update()
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            db.sql("UPDATE admin_audit_record SET reason = 'CHANGED_CODE' WHERE id = ?").param(audit.id).update()
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            db.sql("DELETE FROM admin_audit_record WHERE id = ?").param(audit.id).update()
        }
    }

    @Test
    fun `idempotent replay, 422 key mismatch, and different admin isolation`() {
        ensureDefinition(ALLOWED_DEF_ID, "opening-ticket-allowed", active = true)
        val admin1 = newId()
        val admin2 = newId()
        val recipient = newId()
        val grantId = newId()
        val body = grantPayload(recipient, ALLOWED_DEF_ID, "OPERATIONS_SUPPORT", null)

        val first = postGrant(admin1, grantId, body)
        assertEquals(201, first.statusCode())
        val firstItemId = mapper.readTree(first.body()).get("itemId").asString()

        val replay = postGrant(admin1, grantId, body)
        assertEquals(201, replay.statusCode())
        assertEquals(first.body(), replay.body())
        assertEquals(1, itemStore.listLedgerEntriesByItem(UUID.fromString(firstItemId)).size)

        val mismatchBody = grantPayload(newId(), ALLOWED_DEF_ID, "OPERATIONS_SUPPORT", null)
        val mismatch = postGrant(admin1, grantId, mismatchBody)
        assertEquals(422, mismatch.statusCode())
        assertEquals("IDEMPOTENCY_KEY_MISMATCH", mapper.readTree(mismatch.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(mismatch.body()))

        val otherAdminRes = postGrant(admin2, grantId, body)
        assertEquals(201, otherAdminRes.statusCode())
        val otherItemId = mapper.readTree(otherAdminRes.body()).get("itemId").asString()
        assertTrue(firstItemId != otherItemId)
    }

    @Test
    fun `in-progress idempotency key returns 409 and is not stored`() {
        ensureDefinition(ALLOWED_DEF_ID, "opening-ticket-allowed", active = true)
        val adminId = newId()
        val recipientId = newId()
        val grantId = newId()
        val scope = IdempotencyScope("actor:$adminId", AdminGrantService.OPERATION_ADMIN_GRANT_ITEM, grantId)
        val body = grantPayload(recipientId, ALLOWED_DEF_ID, "E2E_TEST_SETUP", null)

        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val holder =
                pool.submit {
                    txTemplate.executeWithoutResult {
                        assertTrue(idempotencyStore.tryLock(scope))
                        locked.countDown()
                        release.await(15, TimeUnit.SECONDS)
                    }
                }
            assertTrue(locked.await(10, TimeUnit.SECONDS))

            val contention = postGrant(adminId, grantId, body)
            assertEquals(409, contention.statusCode())
            assertEquals("IDEMPOTENCY_REQUEST_IN_PROGRESS", mapper.readTree(contention.body()).get("code").asString())
            assertEquals(emptyList<String>(), ProblemContract.violations(contention.body()))

            release.countDown()
            holder.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertNull(idempotencyStore.find(scope))
        val retry = postGrant(adminId, grantId, body)
        assertEquals(201, retry.statusCode())
    }

    @Test
    fun `non-grantable definition 409 is stored and replayed even after later allowlisting`() {
        val otherDefId = newId()
        ensureDefinition(otherDefId, "unlisted-$otherDefId", active = true)
        val adminId = newId()
        val recipientId = newId()
        val grantId = newId()
        val auditBefore = adminAuditStore.count()
        val body = grantPayload(recipientId, otherDefId, "E2E_TEST_SETUP", null)

        val rejected = postGrant(adminId, grantId, body)
        assertEquals(409, rejected.statusCode())
        assertEquals("ASSET_ITEM_DEFINITION_NOT_GRANTABLE", mapper.readTree(rejected.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(rejected.body()))
        assertEquals(auditBefore, adminAuditStore.count())

        val replayedHttp = postGrant(adminId, grantId, body)
        assertEquals(409, replayedHttp.statusCode())
        assertEquals("ASSET_ITEM_DEFINITION_NOT_GRANTABLE", mapper.readTree(replayedHttp.body()).get("code").asString())

        val updatedProps =
            AssetProperties(
                adminItemGrant =
                    AssetProperties.AdminItemGrantProperties(
                        enabled = true,
                        allowedDefinitionIds = setOf(ALLOWED_DEF_ID, otherDefId),
                    ),
            )
        val serviceAfterAllowlist =
            AdminGrantService(updatedProps, itemStore, idempotencyStore, adminAuditStore, mapper, clock)
        val replayedAfterAllowlist =
            txTemplate.execute {
                serviceAfterAllowlist.grant(
                    AdminGrantCommand(
                        actorId = adminId,
                        grantId = grantId,
                        recipientId = recipientId,
                        definitionId = otherDefId,
                        reasonCode = GrantReasonCode.E2E_TEST_SETUP,
                    ),
                )
            }
        assertEquals(
            GrantOutcome.Rejected("ASSET_ITEM_DEFINITION_NOT_GRANTABLE", replayed = true),
            replayedAfterAllowlist,
        )

        val freshGrant =
            txTemplate.execute {
                serviceAfterAllowlist.grant(
                    AdminGrantCommand(
                        actorId = adminId,
                        grantId = newId(),
                        recipientId = recipientId,
                        definitionId = otherDefId,
                        reasonCode = GrantReasonCode.E2E_TEST_SETUP,
                    ),
                )
            }
        assertTrue(freshGrant is GrantOutcome.Granted && !freshGrant.replayed)
    }

    @Test
    fun `invalid grant header or body yields 400 VALIDATION_FAILED`() {
        val adminToken = MockIssuer.userToken(newId().toString(), "asset.item:grant", mfa = true)
        val missingKey =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/admin/items/grants"))
                    .header("Authorization", "Bearer $adminToken")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(400, missingKey.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(missingKey.body()).get("code").asString())

        val badReason =
            postGrant(newId(), newId(), grantPayload(newId(), ALLOWED_DEF_ID, "INVALID_REASON", null))
        assertEquals(400, badReason.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(badReason.body()).get("code").asString())

        val longNote =
            postGrant(newId(), newId(), grantPayload(newId(), ALLOWED_DEF_ID, "E2E_TEST_SETUP", "x".repeat(501)))
        assertEquals(400, longNote.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(longNote.body()).get("code").asString())

        val nullBody = postGrant(newId(), newId(), "null")
        assertEquals(400, nullBody.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(nullBody.body()).get("code").asString())

        val unknownFieldBody =
            grantPayload(newId(), ALLOWED_DEF_ID, "E2E_TEST_SETUP", null).dropLast(1) + ""","extra":"nope"}"""
        val unknownField = postGrant(newId(), newId(), unknownFieldBody)
        assertEquals(400, unknownField.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(unknownField.body()).get("code").asString())

        val nullNoteBody =
            grantPayload(newId(), ALLOWED_DEF_ID, "E2E_TEST_SETUP", null).dropLast(1) + ""","note":null}"""
        val nullNote = postGrant(newId(), newId(), nullNoteBody)
        assertEquals(400, nullNote.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(nullNote.body()).get("code").asString())

        ensureDefinition(ALLOWED_DEF_ID, "opening-ticket-allowed", active = true)
        val emojiNote251 = "\uD83C\uDF89".repeat(251)
        val emojiRes =
            postGrant(newId(), newId(), grantPayload(newId(), ALLOWED_DEF_ID, "E2E_TEST_SETUP", emojiNote251))
        assertEquals(201, emojiRes.statusCode())

        val emojiNote501 = "\uD83C\uDF89".repeat(501)
        val tooManyEmojis =
            postGrant(newId(), newId(), grantPayload(newId(), ALLOWED_DEF_ID, "E2E_TEST_SETUP", emojiNote501))
        assertEquals(400, tooManyEmojis.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(tooManyEmojis.body()).get("code").asString())

        ensureDefinition(NON_OPENING_DEF_ID, "non-opening-ticket", active = true, targetDomain = "other.domain")
        val nonOpeningRes =
            postGrant(newId(), newId(), grantPayload(newId(), NON_OPENING_DEF_ID, "E2E_TEST_SETUP", null))
        assertEquals(409, nonOpeningRes.statusCode())
        assertEquals(
            "ASSET_ITEM_DEFINITION_NOT_GRANTABLE",
            mapper.readTree(nonOpeningRes.body()).get("code").asString(),
        )
    }

    private fun ensureDefinition(
        id: UUID,
        code: String,
        active: Boolean,
        targetDomain: String = "community.space-opening",
    ) {
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        itemStore.saveDefinition(
            ItemDefinition(
                id = id,
                code = code,
                kind = ItemKind.ENTITLEMENT,
                instanceType = ItemInstanceType.INSTANCE,
                defaultBinding = ItemBinding.USER_BOUND,
                effectType = EntitlementEffectType.CONSUMABLE,
                targetDomain = targetDomain,
                policies = ItemActionPolicies(usable = true),
                active = active,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    private fun grantPayload(
        recipientId: UUID,
        definitionId: UUID,
        reasonCode: String,
        note: String?,
    ): String {
        val map =
            linkedMapOf<String, Any>(
                "recipientRef" to mapOf("type" to "USER", "id" to recipientId.toString()),
                "definitionId" to definitionId.toString(),
                "reasonCode" to reasonCode,
            )
        if (note != null) map["note"] = note
        return mapper.writeValueAsString(map)
    }

    private fun postGrant(
        adminId: UUID,
        grantId: UUID,
        body: String,
    ): HttpResponse<String> {
        val token = MockIssuer.userToken(adminId.toString(), "asset.item:grant", mfa = true)
        return http.send(
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/admin/items/grants"))
                .header("Authorization", "Bearer $token")
                .header("Idempotency-Key", grantId.toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }

    companion object {
        private val ALLOWED_DEF_ID: UUID = UUID.fromString("0195789a-2000-7000-8000-000000000001")
        private val NON_OPENING_DEF_ID: UUID = UUID.fromString("0195789a-2000-7000-8000-000000000099")

        @JvmStatic
        @DynamicPropertySource
        fun register(registry: DynamicPropertyRegistry) {
            TestDatabase.register(registry)
        }
    }
}
