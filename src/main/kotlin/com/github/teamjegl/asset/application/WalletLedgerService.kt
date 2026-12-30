package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.AssetProperties
import com.github.teamjegl.asset.domain.BalanceReconciliation
import com.github.teamjegl.asset.domain.MAX_SAFE_INTEGER
import com.github.teamjegl.asset.domain.NewWalletLedgerEntry
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.WalletAuditRecord
import com.github.teamjegl.asset.domain.WalletBalance
import com.github.teamjegl.asset.domain.WalletErrorCodes
import com.github.teamjegl.asset.domain.WalletLedgerEntry
import com.github.teamjegl.asset.domain.WalletLedgerEntryType
import com.github.teamjegl.asset.domain.WalletLedgerStore
import com.github.teamjegl.asset.domain.WalletMutationCommand
import com.github.teamjegl.asset.domain.WalletMutationOutcome
import com.github.teamjegl.asset.domain.isValidCurrencyId
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.valid
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal data class WalletCommittedSnapshot(
    val entry: WalletLedgerEntry,
    val balance: WalletBalance,
)

private sealed interface BalanceTransition {
    data class Applied(
        val updatedBalance: WalletBalance,
        val availableDelta: Long,
    ) : BalanceTransition

    data class Rejected(
        val code: String,
    ) : BalanceTransition
}

