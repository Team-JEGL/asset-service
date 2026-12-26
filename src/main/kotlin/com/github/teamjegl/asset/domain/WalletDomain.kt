package com.github.teamjegl.asset.domain

import java.time.Instant
import java.util.UUID

private val currencyIdPattern = Regex("^tmp-[a-z0-9]+(-[a-z0-9]+)*$")
private const val MAX_CURRENCY_ID_LENGTH = 40
private const val MAX_CLIENT_ID_LENGTH = 255

fun isValidCurrencyId(value: String?): Boolean =
    value != null &&
        value.length <= MAX_CURRENCY_ID_LENGTH &&
        currencyIdPattern.matches(value)

object WalletErrorCodes {
    const val CURRENCY_NOT_ACTIVE = "ASSET_CURRENCY_NOT_ACTIVE"
    const val BALANCE_LIMIT_EXCEEDED = "ASSET_BALANCE_LIMIT_EXCEEDED"
    const val INSUFFICIENT_BALANCE = "ASSET_INSUFFICIENT_BALANCE"
    const val FEATURE_DISABLED = "ASSET_FEATURE_DISABLED"
    const val REQUEST_IN_PROGRESS = "IDEMPOTENCY_REQUEST_IN_PROGRESS"
    const val KEY_MISMATCH = "IDEMPOTENCY_KEY_MISMATCH"
}

data class WalletBalance(
    val ownerRef: PrincipalRef,
    val currencyId: String,
    val available: Long,
    val reserved: Long,
    val version: Long,
    val updatedAt: Instant,
) {
    init {
        valid(ownerRef.type == PrincipalType.USER)
        valid(isValidCurrencyId(currencyId))
        valid(available in 0..MAX_SAFE_INTEGER)
        valid(reserved in 0..MAX_SAFE_INTEGER)
        valid(version >= 1L)
    }
}

enum class WalletLedgerEntryType(
    val operation: String,
) {
    ISSUE("WALLET_ISSUE"),
    DEBIT("WALLET_DEBIT"),
}

data class WalletLedgerEntry(
    val id: UUID,
    val entryNumber: Long,
    val ownerRef: PrincipalRef,
    val currencyId: String,
    val entryType: WalletLedgerEntryType,
    val availableDelta: Long,
    val reservedDelta: Long,
    val availableAfter: Long,
    val reservedAfter: Long,
    val callerId: String,
    val idempotencyKey: UUID,
    val reasonCode: String,
    val causeRef: ResourceRef,
    val createdAt: Instant,
) {
    init {
        requireUuidV7(id)
        valid(entryNumber >= 1L)
        valid(ownerRef.type == PrincipalType.USER)
        valid(isValidCurrencyId(currencyId))
        valid(availableAfter in 0..MAX_SAFE_INTEGER)
        valid(reservedAfter in 0..MAX_SAFE_INTEGER)
        valid(callerId.isNotBlank() && callerId.length <= MAX_CLIENT_ID_LENGTH)
        requireUuidV7(idempotencyKey)
        valid(isValidCode(reasonCode))
    }
}

data class WalletAuditRecord(
    val id: UUID,
    val entryId: UUID,
    val clientId: String,
    val action: String,
    val ownerRef: PrincipalRef,
    val currencyId: String,
    val amount: Long,
    val reasonCode: String,
    val causeRef: ResourceRef,
    val idempotencyKey: UUID,
    val beforeAvailable: Long,
    val beforeReserved: Long,
    val afterAvailable: Long,
    val afterReserved: Long,
    val requestId: UUID,
    val correlationId: UUID,
    val time: Instant,
) {
    init {
        requireUuidV7(id)
        requireUuidV7(entryId)
        valid(clientId.isNotBlank() && clientId.length <= MAX_CLIENT_ID_LENGTH)
        valid(isValidCode(action))
        valid(ownerRef.type == PrincipalType.USER)
        valid(isValidCurrencyId(currencyId))
        valid(amount in 1..MAX_SAFE_INTEGER)
        valid(isValidCode(reasonCode))
        requireUuidV7(idempotencyKey)
        valid(beforeAvailable in 0..MAX_SAFE_INTEGER)
        valid(beforeReserved in 0..MAX_SAFE_INTEGER)
        valid(afterAvailable in 0..MAX_SAFE_INTEGER)
        valid(afterReserved in 0..MAX_SAFE_INTEGER)
        requireUuidV7(requestId)
        requireUuidV7(correlationId)
    }
}

