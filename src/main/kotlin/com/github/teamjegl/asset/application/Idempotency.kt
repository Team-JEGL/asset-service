package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.domain.isValidCode
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.valid
import java.time.Instant
import java.util.UUID

/**
 * Idempotency scope key: (callerId, operation, idempotencyKey).
 *
 * Matches `x-idempotency-scope` in asset-core-v0.1.0:
 * - Admin item grant: callerId = "actor:<actorUuid>", operation = "ADMIN_GRANT_ITEM"
 * - Wallet operations: callerId = "client:<clientId>", operation = "WALLET_ISSUE" | "WALLET_DEBIT" | ...
 */
data class IdempotencyScope(
    val callerId: String,
    val operation: String,
    val key: UUID,
) {
    init {
        valid(callerId.isNotBlank() && callerId.length <= 255)
        valid(isValidCode(operation))
        requireUuidV7(key)
    }

    fun lockKey(): String = "$callerId:$operation:$key"
}

data class StoredIdempotencyResult(
    val requestHash: String,
    val responseStatus: Int,
    val errorCode: String?,
    val responseBody: String?,
    val createdAt: Instant,
)

interface IdempotencyStore {
    /**
     * Acquires a transaction-scoped non-blocking advisory lock for [scope].
     * Returns false if another transaction is currently executing the same key.
     */
    fun tryLock(scope: IdempotencyScope): Boolean

    fun find(scope: IdempotencyScope): StoredIdempotencyResult?

    fun save(
        scope: IdempotencyScope,
        result: StoredIdempotencyResult,
    )
}