@Service
class WalletLedgerService(
    private val store: WalletLedgerStore,
    private val idempotency: IdempotencyStore,
    private val clock: Clock,
    private val jsonMapper: JsonMapper,
    private val properties: AssetProperties,
) {
    @Transactional
    fun issue(command: WalletMutationCommand): WalletMutationOutcome =
        executeIfEnabled(command, WalletLedgerEntryType.ISSUE) { before, now ->
            if (before.available > MAX_SAFE_INTEGER - command.amount) {
                BalanceTransition.Rejected(WalletErrorCodes.BALANCE_LIMIT_EXCEEDED)
            } else {
                val updated = store.creditBalance(command.ownerId, command.currencyId, command.amount, now)
                BalanceTransition.Applied(updatedBalance = updated, availableDelta = command.amount)
            }
        }

    @Transactional
    fun debit(command: WalletMutationCommand): WalletMutationOutcome =
        executeIfEnabled(command, WalletLedgerEntryType.DEBIT) { before, now ->
            val updated =
                if (before.available >= command.amount) {
                    store.debitBalanceIfSufficient(command.ownerId, command.currencyId, command.amount, now)
                } else {
                    null
                }
            if (updated == null) {
                BalanceTransition.Rejected(WalletErrorCodes.INSUFFICIENT_BALANCE)
            } else {
                BalanceTransition.Applied(updatedBalance = updated, availableDelta = -command.amount)
            }
        }

    @Transactional(readOnly = true)
    fun listBalances(
        ownerId: UUID,
        currencyId: String? = null,
    ): List<WalletBalance> {
        requireUuidV7(ownerId)
        if (currencyId != null) {
            valid(isValidCurrencyId(currencyId))
        }
        return store.listBalances(ownerId, currencyId)
    }

    @Transactional(readOnly = true)
    fun listLedgerEntries(
        ownerId: UUID,
        currencyId: String,
        limit: Int = DEFAULT_LEDGER_LIMIT,
    ): List<WalletLedgerEntry> {
        requireUuidV7(ownerId)
        valid(isValidCurrencyId(currencyId))
        valid(limit in 1..MAX_LEDGER_LIMIT)
        return store.listLedgerEntries(ownerId, currencyId, limit)
    }

    @Transactional(readOnly = true)
    fun findAuditByEntryId(entryId: UUID): WalletAuditRecord? {
        requireUuidV7(entryId)
        return store.findAuditByEntryId(entryId)
    }

    @Transactional(readOnly = true)
    fun verifyBalanceInvariant(
        ownerId: UUID,
        currencyId: String,
    ): BalanceReconciliation {
        requireUuidV7(ownerId)
        valid(isValidCurrencyId(currencyId))
        return store.reconcileBalance(ownerId, currencyId)
    }

    private fun executeIfEnabled(
        command: WalletMutationCommand,
        entryType: WalletLedgerEntryType,
        applyTransition: (WalletBalance, Instant) -> BalanceTransition,
    ): WalletMutationOutcome =
        if (properties.wallet.mutationsEnabled()) {
            executeMutation(command, entryType, applyTransition)
        } else {
            WalletMutationOutcome.FeatureDisabled
        }

    private fun executeMutation(
        command: WalletMutationCommand,
        entryType: WalletLedgerEntryType,
        applyTransition: (WalletBalance, Instant) -> BalanceTransition,
    ): WalletMutationOutcome {
        val scope = IdempotencyScope(command.callerId(), entryType.operation, command.idempotencyKey)
        val requestHash = command.requestHash()
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)

        fun recordRejection(code: String): WalletMutationOutcome.Rejected {
            idempotency.save(
                scope = scope,
                result =
                    StoredIdempotencyResult(
                        requestHash = requestHash,
                        responseStatus = HTTP_CONFLICT,
                        errorCode = code,
                        responseBody = null,
                        createdAt = now,
                    ),
            )
            return WalletMutationOutcome.Rejected(code = code, replayed = false)
        }

        if (!idempotency.tryLock(scope)) {
            return WalletMutationOutcome.InProgress
        }
        val existing = idempotency.find(scope)
        return when {
            existing != null -> {
                when {
                    existing.requestHash != requestHash -> {
                        WalletMutationOutcome.KeyMismatch
                    }

                    existing.errorCode != null -> {
                        WalletMutationOutcome.Rejected(existing.errorCode, replayed = true)
                    }

                    else -> {
                        val body = requireNotNull(existing.responseBody) { "Missing committed idempotency snapshot" }
                        val snapshot = jsonMapper.readValue(body, WalletCommittedSnapshot::class.java)
                        WalletMutationOutcome.Committed(snapshot.entry, snapshot.balance, replayed = true)
                    }
                }
            }

            !store.isCurrencyActive(command.currencyId) -> {
                recordRejection(WalletErrorCodes.CURRENCY_NOT_ACTIVE)
            }

            else -> {
                val before =
                    when (entryType) {
                        WalletLedgerEntryType.ISSUE -> {
                            store.upsertAndLockBalance(command.ownerId, command.currencyId, now)
                        }

                        WalletLedgerEntryType.DEBIT -> {
                            store.lockBalance(command.ownerId, command.currencyId)
                        }
                    }
                if (before == null) {
                    recordRejection(WalletErrorCodes.INSUFFICIENT_BALANCE)
                } else {
                    when (val transition = applyTransition(before, now)) {
                        is BalanceTransition.Rejected -> {
                            recordRejection(transition.code)
                        }

                        is BalanceTransition.Applied -> {
                            commitMutation(scope, requestHash, command, entryType, before, transition, now)
                        }
                    }
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun commitMutation(
        scope: IdempotencyScope,
        requestHash: String,
        command: WalletMutationCommand,
        entryType: WalletLedgerEntryType,
        before: WalletBalance,
        transition: BalanceTransition.Applied,
        now: Instant,
    ): WalletMutationOutcome.Committed {
        val ownerRef = PrincipalRef(PrincipalType.USER, command.ownerId)
        val after = transition.updatedBalance
        val entry =
            store.insertLedgerEntry(
                NewWalletLedgerEntry(
                    id = newId(),
                    ownerRef = ownerRef,
                    currencyId = command.currencyId,
                    entryType = entryType,
                    availableDelta = transition.availableDelta,
                    reservedDelta = 0L,
                    availableAfter = after.available,
                    reservedAfter = after.reserved,
                    callerId = scope.callerId,
                    idempotencyKey = command.idempotencyKey,
                    reasonCode = command.reasonCode,
                    causeRef = command.causeRef,
                    createdAt = now,
                ),
            )
        store.insertAuditRecord(
            WalletAuditRecord(
                id = newId(),
                entryId = entry.id,
                clientId = command.clientId,
                action = entryType.operation,
                ownerRef = ownerRef,
                currencyId = command.currencyId,
                amount = command.amount,
                reasonCode = command.reasonCode,
                causeRef = command.causeRef,
                idempotencyKey = command.idempotencyKey,
                beforeAvailable = before.available,
                beforeReserved = before.reserved,
                afterAvailable = after.available,
                afterReserved = after.reserved,
                requestId = command.requestId,
                correlationId = command.correlationId,
                time = now,
            ),
        )
        val snapshotBody = jsonMapper.writeValueAsString(WalletCommittedSnapshot(entry = entry, balance = after))
        idempotency.save(
            scope = scope,
            result =
                StoredIdempotencyResult(
                    requestHash = requestHash,
                    responseStatus = HTTP_CREATED,
                    errorCode = null,
                    responseBody = snapshotBody,
                    createdAt = now,
                ),
        )
        return WalletMutationOutcome.Committed(entry = entry, balance = after, replayed = false)
    }

    private companion object {
        const val HTTP_CREATED = 201
        const val HTTP_CONFLICT = 409
        const val DEFAULT_LEDGER_LIMIT = 50
        const val MAX_LEDGER_LIMIT = 1000
    }
}
