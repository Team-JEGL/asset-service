package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.domain.BalanceReconciliation
import com.github.teamjegl.asset.domain.NewWalletLedgerEntry
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.WalletAuditRecord
import com.github.teamjegl.asset.domain.WalletBalance
import com.github.teamjegl.asset.domain.WalletLedgerEntry
import com.github.teamjegl.asset.domain.WalletLedgerEntryType
import com.github.teamjegl.asset.domain.WalletLedgerStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcWalletLedgerStore(
    private val db: JdbcClient,
) : WalletLedgerStore {
    override fun isCurrencyActive(currencyId: String): Boolean =
        db
            .sql("SELECT active FROM currency_definition WHERE id = :id FOR SHARE")
            .param("id", currencyId)
            .query(Boolean::class.javaObjectType)
            .optional()
            .orElse(false)

    override fun upsertAndLockBalance(
        ownerId: UUID,
        currencyId: String,
        now: Instant,
    ): WalletBalance {
        val offsetNow = now.atOffset(ZoneOffset.UTC)
        db
            .sql(
                """
                INSERT INTO wallet_balance (
                    owner_type, owner_id, currency_id, available, reserved, version, created_at, updated_at
                )
                VALUES ('USER', :ownerId, :currencyId, 0, 0, 1, :now, :now)
                ON CONFLICT (owner_type, owner_id, currency_id) DO NOTHING
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .param("now", offsetNow)
            .update()

        return checkNotNull(lockBalance(ownerId, currencyId))
    }

    override fun lockBalance(
        ownerId: UUID,
        currencyId: String,
    ): WalletBalance? =
        db
            .sql(
                """
                SELECT owner_id, currency_id, available, reserved, version, updated_at
                FROM wallet_balance
                WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                FOR UPDATE
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .query { row, _ -> mapBalance(row) }
            .optional()
            .orElse(null)

    override fun creditBalance(
        ownerId: UUID,
        currencyId: String,
        amount: Long,
        now: Instant,
    ): WalletBalance =
        db
            .sql(
                """
                UPDATE wallet_balance
                SET available = available + :amount,
                    version = version + 1,
                    updated_at = :now
                WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                RETURNING owner_id, currency_id, available, reserved, version, updated_at
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .param("amount", amount)
            .param("now", now.atOffset(ZoneOffset.UTC))
            .query { row, _ -> mapBalance(row) }
            .single()

    override fun debitBalanceIfSufficient(
        ownerId: UUID,
        currencyId: String,
        amount: Long,
        now: Instant,
    ): WalletBalance? =
        db
            .sql(
                """
                UPDATE wallet_balance
                SET available = available - :amount,
                    version = version + 1,
                    updated_at = :now
                WHERE owner_type = 'USER'
                  AND owner_id = :ownerId
                  AND currency_id = :currencyId
                  AND available >= :amount
                RETURNING owner_id, currency_id, available, reserved, version, updated_at
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .param("amount", amount)
            .param("now", now.atOffset(ZoneOffset.UTC))
            .query { row, _ -> mapBalance(row) }
            .optional()
            .orElse(null)

    override fun insertLedgerEntry(entry: NewWalletLedgerEntry): WalletLedgerEntry {
        val entryNumber =
            db
                .sql(
                    """
                    INSERT INTO wallet_ledger_entry (
                        id, owner_type, owner_id, currency_id, entry_type,
                        available_delta, reserved_delta, available_after, reserved_after,
                        caller_id, idempotency_key, reason_code,
                        cause_namespace, cause_type, cause_id, created_at
                    )
                    VALUES (
                        :id, 'USER', :ownerId, :currencyId, :entryType,
                        :availableDelta, :reservedDelta, :availableAfter, :reservedAfter,
                        :callerId, :idempotencyKey, :reasonCode,
                        :causeNamespace, :causeType, :causeId, :createdAt
                    )
                    RETURNING entry_number
                    """.trimIndent(),
                ).param("id", entry.id)
                .param("ownerId", entry.ownerRef.id)
                .param("currencyId", entry.currencyId)
                .param("entryType", entry.entryType.name)
                .param("availableDelta", entry.availableDelta)
                .param("reservedDelta", entry.reservedDelta)
                .param("availableAfter", entry.availableAfter)
                .param("reservedAfter", entry.reservedAfter)
                .param("callerId", entry.callerId)
                .param("idempotencyKey", entry.idempotencyKey)
                .param("reasonCode", entry.reasonCode)
                .param("causeNamespace", entry.causeRef.namespace)
                .param("causeType", entry.causeRef.type)
                .param("causeId", entry.causeRef.id)
                .param("createdAt", entry.createdAt.atOffset(ZoneOffset.UTC))
                .query(Long::class.javaObjectType)
                .single()

        return WalletLedgerEntry(
            id = entry.id,
            entryNumber = entryNumber,
            ownerRef = entry.ownerRef,
            currencyId = entry.currencyId,
            entryType = entry.entryType,
            availableDelta = entry.availableDelta,
            reservedDelta = entry.reservedDelta,
            availableAfter = entry.availableAfter,
            reservedAfter = entry.reservedAfter,
            callerId = entry.callerId,
            idempotencyKey = entry.idempotencyKey,
            reasonCode = entry.reasonCode,
            causeRef = entry.causeRef,
            createdAt = entry.createdAt,
        )
    }

    override fun insertAuditRecord(record: WalletAuditRecord) {
        db
            .sql(
                """
                INSERT INTO wallet_audit_record (
                    id, entry_id, client_id, action, owner_type, owner_id, currency_id,
                    amount, reason_code, cause_namespace, cause_type, cause_id,
                    idempotency_key, before_available, before_reserved,
                    after_available, after_reserved, request_id, correlation_id, recorded_at
                )
                VALUES (
                    :id, :entryId, :clientId, :action, 'USER', :ownerId, :currencyId,
                    :amount, :reasonCode, :causeNamespace, :causeType, :causeId,
                    :idempotencyKey, :beforeAvailable, :beforeReserved,
                    :afterAvailable, :afterReserved, :requestId, :correlationId, :recordedAt
                )
                """.trimIndent(),
            ).param("id", record.id)
            .param("entryId", record.entryId)
            .param("clientId", record.clientId)
            .param("action", record.action)
            .param("ownerId", record.ownerRef.id)
            .param("currencyId", record.currencyId)
            .param("amount", record.amount)
            .param("reasonCode", record.reasonCode)
            .param("causeNamespace", record.causeRef.namespace)
            .param("causeType", record.causeRef.type)
            .param("causeId", record.causeRef.id)
            .param("idempotencyKey", record.idempotencyKey)
            .param("beforeAvailable", record.beforeAvailable)
            .param("beforeReserved", record.beforeReserved)
            .param("afterAvailable", record.afterAvailable)
            .param("afterReserved", record.afterReserved)
            .param("requestId", record.requestId)
            .param("correlationId", record.correlationId)
            .param("recordedAt", record.time.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun listBalances(
        ownerId: UUID,
        currencyId: String?,
    ): List<WalletBalance> {
        val statement =
            if (currencyId == null) {
                db
                    .sql(
                        """
                        SELECT owner_id, currency_id, available, reserved, version, updated_at
                        FROM wallet_balance
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id LIKE 'tmp-%'
                        ORDER BY currency_id ASC
                        """.trimIndent(),
                    ).param("ownerId", ownerId)
            } else {
                db
                    .sql(
                        """
                        SELECT owner_id, currency_id, available, reserved, version, updated_at
                        FROM wallet_balance
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                        ORDER BY currency_id ASC
                        """.trimIndent(),
                    ).param("ownerId", ownerId)
                    .param("currencyId", currencyId)
            }
        return statement.query { row, _ -> mapBalance(row) }.list()
    }

    override fun listLedgerEntries(
        ownerId: UUID,
        currencyId: String,
        limit: Int,
    ): List<WalletLedgerEntry> =
        db
            .sql(
                """
                SELECT
                    id, entry_number, owner_id, currency_id, entry_type,
                    available_delta, reserved_delta, available_after, reserved_after,
                    caller_id, idempotency_key, reason_code,
                    cause_namespace, cause_type, cause_id, created_at
                FROM wallet_ledger_entry
                WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                ORDER BY entry_number DESC
                LIMIT :limit
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .param("limit", limit)
            .query { row, _ ->
                WalletLedgerEntry(
                    id = row.getObject("id", UUID::class.java),
                    entryNumber = row.getLong("entry_number"),
                    ownerRef = PrincipalRef(PrincipalType.USER, row.getObject("owner_id", UUID::class.java)),
                    currencyId = row.getString("currency_id"),
                    entryType = WalletLedgerEntryType.valueOf(row.getString("entry_type")),
                    availableDelta = row.getLong("available_delta"),
                    reservedDelta = row.getLong("reserved_delta"),
                    availableAfter = row.getLong("available_after"),
                    reservedAfter = row.getLong("reserved_after"),
                    callerId = row.getString("caller_id"),
                    idempotencyKey = row.getObject("idempotency_key", UUID::class.java),
                    reasonCode = row.getString("reason_code"),
                    causeRef =
                        ResourceRef(
                            namespace = row.getString("cause_namespace"),
                            type = row.getString("cause_type"),
                            id = row.getString("cause_id"),
                        ),
                    createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                )
            }.list()

    override fun findAuditByEntryId(entryId: UUID): WalletAuditRecord? =
        db
            .sql(
                """
                SELECT
                    id, entry_id, client_id, action, owner_id, currency_id,
                    amount, reason_code, cause_namespace, cause_type, cause_id,
                    idempotency_key, before_available, before_reserved,
                    after_available, after_reserved, request_id, correlation_id, recorded_at
                FROM wallet_audit_record
                WHERE entry_id = :entryId
                """.trimIndent(),
            ).param("entryId", entryId)
            .query { row, _ ->
                WalletAuditRecord(
                    id = row.getObject("id", UUID::class.java),
                    entryId = row.getObject("entry_id", UUID::class.java),
                    clientId = row.getString("client_id"),
                    action = row.getString("action"),
                    ownerRef = PrincipalRef(PrincipalType.USER, row.getObject("owner_id", UUID::class.java)),
                    currencyId = row.getString("currency_id"),
                    amount = row.getLong("amount"),
                    reasonCode = row.getString("reason_code"),
                    causeRef =
                        ResourceRef(
                            namespace = row.getString("cause_namespace"),
                            type = row.getString("cause_type"),
                            id = row.getString("cause_id"),
                        ),
                    idempotencyKey = row.getObject("idempotency_key", UUID::class.java),
                    beforeAvailable = row.getLong("before_available"),
                    beforeReserved = row.getLong("before_reserved"),
                    afterAvailable = row.getLong("after_available"),
                    afterReserved = row.getLong("after_reserved"),
                    requestId = row.getObject("request_id", UUID::class.java),
                    correlationId = row.getObject("correlation_id", UUID::class.java),
                    time = row.getObject("recorded_at", OffsetDateTime::class.java).toInstant(),
                )
            }.optional()
            .orElse(null)

    override fun reconcileBalance(
        ownerId: UUID,
        currencyId: String,
    ): BalanceReconciliation =
        db
            .sql(
                """
                SELECT
                    COALESCE((
                        SELECT available
                        FROM wallet_balance
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                    ), 0) AS balance_available,
                    COALESCE((
                        SELECT reserved
                        FROM wallet_balance
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                    ), 0) AS balance_reserved,
                    COALESCE((
                        SELECT SUM(available_delta)
                        FROM wallet_ledger_entry
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                    ), 0) AS ledger_available_sum,
                    COALESCE((
                        SELECT SUM(reserved_delta)
                        FROM wallet_ledger_entry
                        WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                    ), 0) AS ledger_reserved_sum
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .query { row, _ ->
                val balanceAvailable = row.getLong("balance_available")
                val balanceReserved = row.getLong("balance_reserved")
                val ledgerAvailableSum = row.getBigDecimal("ledger_available_sum").longValueExact()
                val ledgerReservedSum = row.getBigDecimal("ledger_reserved_sum").longValueExact()
                BalanceReconciliation(
                    ownerId = ownerId,
                    currencyId = currencyId,
                    balanceAvailable = balanceAvailable,
                    balanceReserved = balanceReserved,
                    ledgerAvailableSum = ledgerAvailableSum,
                    ledgerReservedSum = ledgerReservedSum,
                    consistent =
                        balanceAvailable == ledgerAvailableSum &&
                            balanceReserved == ledgerReservedSum,
                )
            }.single()

    private fun mapBalance(row: ResultSet): WalletBalance =
        WalletBalance(
            ownerRef = PrincipalRef(PrincipalType.USER, row.getObject("owner_id", UUID::class.java)),
            currencyId = row.getString("currency_id"),
            available = row.getLong("available"),
            reserved = row.getLong("reserved"),
            version = row.getLong("version"),
            updatedAt = row.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
        )
}
