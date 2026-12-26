package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.InventoryCursor
import com.github.teamjegl.asset.application.ItemStore
import com.github.teamjegl.asset.domain.EntitlementEffectType
import com.github.teamjegl.asset.domain.EntitlementView
import com.github.teamjegl.asset.domain.InventoryItem
import com.github.teamjegl.asset.domain.ItemActionPolicies
import com.github.teamjegl.asset.domain.ItemBinding
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.ItemInstanceType
import com.github.teamjegl.asset.domain.ItemKind
import com.github.teamjegl.asset.domain.ItemLedgerAction
import com.github.teamjegl.asset.domain.ItemLedgerEntry
import com.github.teamjegl.asset.domain.ItemLockState
import com.github.teamjegl.asset.domain.ItemReservationView
import com.github.teamjegl.asset.domain.ItemStatus
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.ReservationPurpose
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcItemStore(
    private val db: JdbcClient,
) : ItemStore {
    override fun saveDefinition(definition: ItemDefinition): ItemDefinition {
        db
            .sql(
                """
                INSERT INTO item_definition (
                    id, code, kind, instance_type, default_binding, effect_type, target_domain,
                    tradable, exchangeable, giftable, sellable, auctionable, discardable, usable, transformable,
                    active, created_at, updated_at
                )
                VALUES (
                    :id, :code, :kind, :instanceType, :defaultBinding, :effectType, :targetDomain,
                    :tradable, :exchangeable, :giftable, :sellable, :auctionable, :discardable, :usable,
                    :transformable, :active, :createdAt, :updatedAt
                )
                ON CONFLICT (id) DO UPDATE SET
                    code = EXCLUDED.code,
                    kind = EXCLUDED.kind,
                    instance_type = EXCLUDED.instance_type,
                    default_binding = EXCLUDED.default_binding,
                    effect_type = EXCLUDED.effect_type,
                    target_domain = EXCLUDED.target_domain,
                    tradable = EXCLUDED.tradable,
                    exchangeable = EXCLUDED.exchangeable,
                    giftable = EXCLUDED.giftable,
                    sellable = EXCLUDED.sellable,
                    auctionable = EXCLUDED.auctionable,
                    discardable = EXCLUDED.discardable,
                    usable = EXCLUDED.usable,
                    transformable = EXCLUDED.transformable,
                    active = EXCLUDED.active,
                    updated_at = EXCLUDED.updated_at
                """.trimIndent(),
            ).param("id", definition.id)
            .param("code", definition.code)
            .param("kind", definition.kind.name)
            .param("instanceType", definition.instanceType.name)
            .param("defaultBinding", definition.defaultBinding.name)
            .param("effectType", definition.effectType?.name, Types.VARCHAR)
            .param("targetDomain", definition.targetDomain, Types.VARCHAR)
            .param("tradable", definition.policies.tradable)
            .param("exchangeable", definition.policies.exchangeable)
            .param("giftable", definition.policies.giftable)
            .param("sellable", definition.policies.sellable)
            .param("auctionable", definition.policies.auctionable)
            .param("discardable", definition.policies.discardable)
            .param("usable", definition.policies.usable)
            .param("transformable", definition.policies.transformable)
            .param("active", definition.active)
            .param("createdAt", definition.createdAt.atOffset(ZoneOffset.UTC))
            .param("updatedAt", definition.updatedAt.atOffset(ZoneOffset.UTC))
            .update()
        return definition
    }

    override fun findDefinitionById(id: UUID): ItemDefinition? =
        db
            .sql("$DEFINITION_SELECT WHERE id = :id")
            .param("id", id)
            .query { row, _ -> mapDefinition(row) }
            .optional()
            .orElse(null)

    override fun listActiveDefinitions(): List<ItemDefinition> =
        db
            .sql("$DEFINITION_SELECT WHERE active = TRUE ORDER BY created_at ASC, id ASC")
            .query { row, _ -> mapDefinition(row) }
            .list()

    override fun insertInventoryItem(
        ownerId: UUID,
        item: InventoryItem,
        updatedAt: Instant,
    ) {
        db
            .sql(
                """
                INSERT INTO inventory_item (
                    id, owner_type, owner_id, definition_id, status, binding, version,
                    user_locked, system_locked, reservation_purpose, reservation_expires_at,
                    acquired_at, consumed_at, updated_at
                )
                VALUES (
                    :id, 'USER', :ownerId, :definitionId, :status, :binding, :version,
                    :userLocked, :systemLocked, :reservationPurpose, :reservationExpiresAt,
                    :acquiredAt, :consumedAt, :updatedAt
                )
                """.trimIndent(),
            ).param("id", item.itemId)
            .param("ownerId", ownerId)
            .param("definitionId", item.definitionId)
            .param("status", item.status.name)
            .param("binding", item.binding.name)
            .param("version", item.version)
            .param("userLocked", item.locks.user)
            .param("systemLocked", item.locks.system)
            .param("reservationPurpose", item.reservation?.purpose?.name, Types.VARCHAR)
            .param(
                "reservationExpiresAt",
                item.reservation?.expiresAt?.atOffset(ZoneOffset.UTC),
                Types.TIMESTAMP_WITH_TIMEZONE,
            ).param("acquiredAt", item.acquiredAt.atOffset(ZoneOffset.UTC))
            .param("consumedAt", item.consumedAt?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("updatedAt", updatedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun findByOwnerAndId(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem? =
        db
            .sql("$INVENTORY_SELECT WHERE i.owner_type = 'USER' AND i.owner_id = :ownerId AND i.id = :itemId")
            .param("ownerId", ownerId)
            .param("itemId", itemId)
            .query { row, _ -> mapInventoryItem(row) }
            .optional()
            .orElse(null)

    override fun findByOwnerAndIdForUpdate(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem? =
        db
            .sql(
                """
                $INVENTORY_SELECT
                WHERE i.owner_type = 'USER' AND i.owner_id = :ownerId AND i.id = :itemId
                FOR UPDATE OF i
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("itemId", itemId)
            .query { row, _ -> mapInventoryItem(row) }
            .optional()
            .orElse(null)

    override fun updateUserLock(
        itemId: UUID,
        userLocked: Boolean,
        version: Long,
        updatedAt: Instant,
    ) {
        db
            .sql(
                """
                UPDATE inventory_item
                SET user_locked = :userLocked, version = :version, updated_at = :updatedAt
                WHERE id = :itemId
                """.trimIndent(),
            ).param("userLocked", userLocked)
            .param("version", version)
            .param("updatedAt", updatedAt.atOffset(ZoneOffset.UTC))
            .param("itemId", itemId)
            .update()
    }

    override fun listByOwner(
        ownerId: UUID,
        status: ItemStatus?,
        cursor: InventoryCursor?,
        limit: Int,
    ): List<InventoryItem> {
        val statusClause = if (status != null) "AND i.status = :status" else "AND i.status IN ('AVAILABLE', 'RESERVED')"
        val cursorClause =
            if (cursor != null) "AND (i.acquired_at, i.id) < (:cursorAcquiredAt, :cursorItemId)" else ""
        val sql =
            """
            $INVENTORY_SELECT
            WHERE i.owner_type = 'USER'
              AND i.owner_id = :ownerId
              $statusClause
              $cursorClause
            ORDER BY i.acquired_at DESC, i.id DESC
            LIMIT :limit
            """.trimIndent()
        var spec = db.sql(sql).param("ownerId", ownerId).param("limit", limit)
        if (status != null) {
            spec = spec.param("status", status.name)
        }
        if (cursor != null) {
            spec =
                spec
                    .param("cursorAcquiredAt", cursor.acquiredAt.atOffset(ZoneOffset.UTC))
                    .param("cursorItemId", cursor.itemId)
        }
        return spec.query { row, _ -> mapInventoryItem(row) }.list()
    }

    override fun appendLedgerEntry(entry: ItemLedgerEntry) {
        db
            .sql(
                """
                INSERT INTO item_ledger_entry (
                    id, item_id, owner_type, owner_id, definition_id, action,
                    actor_type, actor_id, reason_code, item_version, idempotency_key, created_at
                )
                VALUES (
                    :id, :itemId, :ownerType, :ownerId, :definitionId, :action,
                    :actorType, :actorId, :reasonCode, :itemVersion, :idempotencyKey, :createdAt
                )
                """.trimIndent(),
            ).param("id", entry.id)
            .param("itemId", entry.itemId)
            .param("ownerType", entry.ownerRef.type.name)
            .param("ownerId", entry.ownerRef.id)
            .param("definitionId", entry.definitionId)
            .param("action", entry.action.name)
            .param("actorType", entry.actorRef.type.name)
            .param("actorId", entry.actorRef.id)
            .param("reasonCode", entry.reasonCode, Types.VARCHAR)
            .param("itemVersion", entry.itemVersion)
            .param("idempotencyKey", entry.idempotencyKey, Types.OTHER)
            .param("createdAt", entry.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun listLedgerEntriesByItem(itemId: UUID): List<ItemLedgerEntry> =
        db
            .sql(
                """
                SELECT id, entry_number, item_id, owner_type, owner_id, definition_id, action,
                       actor_type, actor_id, reason_code, item_version, idempotency_key, created_at
                FROM item_ledger_entry
                WHERE item_id = :itemId
                ORDER BY entry_number ASC
                """.trimIndent(),
            ).param("itemId", itemId)
            .query { row, _ ->
                ItemLedgerEntry(
                    id = row.getObject("id", UUID::class.java),
                    entryNumber = row.getLong("entry_number"),
                    itemId = row.getObject("item_id", UUID::class.java),
                    ownerRef =
                        PrincipalRef(
                            PrincipalType.valueOf(row.getString("owner_type")),
                            row.getObject("owner_id", UUID::class.java),
                        ),
                    definitionId = row.getObject("definition_id", UUID::class.java),
                    action = ItemLedgerAction.valueOf(row.getString("action")),
                    actorRef =
                        PrincipalRef(
                            PrincipalType.valueOf(row.getString("actor_type")),
                            row.getObject("actor_id", UUID::class.java),
                        ),
                    reasonCode = row.getString("reason_code"),
                    itemVersion = row.getLong("item_version"),
                    idempotencyKey = row.getObject("idempotency_key", UUID::class.java),
                    createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                )
            }.list()

    private fun mapDefinition(row: ResultSet): ItemDefinition =
        ItemDefinition(
            id = row.getObject("id", UUID::class.java),
            code = row.getString("code"),
            kind = ItemKind.valueOf(row.getString("kind")),
            instanceType = ItemInstanceType.valueOf(row.getString("instance_type")),
            defaultBinding = ItemBinding.valueOf(row.getString("default_binding")),
            effectType = row.getString("effect_type")?.let(EntitlementEffectType::valueOf),
            targetDomain = row.getString("target_domain"),
            policies = mapPolicies(row),
            active = row.getBoolean("active"),
            createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            updatedAt = row.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
        )

    private fun mapInventoryItem(row: ResultSet): InventoryItem {
        val kind = ItemKind.valueOf(row.getString("kind"))
        val effectType = row.getString("effect_type")?.let(EntitlementEffectType::valueOf)
        val targetDomain = row.getString("target_domain")
        val reservationPurpose = row.getString("reservation_purpose")?.let(ReservationPurpose::valueOf)
        val reservationExpiresAt =
            row.getObject("reservation_expires_at", OffsetDateTime::class.java)?.toInstant()
        return InventoryItem(
            itemId = row.getObject("id", UUID::class.java),
            definitionId = row.getObject("definition_id", UUID::class.java),
            instanceType = ItemInstanceType.valueOf(row.getString("instance_type")),
            kind = kind,
            status = ItemStatus.valueOf(row.getString("status")),
            binding = ItemBinding.valueOf(row.getString("binding")),
            version = row.getLong("version"),
            locks =
                ItemLockState(
                    user = row.getBoolean("user_locked"),
                    system = row.getBoolean("system_locked"),
                ),
            reservation = reservationPurpose?.let { ItemReservationView(it, reservationExpiresAt) },
            entitlement =
                if (kind == ItemKind.ENTITLEMENT && effectType != null && targetDomain != null) {
                    EntitlementView(effectType, targetDomain)
                } else {
                    null
                },
            policies = mapPolicies(row),
            acquiredAt = row.getObject("acquired_at", OffsetDateTime::class.java).toInstant(),
            consumedAt = row.getObject("consumed_at", OffsetDateTime::class.java)?.toInstant(),
        )
    }

    private fun mapPolicies(row: ResultSet): ItemActionPolicies =
        ItemActionPolicies(
            tradable = row.getBoolean("tradable"),
            exchangeable = row.getBoolean("exchangeable"),
            giftable = row.getBoolean("giftable"),
            sellable = row.getBoolean("sellable"),
            auctionable = row.getBoolean("auctionable"),
            discardable = row.getBoolean("discardable"),
            usable = row.getBoolean("usable"),
            transformable = row.getBoolean("transformable"),
        )

    private companion object {
        val DEFINITION_SELECT =
            """
            SELECT id, code, kind, instance_type, default_binding, effect_type, target_domain,
                   tradable, exchangeable, giftable, sellable, auctionable, discardable, usable, transformable,
                   active, created_at, updated_at
            FROM item_definition
            """.trimIndent()

        val INVENTORY_SELECT =
            """
            SELECT i.id, i.definition_id, i.status, i.binding, i.version,
                   i.user_locked, i.system_locked, i.reservation_purpose, i.reservation_expires_at,
                   i.acquired_at, i.consumed_at,
                   d.kind, d.instance_type, d.effect_type, d.target_domain,
                   d.tradable, d.exchangeable, d.giftable, d.sellable, d.auctionable,
                   d.discardable, d.usable, d.transformable
            FROM inventory_item i
            JOIN item_definition d ON d.id = i.definition_id
            """.trimIndent()
    }
}
