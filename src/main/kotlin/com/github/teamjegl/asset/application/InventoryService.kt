package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.InventoryItem
import com.github.teamjegl.asset.domain.InventoryItemPage
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.ItemLedgerAction
import com.github.teamjegl.asset.domain.ItemLedgerEntry
import com.github.teamjegl.asset.domain.ItemStatus
import com.github.teamjegl.asset.domain.PrincipalRef
import com.github.teamjegl.asset.domain.PrincipalType
import com.github.teamjegl.asset.domain.isUuid7
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.valid
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

data class InventoryCursor(
    val acquiredAt: Instant,
    val itemId: UUID,
) {
    fun encode(): String =
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString("$acquiredAt|$itemId".toByteArray(Charsets.UTF_8))

    companion object {
        private const val MAX_CURSOR_LENGTH = 512
        private val base64UrlPattern = Regex("^[A-Za-z0-9_-]+$")
        private val minCursorInstant: Instant = Instant.parse("1970-01-01T00:00:00Z")
        private val maxCursorInstant: Instant = Instant.parse("9999-12-31T23:59:59.999999Z")

        fun decode(raw: String): InventoryCursor = parseOrNull(raw) ?: throw AssetFailure("PAGINATION_CURSOR_INVALID")

        private fun parseOrNull(raw: String): InventoryCursor? =
            raw
                .takeIf { it.isNotEmpty() && it.length <= MAX_CURSOR_LENGTH && base64UrlPattern.matches(it) }
                ?.let { runCatching { String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }.getOrNull() }
                ?.split('|')
                ?.takeIf { it.size == 2 && isUuid7(it[1]) }
                ?.let { parts ->
                    runCatching { Instant.parse(parts[0]) }
                        .getOrNull()
                        ?.takeIf { !it.isBefore(minCursorInstant) && !it.isAfter(maxCursorInstant) }
                        ?.let { InventoryCursor(acquiredAt = it, itemId = UUID.fromString(parts[1])) }
                }
    }
}

interface ItemStore {
    fun saveDefinition(definition: ItemDefinition): ItemDefinition

    fun findDefinitionById(id: UUID): ItemDefinition?

    fun listActiveDefinitions(): List<ItemDefinition>

    fun insertInventoryItem(
        ownerId: UUID,
        item: InventoryItem,
        updatedAt: Instant,
    )

    fun findByOwnerAndId(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem?

    fun findByOwnerAndIdForUpdate(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem?

    fun updateUserLock(
        itemId: UUID,
        userLocked: Boolean,
        version: Long,
        updatedAt: Instant,
    )

    fun listByOwner(
        ownerId: UUID,
        status: ItemStatus?,
        cursor: InventoryCursor?,
        limit: Int,
    ): List<InventoryItem>

    fun appendLedgerEntry(entry: ItemLedgerEntry)

    fun listLedgerEntriesByItem(itemId: UUID): List<ItemLedgerEntry>
}

@Service
class InventoryService(
    private val itemStore: ItemStore,
    private val clock: Clock,
) {
    fun listMyInventory(
        ownerId: UUID,
        cursorRaw: String? = null,
        limit: Int? = null,
        status: ItemStatus? = null,
    ): InventoryItemPage {
        requireUuidV7(ownerId)
        val effectiveLimit = limit ?: DEFAULT_LIMIT
        valid(effectiveLimit in 1..MAX_LIMIT)
        val cursor = cursorRaw?.let(InventoryCursor::decode)
        val rows = itemStore.listByOwner(ownerId, status, cursor, effectiveLimit + 1)
        val hasMore = rows.size > effectiveLimit
        val items = if (hasMore) rows.take(effectiveLimit) else rows
        val nextCursor =
            if (hasMore) {
                val last = items.last()
                InventoryCursor(last.acquiredAt, last.itemId).encode()
            } else {
                null
            }
        return InventoryItemPage(items = items, nextCursor = nextCursor)
    }

    fun getMyItem(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem {
        requireUuidV7(ownerId)
        requireUuidV7(itemId)
        return itemStore.findByOwnerAndId(ownerId, itemId)
            ?: throw AssetFailure("RESOURCE_NOT_FOUND")
    }

    @Transactional
    fun lockMyItem(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem {
        requireUuidV7(ownerId)
        requireUuidV7(itemId)
        val item =
            itemStore.findByOwnerAndIdForUpdate(ownerId, itemId)
                ?: throw AssetFailure("RESOURCE_NOT_FOUND")
        if (item.status == ItemStatus.CONSUMED) {
            throw AssetFailure("ASSET_ITEM_NOT_LOCKABLE")
        }
        return if (item.locks.user) {
            item
        } else {
            applyUserLock(ownerId, item, locked = true, action = ItemLedgerAction.USER_LOCK)
        }
    }

    @Transactional
    fun unlockMyItem(
        ownerId: UUID,
        itemId: UUID,
    ): InventoryItem {
        requireUuidV7(ownerId)
        requireUuidV7(itemId)
        val item =
            itemStore.findByOwnerAndIdForUpdate(ownerId, itemId)
                ?: throw AssetFailure("RESOURCE_NOT_FOUND")
        return if (!item.locks.user) {
            item
        } else {
            applyUserLock(ownerId, item, locked = false, action = ItemLedgerAction.USER_UNLOCK)
        }
    }

    private fun applyUserLock(
        ownerId: UUID,
        item: InventoryItem,
        locked: Boolean,
        action: ItemLedgerAction,
    ): InventoryItem {
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
        val newVersion = item.version + 1
        itemStore.updateUserLock(item.itemId, userLocked = locked, version = newVersion, updatedAt = now)
        val ownerRef = PrincipalRef(PrincipalType.USER, ownerId)
        itemStore.appendLedgerEntry(
            ItemLedgerEntry(
                id = newId(),
                itemId = item.itemId,
                ownerRef = ownerRef,
                definitionId = item.definitionId,
                action = action,
                actorRef = ownerRef,
                reasonCode = null,
                itemVersion = newVersion,
                idempotencyKey = null,
                createdAt = now,
            ),
        )
        return item.copy(version = newVersion, locks = item.locks.copy(user = locked))
    }

    private companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 100
    }
}
