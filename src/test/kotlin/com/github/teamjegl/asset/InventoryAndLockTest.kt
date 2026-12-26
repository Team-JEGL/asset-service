package com.github.teamjegl.asset

import com.github.teamjegl.asset.application.ItemStore
import com.github.teamjegl.asset.domain.EntitlementEffectType
import com.github.teamjegl.asset.domain.InventoryItem
import com.github.teamjegl.asset.domain.ItemActionPolicies
import com.github.teamjegl.asset.domain.ItemBinding
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.ItemInstanceType
import com.github.teamjegl.asset.domain.ItemKind
import com.github.teamjegl.asset.domain.ItemLedgerAction
import com.github.teamjegl.asset.domain.ItemLockState
import com.github.teamjegl.asset.domain.ItemReservationView
import com.github.teamjegl.asset.domain.ItemStatus
import com.github.teamjegl.asset.domain.ReservationPurpose
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InventoryAndLockTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var itemStore: ItemStore

    @Autowired
    private lateinit var mapper: ObjectMapper

    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `list default excludes CONSUMED and status filter returns requested status`() {
        val def = saveOpeningTicketDefinition()
        assertTrue(itemStore.listActiveDefinitions().any { it.id == def.id })

        val owner = newId()
        val otherOwner = newId()
        val baseTime = Instant.parse("2026-12-23T09:00:00Z")
        val available = insertItem(owner, def, ItemStatus.AVAILABLE, baseTime)
        val reserved = insertItem(owner, def, ItemStatus.RESERVED, baseTime.plusSeconds(10))
        val consumed = insertItem(owner, def, ItemStatus.CONSUMED, baseTime.plusSeconds(20))
        insertItem(otherOwner, def, ItemStatus.AVAILABLE, baseTime.plusSeconds(30))

        val token = MockIssuer.userToken(owner.toString(), "asset.inventory:read")
        val defaultRes = send("GET", "/api/v1/me/inventory", token)
        assertEquals(200, defaultRes.statusCode())
        val cacheControl = defaultRes.headers().firstValue("Cache-Control").orElse("")
        assertTrue(cacheControl.contains("no-store"))
        assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItemPage", defaultRes.body()))
        assertTrue(defaultRes.body().contains("\"nextCursor\":null"))

        val defaultJson = mapper.readTree(defaultRes.body())
        val defaultItems = defaultJson.get("items")
        val defaultIds = (0 until defaultItems.size()).map { defaultItems.get(it).get("itemId").asString() }
        assertEquals(listOf(reserved.itemId.toString(), available.itemId.toString()), defaultIds)

        val consumedRes = send("GET", "/api/v1/me/inventory?status=CONSUMED", token)
        assertEquals(200, consumedRes.statusCode())
        assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItemPage", consumedRes.body()))
        val consumedItems = mapper.readTree(consumedRes.body()).get("items")
        val consumedIds = (0 until consumedItems.size()).map { consumedItems.get(it).get("itemId").asString() }
        assertEquals(listOf(consumed.itemId.toString()), consumedIds)

        val invalidStatus = send("GET", "/api/v1/me/inventory?status=UNKNOWN", token)
        assertEquals(400, invalidStatus.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(invalidStatus.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(invalidStatus.body()))
    }

    @Test
    fun `cursor pagination orders by acquiredAt DESC id DESC and rejects invalid cursor or limit`() {
        val def = saveOpeningTicketDefinition()
        val owner = newId()
        val t1 = Instant.parse("2026-12-23T08:00:00Z")
        val t2 = Instant.parse("2026-12-23T09:00:00Z")
        val items =
            listOf(
                insertItem(owner, def, ItemStatus.AVAILABLE, t1),
                insertItem(owner, def, ItemStatus.AVAILABLE, t1),
                insertItem(owner, def, ItemStatus.AVAILABLE, t2),
                insertItem(owner, def, ItemStatus.AVAILABLE, t2.plusSeconds(1)),
                insertItem(owner, def, ItemStatus.AVAILABLE, t2.plusSeconds(2)),
            )
        val expectedOrder =
            items
                .sortedWith(compareByDescending<InventoryItem> { it.acquiredAt }.thenByDescending { it.itemId })
                .map { it.itemId.toString() }

        val token = MockIssuer.userToken(owner.toString(), "asset.inventory:read")
        val collected = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val query = if (cursor == null) "?limit=2" else "?limit=2&cursor=$cursor"
            val res = send("GET", "/api/v1/me/inventory$query", token)
            assertEquals(200, res.statusCode())
            assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItemPage", res.body()))
            val tree = mapper.readTree(res.body())
            val pageItems = tree.get("items")
            collected.addAll((0 until pageItems.size()).map { pageItems.get(it).get("itemId").asString() })
            cursor = tree.get("nextCursor").takeUnless { it.isNull }?.asString()
            pages++
        } while (cursor != null)

        assertEquals(3, pages)
        assertEquals(expectedOrder, collected)

        val badCursorPayload = Base64.getUrlEncoder().withoutPadding().encodeToString("not-instant|bad".toByteArray())
        listOf("invalid!!", "", "a".repeat(513), badCursorPayload).forEach { bad ->
            val res = send("GET", "/api/v1/me/inventory?cursor=$bad", token)
            assertEquals(400, res.statusCode())
            assertEquals("PAGINATION_CURSOR_INVALID", mapper.readTree(res.body()).get("code").asString())
            assertEquals(emptyList<String>(), ProblemContract.violations(res.body()))
        }

        listOf("0", "101", "abc").forEach { badLimit ->
            val res = send("GET", "/api/v1/me/inventory?limit=$badLimit", token)
            assertEquals(400, res.statusCode())
            assertEquals("VALIDATION_FAILED", mapper.readTree(res.body()).get("code").asString())
            assertEquals(emptyList<String>(), ProblemContract.violations(res.body()))
        }
    }

    @Test
    fun `get item returns own items including consumed and identical 404 for missing or other user`() {
        val def = saveOpeningTicketDefinition()
        val owner = newId()
        val other = newId()
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val available = insertItem(owner, def, ItemStatus.AVAILABLE, now)
        val reserved = insertItem(owner, def, ItemStatus.RESERVED, now.plusSeconds(1))
        val consumed = insertItem(owner, def, ItemStatus.CONSUMED, now.plusSeconds(2))
        val othersItem = insertItem(other, def, ItemStatus.AVAILABLE, now.plusSeconds(3))

        val token = MockIssuer.userToken(owner.toString(), "asset.inventory:read")
        listOf(available, reserved, consumed).forEach { item ->
            val res = send("GET", "/api/v1/me/inventory/${item.itemId}", token)
            assertEquals(200, res.statusCode())
            val itemCacheControl = res.headers().firstValue("Cache-Control").orElse("")
            assertTrue(itemCacheControl.contains("no-store"))
            assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItem", res.body()))
            assertEquals(item.itemId.toString(), mapper.readTree(res.body()).get("itemId").asString())
        }

        val otherRes = send("GET", "/api/v1/me/inventory/${othersItem.itemId}", token)
        val missingRes = send("GET", "/api/v1/me/inventory/${newId()}", token)
        assertEquals(404, otherRes.statusCode())
        assertEquals(404, missingRes.statusCode())
        assertEquals("RESOURCE_NOT_FOUND", mapper.readTree(otherRes.body()).get("code").asString())
        assertEquals("RESOURCE_NOT_FOUND", mapper.readTree(missingRes.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(otherRes.body()))

        val badIdRes = send("GET", "/api/v1/me/inventory/not-a-uuid", token)
        assertEquals(400, badIdRes.statusCode())
        assertEquals("VALIDATION_FAILED", mapper.readTree(badIdRes.body()).get("code").asString())
    }

    @Test
    fun `lock and unlock enforce idempotency, preserve system lock, and reject consumed lock`() {
        val def = saveOpeningTicketDefinition()
        val owner = newId()
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val available = insertItem(owner, def, ItemStatus.AVAILABLE, now)
        val reserved = insertItem(owner, def, ItemStatus.RESERVED, now.plusSeconds(1))
        val consumed = insertItem(owner, def, ItemStatus.CONSUMED, now.plusSeconds(2))
        val token = MockIssuer.userToken(owner.toString(), "asset.inventory:write")

        val locked = send("POST", "/api/v1/me/inventory/${available.itemId}/lock", token)
        assertEquals(200, locked.statusCode())
        assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItem", locked.body()))
        val lockedTree = mapper.readTree(locked.body())
        assertEquals(2L, lockedTree.get("version").asLong())
        assertTrue(lockedTree.get("locks").get("user").asBoolean())

        val relocked = send("POST", "/api/v1/me/inventory/${available.itemId}/lock", token)
        assertEquals(200, relocked.statusCode())
        assertEquals(2L, mapper.readTree(relocked.body()).get("version").asLong())
        assertEquals(1, itemStore.listLedgerEntriesByItem(available.itemId).size)

        val unlocked = send("DELETE", "/api/v1/me/inventory/${available.itemId}/lock", token)
        assertEquals(200, unlocked.statusCode())
        val unlockedTree = mapper.readTree(unlocked.body())
        assertEquals(3L, unlockedTree.get("version").asLong())
        assertFalse(unlockedTree.get("locks").get("user").asBoolean())
        assertEquals(
            listOf(ItemLedgerAction.USER_LOCK, ItemLedgerAction.USER_UNLOCK),
            itemStore.listLedgerEntriesByItem(available.itemId).map { it.action },
        )

        val resLocked = send("POST", "/api/v1/me/inventory/${reserved.itemId}/lock", token)
        assertEquals(200, resLocked.statusCode())
        val resLockedTree = mapper.readTree(resLocked.body())
        assertTrue(resLockedTree.get("locks").get("user").asBoolean())
        assertTrue(resLockedTree.get("locks").get("system").asBoolean())
        assertEquals("COMMUNITY_SPACE_OPENING", resLockedTree.get("reservation").get("purpose").asString())

        val resUnlocked = send("DELETE", "/api/v1/me/inventory/${reserved.itemId}/lock", token)
        assertEquals(200, resUnlocked.statusCode())
        assertEquals(emptyList<String>(), OpenApiContract.violations("InventoryItem", resUnlocked.body()))
        val resUnlockedTree = mapper.readTree(resUnlocked.body())
        assertFalse(resUnlockedTree.get("locks").get("user").asBoolean())
        assertTrue(resUnlockedTree.get("locks").get("system").asBoolean())
        assertEquals("COMMUNITY_SPACE_OPENING", resUnlockedTree.get("reservation").get("purpose").asString())
        assertTrue(resUnlockedTree.get("policies").get("usable").asBoolean())

        val consumedLock = send("POST", "/api/v1/me/inventory/${consumed.itemId}/lock", token)
        assertEquals(409, consumedLock.statusCode())
        assertEquals("ASSET_ITEM_NOT_LOCKABLE", mapper.readTree(consumedLock.body()).get("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(consumedLock.body()))

        val consumedUnlock = send("DELETE", "/api/v1/me/inventory/${consumed.itemId}/lock", token)
        assertEquals(200, consumedUnlock.statusCode())
        assertEquals(1L, mapper.readTree(consumedUnlock.body()).get("version").asLong())
        assertEquals(0, itemStore.listLedgerEntriesByItem(consumed.itemId).size)
    }

    @Test
    fun `concurrent same user lock and unlock serializes cleanly with consistent version and ledger`() {
        val def = saveOpeningTicketDefinition()
        val owner = newId()
        val item = insertItem(owner, def, ItemStatus.AVAILABLE, Instant.now().truncatedTo(ChronoUnit.MILLIS))
        val token = MockIssuer.userToken(owner.toString(), "asset.inventory:write asset.inventory:read")

        val workers = 12
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val futures =
                (0 until workers).map { idx ->
                    pool.submit<Int> {
                        ready.countDown()
                        start.await(10, TimeUnit.SECONDS)
                        val method = if (idx % 2 == 0) "POST" else "DELETE"
                        send(method, "/api/v1/me/inventory/${item.itemId}/lock", token).statusCode()
                    }
                }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            val statuses = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertTrue(statuses.all { it == 200 })
        } finally {
            pool.shutdownNow()
        }

        val current = itemStore.findByOwnerAndId(owner, item.itemId)
        assertNotNull(current)
        val ledger = itemStore.listLedgerEntriesByItem(item.itemId)
        assertTrue(ledger.isNotEmpty())
        assertEquals(1L + ledger.size, requireNotNull(current).version)
        assertEquals((2L..current.version).toList(), ledger.map { it.itemVersion })
        val expectedLocked = ledger.last().action == ItemLedgerAction.USER_LOCK
        assertEquals(expectedLocked, current.locks.user)
        assertNull(current.reservation)
    }

    @Test
    fun `lock and unlock return 404 for unowned or missing items and out-of-range cursor returns 400`() {
        val owner = newId()
        val other = newId()
        val def = saveOpeningTicketDefinition()
        val item = insertItem(owner, def, ItemStatus.AVAILABLE, Instant.parse("2026-12-23T10:00:00Z"))
        val otherWriteToken = MockIssuer.userToken(other.toString(), "asset.inventory:write")
        val ownerReadToken = MockIssuer.userToken(owner.toString(), "asset.inventory:read")

        val lockOther = send("POST", "/api/v1/me/inventory/${item.itemId}/lock", otherWriteToken)
        val unlockOther = send("DELETE", "/api/v1/me/inventory/${item.itemId}/lock", otherWriteToken)
        val lockMissing = send("POST", "/api/v1/me/inventory/${newId()}/lock", otherWriteToken)
        val unlockMissing = send("DELETE", "/api/v1/me/inventory/${newId()}/lock", otherWriteToken)
        assertEquals(404, lockOther.statusCode())
        assertEquals(404, unlockOther.statusCode())
        assertEquals(404, lockMissing.statusCode())
        assertEquals(404, unlockMissing.statusCode())

        val outOfRangeCursor =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString("+999999-01-01T00:00:00Z|${item.itemId}".toByteArray(Charsets.UTF_8))
        val badCursorRes = send("GET", "/api/v1/me/inventory?cursor=$outOfRangeCursor", ownerReadToken)
        assertEquals(400, badCursorRes.statusCode())
        assertEquals("PAGINATION_CURSOR_INVALID", mapper.readTree(badCursorRes.body()).get("code").asString())
    }

    private fun saveOpeningTicketDefinition(): ItemDefinition {
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val id = newId()
        return itemStore.saveDefinition(
            ItemDefinition(
                id = id,
                code = "space-ticket-$id",
                kind = ItemKind.ENTITLEMENT,
                instanceType = ItemInstanceType.INSTANCE,
                defaultBinding = ItemBinding.USER_BOUND,
                effectType = EntitlementEffectType.CONSUMABLE,
                targetDomain = "community.space-opening",
                policies = ItemActionPolicies(usable = true),
                active = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    private fun insertItem(
        ownerId: UUID,
        def: ItemDefinition,
        status: ItemStatus,
        acquiredAt: Instant,
    ): InventoryItem {
        val item =
            InventoryItem(
                itemId = newId(),
                definitionId = def.id,
                instanceType = def.instanceType,
                kind = def.kind,
                status = status,
                binding = def.defaultBinding,
                version = 1L,
                locks = ItemLockState(user = false, system = status == ItemStatus.RESERVED),
                reservation =
                    if (status == ItemStatus.RESERVED) {
                        ItemReservationView(ReservationPurpose.COMMUNITY_SPACE_OPENING, null)
                    } else {
                        null
                    },
                entitlement = def.toEntitlementView(),
                policies = def.policies,
                acquiredAt = acquiredAt,
                consumedAt = if (status == ItemStatus.CONSUMED) acquiredAt.plusSeconds(5) else null,
            )
        itemStore.insertInventoryItem(ownerId, item, acquiredAt)
        return item
    }

    private fun send(
        method: String,
        path: String,
        token: String,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer $token")
        when (method) {
            "GET" -> builder.GET()
            "POST" -> builder.POST(HttpRequest.BodyPublishers.noBody())
            "DELETE" -> builder.DELETE()
            else -> error("Unsupported method: $method")
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun register(registry: DynamicPropertyRegistry) {
            TestDatabase.register(registry)
        }
    }
}
