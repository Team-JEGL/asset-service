package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.AdminAuditRecord
import com.github.teamjegl.asset.application.AdminAuditStore
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.ResourceRef
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcAdminAuditStore(
    private val db: JdbcClient,
) : AdminAuditStore {
    override fun append(record: AdminAuditRecord) {
        db
            .sql(
                """
                INSERT INTO admin_audit_record (
                    id, actor_type, actor_id, action,
                    target_namespace, target_type, target_id,
                    reason, before_state, after_state,
                    request_id, correlation_id, recorded_at
                )
                VALUES (
                    :id, :actorType, :actorId, :action,
                    :targetNamespace, :targetType, :targetId,
                    :reason, :beforeState, :afterState,
                    :requestId, :correlationId, :recordedAt
                )
                """.trimIndent(),
            ).param("id", record.id)
            .param("actorType", record.actor.type.name)
            .param("actorId", record.actor.id)
            .param("action", record.action)
            .param("targetNamespace", record.target.namespace)
            .param("targetType", record.target.type)
            .param("targetId", record.target.id)
            .param("reason", record.reason)
            .param("beforeState", record.beforeState, Types.VARCHAR)
            .param("afterState", record.afterState, Types.VARCHAR)
            .param("requestId", record.requestId)
            .param("correlationId", record.correlationId)
            .param("recordedAt", record.time.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun findByTarget(target: ResourceRef): List<AdminAuditRecord> =
        db
            .sql(
                """
                $AUDIT_SELECT
                WHERE target_namespace = :namespace AND target_type = :type AND target_id = :id
                ORDER BY recorded_at ASC, id ASC
                """.trimIndent(),
            ).param("namespace", target.namespace)
            .param("type", target.type)
            .param("id", target.id)
            .query { row, _ -> mapRecord(row) }
            .list()

    override fun findById(id: UUID): AdminAuditRecord? =
        db
            .sql("$AUDIT_SELECT WHERE id = :id")
            .param("id", id)
            .query { row, _ -> mapRecord(row) }
            .optional()
            .orElse(null)

    override fun count(): Long =
        db
            .sql("SELECT COUNT(*) FROM admin_audit_record")
            .query(Long::class.javaObjectType)
            .single()

    private fun mapRecord(row: ResultSet): AdminAuditRecord =
        AdminAuditRecord(
            id = row.getObject("id", UUID::class.java),
            actor =
                PrincipalRef(
                    PrincipalType.valueOf(row.getString("actor_type")),
                    row.getObject("actor_id", UUID::class.java),
                ),
            action = row.getString("action"),
            target =
                ResourceRef(
                    namespace = row.getString("target_namespace"),
                    type = row.getString("target_type"),
                    id = row.getString("target_id"),
                ),
            reason = row.getString("reason"),
            beforeState = row.getString("before_state"),
            afterState = row.getString("after_state"),
            requestId = row.getObject("request_id", UUID::class.java),
            correlationId = row.getObject("correlation_id", UUID::class.java),
            time = row.getObject("recorded_at", OffsetDateTime::class.java).toInstant(),
        )

    private companion object {
        val AUDIT_SELECT =
            """
            SELECT id, actor_type, actor_id, action,
                   target_namespace, target_type, target_id,
                   reason, before_state, after_state,
                   request_id, correlation_id, recorded_at
            FROM admin_audit_record
            """.trimIndent()
    }
}
