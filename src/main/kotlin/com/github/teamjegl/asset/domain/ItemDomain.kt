package com.github.teamjegl.asset.domain

import com.fasterxml.jackson.annotation.JsonInclude
import java.time.Instant
import java.util.UUID

const val OPENING_ENTITLEMENT_TARGET_DOMAIN = "community.space-opening"

enum class ItemKind { ENTITLEMENT }

enum class ItemInstanceType { INSTANCE }

enum class ItemBinding { NONE, USER_BOUND }

enum class ItemStatus { AVAILABLE, RESERVED, CONSUMED }

enum class EntitlementEffectType { CONSUMABLE }

enum class ReservationPurpose { COMMUNITY_SPACE_OPENING }

enum class ItemLedgerAction { GRANT, USER_LOCK, USER_UNLOCK, RESERVE, CONFIRM, RELEASE }

enum class GrantReasonCode { E2E_TEST_SETUP, OPERATIONS_SUPPORT }

data class ItemActionPolicies(
    val tradable: Boolean = false,
    val exchangeable: Boolean = false,
    val giftable: Boolean = false,
    val sellable: Boolean = false,
    val auctionable: Boolean = false,
    val discardable: Boolean = false,
    val usable: Boolean = false,
    val transformable: Boolean = false,
)

data class ItemDefinition(
    val id: UUID,
    val code: String,
    val kind: ItemKind = ItemKind.ENTITLEMENT,
    val instanceType: ItemInstanceType = ItemInstanceType.INSTANCE,
    val defaultBinding: ItemBinding = ItemBinding.USER_BOUND,
    val effectType: EntitlementEffectType? = EntitlementEffectType.CONSUMABLE,
    val targetDomain: String? = null,
    val policies: ItemActionPolicies = ItemActionPolicies(),
    val active: Boolean = true,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    init {
        requireUuidV7(id)
        valid(codePattern.matches(code))
        valid(targetDomain == null || targetDomainPattern.matches(targetDomain))
        if (kind == ItemKind.ENTITLEMENT) {
            valid(effectType != null && targetDomain != null)
        }
    }

    fun toEntitlementView(): EntitlementView? =
        if (kind == ItemKind.ENTITLEMENT && effectType != null && targetDomain != null) {
            EntitlementView(effectType = effectType, targetDomain = targetDomain)
        } else {
            null
        }

    private companion object {
        val codePattern = Regex("^[a-z][a-z0-9-]{1,63}$")
        val targetDomainPattern = Regex("^[a-z][a-z0-9.-]{1,63}$")
    }
}

data class ItemLockState(
    val user: Boolean,
    val system: Boolean,
)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class ItemReservationView(
    val purpose: ReservationPurpose,
    val expiresAt: Instant?,
)

data class EntitlementView(
    val effectType: EntitlementEffectType,
    val targetDomain: String,
) {
    init {
        valid(targetDomain == OPENING_ENTITLEMENT_TARGET_DOMAIN)
    }
}

@JsonInclude(JsonInclude.Include.ALWAYS)
data class InventoryItem(
    val itemId: UUID,
    val definitionId: UUID,
    val instanceType: ItemInstanceType = ItemInstanceType.INSTANCE,
    val kind: ItemKind = ItemKind.ENTITLEMENT,
    val status: ItemStatus,
    val binding: ItemBinding,
    val version: Long,
    val locks: ItemLockState,
    val reservation: ItemReservationView?,
    val entitlement: EntitlementView?,
    val policies: ItemActionPolicies,
    val acquiredAt: Instant,
    val consumedAt: Instant?,
)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class InventoryItemPage(
    val items: List<InventoryItem>,
    val nextCursor: String?,
)

data class ItemLedgerEntry(
    val id: UUID,
    val entryNumber: Long? = null,
    val itemId: UUID,
    val ownerRef: PrincipalRef,
    val definitionId: UUID,
    val action: ItemLedgerAction,
    val actorRef: PrincipalRef,
    val reasonCode: String? = null,
    val itemVersion: Long,
    val idempotencyKey: UUID? = null,
    val createdAt: Instant,
) {
    init {
        requireUuidV7(id)
        requireUuidV7(itemId)
        requireUuidV7(definitionId)
        valid(itemVersion >= 1)
        valid(reasonCode == null || isValidCode(reasonCode))
        idempotencyKey?.let(::requireUuidV7)
    }
}

data class ItemGranted(
    val result: String = "GRANTED",
    val grantId: UUID,
    val recipientRef: PrincipalRef,
    val itemId: UUID,
    val definitionId: UUID,
    val grantedAt: Instant,
)

data class AdminGrantCommand(
    val actorId: UUID,
    val grantId: UUID,
    val recipientId: UUID,
    val definitionId: UUID,
    val reasonCode: GrantReasonCode,
    val note: String? = null,
    val requestId: UUID = newId(),
    val correlationId: UUID = newId(),
) {
    init {
        requireUuidV7(actorId)
        requireUuidV7(grantId)
        requireUuidV7(recipientId)
        requireUuidV7(definitionId)
        valid(note == null || note.codePointCount(0, note.length) <= MAX_NOTE_LENGTH)
        requireUuidV7(requestId)
        requireUuidV7(correlationId)
    }

    private companion object {
        const val MAX_NOTE_LENGTH = 500
    }
}

sealed interface GrantOutcome {
    data class Granted(
        val granted: ItemGranted,
        val replayed: Boolean,
    ) : GrantOutcome

    data class Rejected(
        val code: String,
        val replayed: Boolean,
    ) : GrantOutcome

    data object FeatureDisabled : GrantOutcome

    data object InProgress : GrantOutcome

    data object KeyMismatch : GrantOutcome
}
