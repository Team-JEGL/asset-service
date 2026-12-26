package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.AssetProperties
import com.github.teamjegl.asset.application.AdminGrantService
import com.github.teamjegl.asset.domain.AdminGrantCommand
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.GrantOutcome
import com.github.teamjegl.asset.domain.GrantReasonCode
import com.github.teamjegl.asset.domain.ItemGranted
import com.github.teamjegl.asset.domain.isUuid7
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.parseUuidV7
import com.github.teamjegl.asset.domain.valid
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.util.UUID

@RestController
class AdminItemGrantController(
    private val properties: AssetProperties,
    private val adminGrantService: AdminGrantService,
    private val mapper: ObjectMapper,
) {
    @PostMapping("/api/v1/admin/items/grants")
    fun grantItem(
        @AuthenticationPrincipal jwt: Jwt,
        request: HttpServletRequest,
    ): ResponseEntity<ItemGranted> {
        // Decision order: auth/scope/MFA (filter) -> feature flag (409, zero DB writes) -> validation -> idempotency.
        if (!properties.adminItemGrant.enabled) {
            throw AssetFailure("ASSET_FEATURE_DISABLED")
        }
        val command = parseCommand(jwt, request)
        return when (val outcome = adminGrantService.grant(command)) {
            is GrantOutcome.Granted -> {
                ResponseEntity
                    .status(HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .body(outcome.granted)
            }

            else -> {
                throw AssetFailure(errorCodeFor(outcome))
            }
        }
    }

    private fun errorCodeFor(outcome: GrantOutcome): String =
        when (outcome) {
            is GrantOutcome.Rejected -> outcome.code
            GrantOutcome.FeatureDisabled -> "ASSET_FEATURE_DISABLED"
            GrantOutcome.InProgress -> "IDEMPOTENCY_REQUEST_IN_PROGRESS"
            GrantOutcome.KeyMismatch -> "IDEMPOTENCY_KEY_MISMATCH"
            is GrantOutcome.Granted -> "INTERNAL_ERROR"
        }

    private fun parseCommand(
        jwt: Jwt,
        request: HttpServletRequest,
    ): AdminGrantCommand {
        val actorId = parseUuidV7(jwt.subject)
        val grantId = parseUuidV7(request.getHeader("Idempotency-Key"))
        val payload = readPayload(request)
        val recipient = payload.recipientRef
        valid(recipient.type == "USER")
        val recipientId = parseUuidV7(recipient.id)
        val definitionId = parseUuidV7(payload.definitionId)
        val reasonCode = GrantReasonCode.entries.firstOrNull { it.name == payload.reasonCode }
        valid(reasonCode != null)
        valid(payload.note == null || payload.note.codePointCount(0, payload.note.length) <= MAX_NOTE_LENGTH)
        val requestId = parseOptionalUuidV7(request.getHeader("X-Request-Id")) ?: newId()
        val correlationId = parseOptionalUuidV7(request.getHeader("X-Correlation-Id")) ?: newId()
        return AdminGrantCommand(
            actorId = actorId,
            grantId = grantId,
            recipientId = recipientId,
            definitionId = definitionId,
            reasonCode = requireNotNull(reasonCode),
            note = payload.note,
            requestId = requestId,
            correlationId = correlationId,
        )
    }

    private fun readPayload(request: HttpServletRequest): ItemGrantHttpRequest {
        val root: JsonNode? =
            try {
                mapper.readTree(request.inputStream)
            } catch (_: JacksonException) {
                null
            } catch (_: IOException) {
                null
            }
        valid(root != null && root.isObject)
        val obj = requireNotNull(root)
        valid(obj.propertyNames().all { it in allowedRootFields })
        val recipientNode = obj.get("recipientRef")
        valid(recipientNode != null && recipientNode.isObject)
        valid(requireNotNull(recipientNode).propertyNames().all { it in allowedRecipientFields })
        val note =
            if (obj.has("note")) {
                val noteNode = obj.get("note")
                valid(noteNode != null && noteNode.isString)
                noteNode.asString()
            } else {
                null
            }
        return ItemGrantHttpRequest(
            recipientRef =
                PrincipalRefInput(
                    type = requiredString(recipientNode, "type"),
                    id = requiredString(recipientNode, "id"),
                ),
            definitionId = requiredString(obj, "definitionId"),
            reasonCode = requiredString(obj, "reasonCode"),
            note = note,
        )
    }

    private fun requiredString(
        node: JsonNode,
        field: String,
    ): String {
        val value = node.get(field)
        valid(value != null && value.isString)
        return requireNotNull(value).asString()
    }

    private fun parseOptionalUuidV7(raw: String?): UUID? = raw?.takeIf(::isUuid7)?.let(UUID::fromString)

    private data class PrincipalRefInput(
        val type: String,
        val id: String,
    )

    private data class ItemGrantHttpRequest(
        val recipientRef: PrincipalRefInput,
        val definitionId: String,
        val reasonCode: String,
        val note: String?,
    )

    private companion object {
        const val MAX_NOTE_LENGTH = 500
        val allowedRootFields = setOf("recipientRef", "definitionId", "reasonCode", "note")
        val allowedRecipientFields = setOf("type", "id")
    }
}
