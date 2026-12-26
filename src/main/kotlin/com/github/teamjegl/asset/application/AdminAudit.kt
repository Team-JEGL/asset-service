package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.isValidCode
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.valid
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * V41-C2 administrator audit record (append-only; codes and identifiers only, never free text or tokens).
 */
data class AdminAuditRecord(
    val id: UUID,
    val actor: PrincipalRef,
    val action: String,
    val target: ResourceRef,
    val reason: String,
    val beforeState: String?,
    val afterState: String?,
    val requestId: UUID,
    val correlationId: UUID,
    val time: Instant,
) {
    init {
        requireUuidV7(id)
        valid(isValidCode(action))
        valid(isValidCode(reason))
        valid(beforeState == null || isValidCode(beforeState))
        valid(afterState == null || isValidCode(afterState))
        requireUuidV7(requestId)
        requireUuidV7(correlationId)
    }

    /** Serializes this record to JSON conforming to `contracts/schemas/admin-audit-record.schema.json`. */
    fun toV41C2Json(mapper: ObjectMapper): String {
        val payload =
            linkedMapOf<String, Any?>(
                "actor" to mapOf("type" to actor.type.name, "id" to actor.id.toString()),
                "action" to action,
                "target" to
                    mapOf(
                        "namespace" to target.namespace,
                        "type" to target.type,
                        "id" to target.id,
                    ),
                "reason" to reason,
                "time" to DateTimeFormatter.ISO_INSTANT.format(time.truncatedTo(ChronoUnit.MILLIS)),
                "before" to beforeState?.let { mapOf("state" to it) },
                "after" to afterState?.let { mapOf("state" to it) },
                "requestId" to requestId.toString(),
                "correlationid" to correlationId.toString(),
            )
        return mapper.writeValueAsString(payload)
    }
}

interface AdminAuditStore {
    fun append(record: AdminAuditRecord)

    fun findByTarget(target: ResourceRef): List<AdminAuditRecord>

    fun findById(id: UUID): AdminAuditRecord?

    fun count(): Long
}