data class WalletMutationCommand(
    val clientId: String,
    val idempotencyKey: UUID,
    val ownerId: UUID,
    val currencyId: String,
    val amount: Long,
    val reasonCode: String,
    val causeRef: ResourceRef,
    val requestId: UUID,
    val correlationId: UUID,
) {
    init {
        valid(clientId.isNotBlank() && clientId.length <= MAX_CLIENT_ID_LENGTH)
        requireUuidV7(idempotencyKey)
        requireUuidV7(ownerId)
        valid(isValidCurrencyId(currencyId))
        valid(amount in 1..MAX_SAFE_INTEGER)
        valid(isValidCode(reasonCode))
        requireUuidV7(requestId)
        requireUuidV7(correlationId)
    }

    fun callerId(): String {
        val prefixed = "client:$clientId"
        return if (prefixed.length <= MAX_CLIENT_ID_LENGTH) prefixed else "client-sha256:${sha256Hex(clientId)}"
    }

    fun requestHash(): String =
        sha256Hex(
            listOf(
                ownerId.toString(),
                currencyId,
                amount.toString(),
                reasonCode,
                causeRef.namespace,
                causeRef.type,
                causeRef.id,
            ).joinToString("\u0000"),
        )
}

sealed interface WalletMutationOutcome {
    data class Committed(
        val entry: WalletLedgerEntry,
        val balance: WalletBalance,
        val replayed: Boolean,
    ) : WalletMutationOutcome

    data class Rejected(
        val code: String,
        val replayed: Boolean,
    ) : WalletMutationOutcome

    data object FeatureDisabled : WalletMutationOutcome {
        val code: String = WalletErrorCodes.FEATURE_DISABLED
    }

    data object InProgress : WalletMutationOutcome {
        val code: String = WalletErrorCodes.REQUEST_IN_PROGRESS
    }

    data object KeyMismatch : WalletMutationOutcome {
        val code: String = WalletErrorCodes.KEY_MISMATCH
    }
}

data class BalanceReconciliation(
    val ownerId: UUID,
    val currencyId: String,
    val balanceAvailable: Long,
    val balanceReserved: Long,
    val ledgerAvailableSum: Long,
    val ledgerReservedSum: Long,
    val consistent: Boolean,
)

data class NewWalletLedgerEntry(
    val id: UUID,
    val ownerRef: PrincipalRef,
    val currencyId: String,
    val entryType: WalletLedgerEntryType,
    val availableDelta: Long,
    val reservedDelta: Long,
    val availableAfter: Long,
    val reservedAfter: Long,
    val callerId: String,
    val idempotencyKey: UUID,
    val reasonCode: String,
    val causeRef: ResourceRef,
    val createdAt: Instant,
)

interface WalletLedgerStore : WalletLedgerQueries {
    fun isCurrencyActive(currencyId: String): Boolean

    fun lockBalance(
        ownerId: UUID,
        currencyId: String,
    ): WalletBalance?

    fun upsertAndLockBalance(
        ownerId: UUID,
        currencyId: String,
        now: Instant,
    ): WalletBalance

    fun creditBalance(
        ownerId: UUID,
        currencyId: String,
        amount: Long,
        now: Instant,
    ): WalletBalance

    fun debitBalanceIfSufficient(
        ownerId: UUID,
        currencyId: String,
        amount: Long,
        now: Instant,
    ): WalletBalance?

    fun insertLedgerEntry(entry: NewWalletLedgerEntry): WalletLedgerEntry

    fun insertAuditRecord(record: WalletAuditRecord)
}

interface WalletLedgerQueries {
    fun listBalances(
        ownerId: UUID,
        currencyId: String? = null,
    ): List<WalletBalance>

    fun listLedgerEntries(
        ownerId: UUID,
        currencyId: String,
        limit: Int,
    ): List<WalletLedgerEntry>

    fun findAuditByEntryId(entryId: UUID): WalletAuditRecord?

    fun reconcileBalance(
        ownerId: UUID,
        currencyId: String,
    ): BalanceReconciliation
}
