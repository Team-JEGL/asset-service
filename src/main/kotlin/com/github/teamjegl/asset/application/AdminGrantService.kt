package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.AssetProperties
import com.github.teamjegl.asset.domain.AdminGrantCommand
import com.github.teamjegl.asset.domain.EntitlementEffectType
import com.github.teamjegl.asset.domain.GrantOutcome
import com.github.teamjegl.asset.domain.InventoryItem
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.ItemGranted
import com.github.teamjegl.asset.domain.ItemInstanceType
import com.github.teamjegl.asset.domain.ItemKind
import com.github.teamjegl.asset.domain.ItemLedgerAction
import com.github.teamjegl.asset.domain.ItemLedgerEntry
import com.github.teamjegl.asset.domain.ItemLockState
import com.github.teamjegl.asset.domain.ItemStatus
import com.github.teamjegl.asset.domain.OPENING_ENTITLEMENT_TARGET_DOMAIN
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.sha256Hex
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class AdminGrantService(
    private val properties: AssetProperties,
    private val itemStore: ItemStore,
    private val idempotencyStore: IdempotencyStore,
    private val adminAuditStore: AdminAuditStore,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    @Transactional
    fun grant(command: AdminGrantCommand): GrantOutcome =
        if (!properties.adminItemGrant.enabled) {
            GrantOutcome.FeatureDisabled
        } else {
            executeGrant(command)
        }

    private fun executeGrant(command: AdminGrantCommand): GrantOutcome {
        val scope = IdempotencyScope("actor:${command.actorId}", OPERATION_ADMIN_GRANT_ITEM, command.grantId)
        return if (!idempotencyStore.tryLock(scope)) {
            GrantOutcome.InProgress
        } else {
            val requestHash = canonicalHash(command)
            val existing = idempotencyStore.find(scope)
            if (existing != null) {
                replay(existing, requestHash)
            } else {
                evaluateAndCommit(command, scope, requestHash)
            }
        }
    }

    private fun replay(
        existing: StoredIdempotencyResult,
        requestHash: String,
    ): GrantOutcome =
        when {
            existing.requestHash != requestHash -> {
                GrantOutcome.KeyMismatch
            }

            existing.errorCode != null -> {
                GrantOutcome.Rejected(existing.errorCode, replayed = true)
            }

            else -> {
                val body = requireNotNull(existing.responseBody) { "Missing stored ItemGranted payload" }
                GrantOutcome.Granted(mapper.readValue(body, ItemGranted::class.java), replayed = true)
            }
        }

    private fun evaluateAndCommit(
        command: AdminGrantCommand,
        scope: IdempotencyScope,
        requestHash: String,
    ): GrantOutcome {
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
        val definition = itemStore.findDefinitionById(command.definitionId)
        val grantable = isGrantable(definition)
        return if (!grantable) {
            idempotencyStore.save(
                scope,
                StoredIdempotencyResult(
                    requestHash = requestHash,
                    responseStatus = 409,
                    errorCode = CODE_NOT_GRANTABLE,
                    responseBody = null,
                    createdAt = now,
                ),
            )
            GrantOutcome.Rejected(CODE_NOT_GRANTABLE, replayed = false)
        } else {
            commitGrant(command, requireNotNull(definition), scope, requestHash, now)
        }
    }

    private fun isGrantable(definition: ItemDefinition?): Boolean =
        definition != null &&
            definition.active &&
            definition.kind == ItemKind.ENTITLEMENT &&
            definition.instanceType == ItemInstanceType.INSTANCE &&
            definition.effectType == EntitlementEffectType.CONSUMABLE &&
            definition.targetDomain == OPENING_ENTITLEMENT_TARGET_DOMAIN &&
            definition.id in properties.adminItemGrant.allowedDefinitionIds

    private fun commitGrant(
        command: AdminGrantCommand,
        definition: ItemDefinition,
        scope: IdempotencyScope,
        requestHash: String,
        now: Instant,
    ): GrantOutcome.Granted {
        val itemId = newId()
        val recipientRef = PrincipalRef(PrincipalType.USER, command.recipientId)
        val actorRef = PrincipalRef(PrincipalType.USER, command.actorId)
        persistGrantedItem(command, definition, itemId, recipientRef, actorRef, now)
        val granted =
            ItemGranted(
                result = "GRANTED",
                grantId = command.grantId,
                recipientRef = recipientRef,
                itemId = itemId,
                definitionId = definition.id,
                grantedAt = now,
            )
        idempotencyStore.save(
            scope,
            StoredIdempotencyResult(
                requestHash = requestHash,
                responseStatus = 201,
                errorCode = null,
                responseBody = mapper.writeValueAsString(granted),
                createdAt = now,
            ),
        )
        return GrantOutcome.Granted(granted, replayed = false)
    }

    private fun persistGrantedItem(
        command: AdminGrantCommand,
        definition: ItemDefinition,
        itemId: UUID,
        recipientRef: PrincipalRef,
        actorRef: PrincipalRef,
        now: Instant,
    ) {
        val item =
            InventoryItem(
                itemId = itemId,
                definitionId = definition.id,
                instanceType = definition.instanceType,
                kind = definition.kind,
                status = ItemStatus.AVAILABLE,
                binding = definition.defaultBinding,
                version = 1L,
                locks = ItemLockState(user = false, system = false),
                reservation = null,
                entitlement = definition.toEntitlementView(),
                policies = definition.policies,
                acquiredAt = now,
                consumedAt = null,
            )
        itemStore.insertInventoryItem(command.recipientId, item, now)
        itemStore.appendLedgerEntry(
            ItemLedgerEntry(
                id = newId(),
                itemId = itemId,
                ownerRef = recipientRef,
                definitionId = definition.id,
                action = ItemLedgerAction.GRANT,
                actorRef = actorRef,
                reasonCode = command.reasonCode.name,
                itemVersion = 1L,
                idempotencyKey = command.grantId,
                createdAt = now,
            ),
        )
        adminAuditStore.append(
            AdminAuditRecord(
                id = newId(),
                actor = actorRef,
                action = ACTION_ASSET_ITEM_GRANTED,
                target = ResourceRef("asset", "item", itemId.toString()),
                reason = command.reasonCode.name,
                beforeState = null,
                afterState = STATE_ITEM_AVAILABLE,
                requestId = command.requestId,
                correlationId = command.correlationId,
                time = now,
            ),
        )
    }

    private fun canonicalHash(command: AdminGrantCommand): String {
        val canonical =
            linkedMapOf<String, Any?>(
                "recipientType" to PrincipalType.USER.name,
                "recipientId" to command.recipientId.toString(),
                "definitionId" to command.definitionId.toString(),
                "reasonCode" to command.reasonCode.name,
                "note" to command.note,
            )
        return sha256Hex(mapper.writeValueAsString(canonical))
    }

    companion object {
        const val OPERATION_ADMIN_GRANT_ITEM = "ADMIN_GRANT_ITEM"
        const val ACTION_ASSET_ITEM_GRANTED = "ASSET_ITEM_GRANTED"
        const val STATE_ITEM_AVAILABLE = "ITEM_AVAILABLE"
        const val CODE_NOT_GRANTABLE = "ASSET_ITEM_DEFINITION_NOT_GRANTABLE"
    }
}
