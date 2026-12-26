package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.IdempotencyScope
import com.github.teamjegl.asset.application.IdempotencyStore
import com.github.teamjegl.asset.application.StoredIdempotencyResult
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset

@Repository
class JdbcIdempotencyStore(
    private val db: JdbcClient,
) : IdempotencyStore {
    override fun tryLock(scope: IdempotencyScope): Boolean =
        db
            .sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:lockKey, 0))")
            .param("lockKey", scope.lockKey())
            .query(Boolean::class.javaObjectType)
            .single()

    override fun find(scope: IdempotencyScope): StoredIdempotencyResult? =
        db
            .sql(
                """
                SELECT request_hash, response_status, error_code, response_body, created_at
                FROM idempotency_record
                WHERE caller_id = :callerId AND operation = :operation AND idempotency_key = :key
                """.trimIndent(),
            ).param("callerId", scope.callerId)
            .param("operation", scope.operation)
            .param("key", scope.key)
            .query { row, _ ->
                StoredIdempotencyResult(
                    requestHash = row.getString("request_hash"),
                    responseStatus = row.getInt("response_status"),
                    errorCode = row.getString("error_code"),
                    responseBody = row.getString("response_body"),
                    createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                )
            }.optional()
            .orElse(null)

    override fun save(
        scope: IdempotencyScope,
        result: StoredIdempotencyResult,
    ) {
        db
            .sql(
                """
                INSERT INTO idempotency_record (
                    caller_id, operation, idempotency_key, request_hash,
                    response_status, error_code, response_body, created_at
                )
                VALUES (
                    :callerId, :operation, :key, :requestHash,
                    :status, :errorCode, :responseBody, :createdAt
                )
                """.trimIndent(),
            ).param("callerId", scope.callerId)
            .param("operation", scope.operation)
            .param("key", scope.key)
            .param("requestHash", result.requestHash)
            .param("status", result.responseStatus)
            .param("errorCode", result.errorCode, Types.VARCHAR)
            .param("responseBody", result.responseBody, Types.VARCHAR)
            .param("createdAt", result.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }
}
