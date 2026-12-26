package com.github.teamjegl.asset

import com.github.teamjegl.asset.application.AdminGrantService
import com.github.teamjegl.asset.application.InventoryService
import com.github.teamjegl.asset.application.ItemStore
import com.github.teamjegl.asset.domain.AdminGrantCommand
import com.github.teamjegl.asset.domain.GrantOutcome
import com.github.teamjegl.asset.domain.GrantReasonCode
import com.github.teamjegl.asset.domain.ItemDefinition
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LedgerInvariantAndConcurrencyTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        private val tx: TransactionTemplate,
        private val grants: AdminGrantService,
        private val inventory: InventoryService,
        private val items: ItemStore,
    ) {
        private val owner = newId()

        @Test
        fun ledgerAndAuditTriggersRejectUpdatesAndDeletes() {
            val command = grantCommand()
            grants.grant(command) as GrantOutcome.Granted
            seedWallet()
            db
                .sql(
                    """
                    INSERT INTO wallet_audit_record (
                        id, entry_id, client_id, action, owner_type, owner_id, currency_id, amount, reason_code,
                        cause_namespace, cause_type, cause_id, idempotency_key, before_available, before_reserved,
                        after_available, after_reserved, request_id, correlation_id, recorded_at
                    )
                    SELECT gen_random_uuid(), id, caller_id, 'WALLET_ISSUE', owner_type, owner_id, currency_id,
                           available_delta, reason_code, cause_namespace, cause_type, cause_id, idempotency_key,
                           0, 0, available_after, reserved_after, gen_random_uuid(), gen_random_uuid(), now()
                    FROM wallet_ledger_entry WHERE owner_id = ?
                    """.trimIndent(),
                ).param(owner)
                .update()

            val targets =
                mapOf(
                    "item_ledger_entry" to "owner_id",
                    "admin_audit_record" to "actor_id",
                    "wallet_ledger_entry" to "owner_id",
                    "wallet_audit_record" to "owner_id",
                )
            for ((table, column) in targets) {
                val id = if (column == "actor_id") command.actorId else owner
                for (sql in listOf("UPDATE $table SET id = id", "DELETE FROM $table")) {
                    val error =
                        assertThrows(DataAccessException::class.java) {
                            db.sql("$sql WHERE $column = ?").param(id).update()
                        }
                    assertTrue(
                        error.mostSpecificCause.message
                            .orEmpty()
                            .contains("$table is append-only"),
                    )
                }
            }
        }

        @Test
        fun balancesAndLedgerSnapshotsRejectOutOfRangeAmounts() {
            seedWallet()
            val overflow = 9_007_199_254_740_992L
            for (invalid in listOf(-1L, overflow)) {
                for (column in listOf("available", "reserved")) {
                    assertThrows(DataIntegrityViolationException::class.java) {
                        db
                            .sql(
                                "UPDATE wallet_balance SET $column = ? WHERE owner_id = ?",
                            ).params(invalid, owner)
                            .update()
                    }
                }
                assertThrows(DataIntegrityViolationException::class.java) { append("ISSUE", 1, invalid) }
                assertThrows(DataIntegrityViolationException::class.java) { append("ISSUE", 1, 100, invalid) }
            }
        }

        @Test
        fun competingDebitsAndVirtualTransferPreserveLedgerSum() {
            seedWallet()
            val results = race(10) { debit() }
            assertEquals(3, results.count { it })
            assertEquals(7, results.count { !it })
            assertReconciled(4)
            append("VIRTUAL_ZERO_TRANSFER", 0, 10)
            assertReconciled(5)
        }

        private fun seedWallet() {
            tx.executeWithoutResult {
                db
                    .sql(
                        """
                        INSERT INTO currency_definition (id, display_name, created_at, updated_at)
                        VALUES ('POINT', 'G', now(), now()) ON CONFLICT DO NOTHING
                        """.trimIndent(),
                    ).update()
                db
                    .sql(
                        """
                        INSERT INTO wallet_balance (owner_type, owner_id, currency_id, available,
                                                    created_at, updated_at)
                        VALUES ('USER', ?, 'POINT', 100, now(), now())
                        """.trimIndent(),
                    ).param(owner)
                    .update()
                append("ISSUE", 100, 100)
            }
        }

        private fun append(
            type: String,
            delta: Long,
            available: Long,
            reserved: Long = 0,
        ) {
            db
                .sql(
                    """
                    INSERT INTO wallet_ledger_entry (
                        id, owner_type, owner_id, currency_id, entry_type, available_delta,
                        available_after, reserved_after,
                        caller_id, idempotency_key, reason_code, cause_namespace, cause_type, cause_id, created_at
                    ) VALUES (?, 'USER', ?, 'POINT', ?, ?, ?, ?, 'test', ?, 'TEST_SETUP', 'asset',
                              'test', 'race', now())
                    """.trimIndent(),
                ).params(newId(), owner, type, delta, available, reserved, newId())
                .update()
        }

        private fun debit(): Boolean =
            tx.execute {
                val amount = 30L
                val before =
                    db
                        .sql("SELECT available FROM wallet_balance WHERE owner_id = ? FOR UPDATE")
                        .param(owner)
                        .query(Long::class.java)
                        .single()
                val changed =
                    db
                        .sql(
                            """
                            UPDATE wallet_balance SET available = available - :amount
                            WHERE owner_id = :owner AND available >= :amount
                            """.trimIndent(),
                        ).param("owner", owner)
                        .param("amount", amount)
                        .update()
                if (changed == 1) append("DEBIT", -amount, before - amount)
                changed == 1
            } == true

        private fun assertReconciled(entries: Int) {
            val matches =
                db
                    .sql(
                        """
                        SELECT available = 10 AND reserved = 0 AND available = sum(available_delta)
                               AND reserved = sum(reserved_delta) AND count(*) = ?
                        FROM wallet_balance JOIN wallet_ledger_entry USING (owner_type, owner_id, currency_id)
                        WHERE owner_id = ? GROUP BY available, reserved
                        """.trimIndent(),
                    ).params(entries, owner)
                    .query(Boolean::class.java)
                    .single()
            assertTrue(matches)
        }

        @Test
        fun concurrentGrantsAndLockCyclesKeepEveryVersion() {
            val command = grantCommand()
            val first = grants.grant(command) as GrantOutcome.Granted
            val id = first.granted.itemId
            val workers = 12
            val issued =
                race(workers) {
                    val grant = grants.grant(command.copy(grantId = newId())) as GrantOutcome.Granted
                    // Keep each pair atomic so every worker makes two real state transitions.
                    tx.executeWithoutResult {
                        assertTrue(inventory.lockMyItem(owner, id).locks.user)
                        assertFalse(inventory.unlockMyItem(owner, id).locks.user)
                    }
                    grant.granted.itemId
                }
            val replay = grants.grant(command) as GrantOutcome.Granted
            assertTrue(replay.replayed)
            assertEquals(id, replay.granted.itemId)
            val expected = (issued + id).toSet()
            assertEquals(workers + 1, expected.size)
            assertEquals(expected, items.listByOwner(owner, null, null, workers + 2).map { it.itemId }.toSet())
            val item = inventory.getMyItem(owner, id)
            assertFalse(item.locks.user)
            assertEquals(1L + 2 * workers, item.version)
            assertEquals((1L..item.version).toList(), items.listLedgerEntriesByItem(id).map { it.itemVersion })
        }

        private fun grantCommand(): AdminGrantCommand {
            val now = Instant.now()
            items.saveDefinition(
                ItemDefinition(
                    definitionId,
                    "test-$definitionId",
                    targetDomain = "community.space-opening",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            return AdminGrantCommand(newId(), newId(), owner, definitionId, GrantReasonCode.E2E_TEST_SETUP)
        }

        private fun <T> race(
            workers: Int,
            action: () -> T,
        ): List<T> {
            val start = CyclicBarrier(workers)
            val pool = Executors.newFixedThreadPool(workers)
            try {
                val futures =
                    List(workers) {
                        pool.submit<T> {
                            start.await(15, TimeUnit.SECONDS)
                            action()
                        }
                    }
                return futures.map { it.get(60, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        }

        companion object {
            private val definitionId = newId()

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("asset.admin-item-grant.enabled") { true }
                registry.add("asset.admin-item-grant.allowed-definition-ids") { definitionId.toString() }
            }
        }
    }
