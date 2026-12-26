package com.github.teamjegl.asset

import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.isUuid7
import com.github.teamjegl.asset.domain.isValidCode
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.parseUuidV7
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.sha256Hex
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class ContractSchemaTest {
    @Test
    fun `OpenAPI InventoryItem schema validates valid and rejects invalid fixtures`() {
        val available = inventoryItemJson(status = "AVAILABLE", locks = """{"user":true,"system":false}""")
        val reserved =
            inventoryItemJson(
                status = "RESERVED",
                locks = """{"user":false,"system":true}""",
                reservation = """{"purpose":"COMMUNITY_SPACE_OPENING","expiresAt":null}""",
            )
        val consumed =
            inventoryItemJson(
                status = "CONSUMED",
                consumedAt = "\"2026-12-23T09:05:00Z\"",
            )

        assertThat(OpenApiContract.violations("InventoryItem", available)).isEmpty()
        assertThat(OpenApiContract.violations("InventoryItem", reserved)).isEmpty()
        assertThat(OpenApiContract.violations("InventoryItem", consumed)).isEmpty()

        val invalidUuidV4 = inventoryItemJson(itemId = UUID_V4)
        val invalidExtraField = available.dropLast(1) + ""","unexpected":"value"}"""
        val invalidVersion = inventoryItemJson(version = 0)

        assertThat(OpenApiContract.violations("InventoryItem", invalidUuidV4)).isNotEmpty()
        assertThat(OpenApiContract.violations("InventoryItem", invalidExtraField)).isNotEmpty()
        assertThat(OpenApiContract.violations("InventoryItem", invalidVersion)).isNotEmpty()
    }

    @Test
    fun `OpenAPI InventoryItemPage schema validates valid and rejects invalid fixtures`() {
        val item = inventoryItemJson()
        val validNullCursor = """{"items":[$item],"nextCursor":null}"""
        val validWithCursor = """{"items":[$item],"nextCursor":"cursor-token-1"}"""
        val missingCursor = """{"items":[$item]}"""
        val emptyCursor = """{"items":[],"nextCursor":""}"""
        val extraProperty = """{"items":[],"nextCursor":null,"total":1}"""

        assertThat(OpenApiContract.violations("InventoryItemPage", validNullCursor)).isEmpty()
        assertThat(OpenApiContract.violations("InventoryItemPage", validWithCursor)).isEmpty()
        assertThat(OpenApiContract.violations("InventoryItemPage", missingCursor)).isNotEmpty()
        assertThat(OpenApiContract.violations("InventoryItemPage", emptyCursor)).isNotEmpty()
        assertThat(OpenApiContract.violations("InventoryItemPage", extraProperty)).isNotEmpty()
    }

    @Test
    fun `OpenAPI ItemGranted schema validates valid and rejects invalid fixtures`() {
        val valid =
            """
            {
              "result": "GRANTED",
              "grantId": "$GRANT_ID",
              "recipientRef": {"type": "USER", "id": "$USER_ID"},
              "itemId": "$ITEM_ID",
              "definitionId": "$DEFINITION_ID",
              "grantedAt": "2026-12-23T09:00:00Z"
            }
            """.trimIndent()
        val wrongResult = valid.replace("\"GRANTED\"", "\"ISSUED\"")
        val nonUserRecipient = valid.replace("\"USER\"", "\"GROUP\"")
        val invalidGrantId = valid.replace(GRANT_ID, UUID_V4)

        assertThat(OpenApiContract.violations("ItemGranted", valid)).isEmpty()
        assertThat(OpenApiContract.violations("ItemGranted", wrongResult)).isNotEmpty()
        assertThat(OpenApiContract.violations("ItemGranted", nonUserRecipient)).isNotEmpty()
        assertThat(OpenApiContract.violations("ItemGranted", invalidGrantId)).isNotEmpty()
    }

    @Test
    fun `OpenAPI Problem schema validates valid and rejects invalid fixtures`() {
        val valid =
            problemJson(
                type = "urn:team-jegl:problem:asset-feature-disabled",
                status = 409,
                instance = "/api/v1/admin/items/grants",
                code = "ASSET_FEATURE_DISABLED",
            )
        val missingTraceId =
            """
            {
              "type": "urn:team-jegl:problem:asset-feature-disabled",
              "title": "ASSET_FEATURE_DISABLED",
              "status": 409,
              "instance": "/api/v1/admin/items/grants",
              "code": "ASSET_FEATURE_DISABLED"
            }
            """.trimIndent()
        val invalidCode = valid.replace("ASSET_FEATURE_DISABLED", "invalid-code")

        assertThat(OpenApiContract.violations("Problem", valid)).isEmpty()
        assertThat(OpenApiContract.violations("Problem", missingTraceId)).isNotEmpty()
        assertThat(OpenApiContract.violations("Problem", invalidCode)).isNotEmpty()
    }

    @Test
    fun `V41-C2 Admin Audit schema accepts ASSET_ITEM_GRANTED and rejects free-text note or non-UUIDv7 requestId`() {
        val valid = adminAuditJson(requestId = REQUEST_ID)
        val withExtraNote = adminAuditJson(requestId = REQUEST_ID, extraField = ""","note":"free text reason"""")
        val withUuidV4RequestId = adminAuditJson(requestId = UUID_V4)

        assertThat(AdminAuditContract.violations(valid)).isEmpty()
        assertThat(AdminAuditContract.violations(withExtraNote)).isNotEmpty()
        assertThat(AdminAuditContract.violations(withUuidV4RequestId)).isNotEmpty()
    }

    @Test
    fun `RFC 9457 ProblemContract validates 400, 401, 403, 409, and 422 fixtures`() {
        val fixtures =
            listOf(
                problemJson(
                    type = "urn:team-jegl:problem:validation-failed",
                    status = 400,
                    instance = "/api/v1/admin/items/grants",
                    code = "VALIDATION_FAILED",
                    errors = """[{"pointer":"/definitionId","code":"INVALID_FORMAT"}]""",
                ),
                problemJson(
                    type = "urn:team-jegl:problem:auth-unauthenticated",
                    status = 401,
                    instance = "/api/v1/me/inventory",
                    code = "AUTH_UNAUTHENTICATED",
                ),
                problemJson(
                    type = "urn:team-jegl:problem:auth-insufficient-scope",
                    status = 403,
                    instance = "/api/v1/admin/items/grants",
                    code = "AUTH_INSUFFICIENT_SCOPE",
                ),
                problemJson(
                    type = "urn:team-jegl:problem:asset-feature-disabled",
                    status = 409,
                    instance = "/api/v1/admin/items/grants",
                    code = "ASSET_FEATURE_DISABLED",
                ),
                problemJson(
                    type = "urn:team-jegl:problem:asset-item-not-lockable",
                    status = 409,
                    instance = "/api/v1/me/inventory/$ITEM_ID/lock",
                    code = "ASSET_ITEM_NOT_LOCKABLE",
                ),
                problemJson(
                    type = "urn:team-jegl:problem:idempotency-key-mismatch",
                    status = 422,
                    instance = "/api/v1/admin/items/grants",
                    code = "IDEMPOTENCY_KEY_MISMATCH",
                ),
            )

        fixtures.forEach { fixture ->
            assertThat(ProblemContract.violations(fixture)).isEmpty()
        }

        val invalidTraceId =
            problemJson(
                type = "urn:team-jegl:problem:validation-failed",
                status = 400,
                instance = "/api/v1/me/inventory",
                code = "VALIDATION_FAILED",
                traceId = "not-a-32-hex-trace-id",
            )
        assertThat(ProblemContract.violations(invalidTraceId)).isNotEmpty()
    }

    @Test
    fun `AssetProperties defaults keep all flags OFF and base currency POINT with display name G`() {
        val props = AssetProperties()

        assertThat(props.adminItemGrant.enabled).isFalse()
        assertThat(props.adminItemGrant.allowedDefinitionIds).isEmpty()
        assertThat(props.wallet.internalApi.enabled).isFalse()
        assertThat(props.wallet.realCurrencyTransfer.enabled).isFalse()
        assertThat(props.currency.defaultCode).isEqualTo("POINT")
        assertThat(props.currency.defaultDisplayName).isEqualTo("G")
        assertThat(props.security.audience).isEqualTo("asset-service")
        assertThat(props.security.issuer).isEmpty()
        assertThat(props.security.jwkSetUri).isEmpty()
    }

    @Test
    fun `Common UUID v7 helpers generate, validate, and reject UUID v4 or malformed values`() {
        val first = newId()
        val second = newId()

        assertThat(first).isNotEqualTo(second)
        assertThat(first.version()).isEqualTo(7)
        assertThat(isUuid7(first.toString())).isTrue()
        assertThat(parseUuidV7(first.toString())).isEqualTo(first)
        assertThat(requireUuidV7(first)).isEqualTo(first)

        assertThat(isUuid7(null)).isFalse()
        assertThat(isUuid7("")).isFalse()
        assertThat(isUuid7(UUID_V4)).isFalse()
        assertThat(isUuid7(first.toString().uppercase())).isFalse()
        assertThat(isUuid7("not-a-uuid")).isFalse()

        val v4 = UUID.fromString(UUID_V4)
        assertThatThrownBy { parseUuidV7(UUID_V4) }
            .isInstanceOf(AssetFailure::class.java)
            .extracting("code")
            .isEqualTo("VALIDATION_FAILED")
        assertThatThrownBy { parseUuidV7("malformed") }
            .isInstanceOf(AssetFailure::class.java)
            .extracting("code")
            .isEqualTo("VALIDATION_FAILED")
        assertThatThrownBy { parseUuidV7(null) }
            .isInstanceOf(AssetFailure::class.java)
            .extracting("code")
            .isEqualTo("VALIDATION_FAILED")
        assertThatThrownBy { requireUuidV7(v4) }
            .isInstanceOf(AssetFailure::class.java)
            .extracting("code")
            .isEqualTo("VALIDATION_FAILED")
    }

    @Test
    fun `Common code, PrincipalRef, ResourceRef, and sha256Hex utilities enforce domain rules`() {
        assertThat(isValidCode("ASSET_ITEM_GRANTED")).isTrue()
        assertThat(isValidCode("E2E_TEST_SETUP")).isTrue()
        assertThat(isValidCode(null)).isFalse()
        assertThat(isValidCode("SINGLE")).isFalse()
        assertThat(isValidCode("lower_case")).isFalse()
        assertThat(isValidCode("A_" + "B".repeat(63))).isFalse()

        val validPrincipal = PrincipalRef(PrincipalType.USER, newId())
        assertThat(validPrincipal.type).isEqualTo(PrincipalType.USER)
        assertThatThrownBy { PrincipalRef(PrincipalType.SYSTEM, UUID.fromString(UUID_V4)) }
            .isInstanceOf(AssetFailure::class.java)
            .extracting("code")
            .isEqualTo("VALIDATION_FAILED")

        val validResource = ResourceRef("asset", "inventory-item", ITEM_ID)
        assertThat(validResource.namespace).isEqualTo("asset")
        assertThatThrownBy { ResourceRef("Asset", "inventory-item", ITEM_ID) }
            .isInstanceOf(AssetFailure::class.java)
        assertThatThrownBy { ResourceRef("asset", "a", ITEM_ID) }
            .isInstanceOf(AssetFailure::class.java)
        assertThatThrownBy { ResourceRef("asset", "inventory-item", "") }
            .isInstanceOf(AssetFailure::class.java)
        assertThatThrownBy { ResourceRef("asset", "inventory-item", "x".repeat(129)) }
            .isInstanceOf(AssetFailure::class.java)

        assertThat(sha256Hex(""))
            .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        assertThat(sha256Hex("abc"))
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    }

    private fun inventoryItemJson(
        itemId: String = ITEM_ID,
        status: String = "AVAILABLE",
        version: Int = 1,
        locks: String = """{"user":false,"system":false}""",
        reservation: String = "null",
        consumedAt: String = "null",
    ): String =
        """
        {
          "itemId": "$itemId",
          "definitionId": "$DEFINITION_ID",
          "instanceType": "INSTANCE",
          "kind": "ENTITLEMENT",
          "status": "$status",
          "binding": "USER_BOUND",
          "version": $version,
          "locks": $locks,
          "reservation": $reservation,
          "entitlement": {"effectType": "CONSUMABLE", "targetDomain": "community.space-opening"},
          "policies": {
            "tradable": false,
            "exchangeable": false,
            "giftable": false,
            "sellable": false,
            "auctionable": false,
            "discardable": false,
            "usable": true,
            "transformable": false
          },
          "acquiredAt": "2026-12-23T09:00:00Z",
          "consumedAt": $consumedAt
        }
        """.trimIndent()

    private fun adminAuditJson(
        requestId: String,
        extraField: String = "",
    ): String =
        """
        {
          "actor": {"type": "USER", "id": "$ADMIN_ID"},
          "action": "ASSET_ITEM_GRANTED",
          "target": {"namespace": "asset", "type": "inventory-item", "id": "$ITEM_ID"},
          "reason": "E2E_TEST_SETUP",
          "time": "2026-12-23T09:00:00Z",
          "before": null,
          "after": {"state": "ITEM_AVAILABLE"},
          "requestId": "$requestId",
          "correlationid": "$CORRELATION_ID"$extraField
        }
        """.trimIndent()

    private fun problemJson(
        type: String,
        status: Int,
        instance: String,
        code: String,
        traceId: String = TRACE_ID,
        errors: String? = null,
    ): String {
        val errorsField = errors?.let { ""","errors":$it""" } ?: ""
        return """
            {
              "type": "$type",
              "title": "$code",
              "status": $status,
              "instance": "$instance",
              "code": "$code",
              "traceId": "$traceId"$errorsField
            }
            """.trimIndent()
    }

    private companion object {
        const val ADMIN_ID = "0195789a-0000-7000-8000-000000000001"
        const val ITEM_ID = "0195789a-1000-7000-8000-000000000003"
        const val USER_ID = "0195789a-1000-7000-8000-000000000004"
        const val DEFINITION_ID = "0195789a-2000-7000-8000-000000000001"
        const val GRANT_ID = "0195789a-3000-7000-8000-000000000001"
        const val REQUEST_ID = "0195789a-4000-7000-8000-000000000001"
        const val CORRELATION_ID = "0195789a-4000-7000-8000-000000000002"
        const val UUID_V4 = "550e8400-e29b-41d4-a716-446655440000"
        const val TRACE_ID = "0123456789abcdef0123456789abcdef"
    }
}
