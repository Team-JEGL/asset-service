package com.github.teamjegl.asset

import com.github.teamjegl.asset.adapter.JdbcIdempotencyStore
import com.github.teamjegl.asset.application.IdempotencyScope
import com.github.teamjegl.asset.application.IdempotencyStore
import com.github.teamjegl.asset.application.StoredIdempotencyResult
import com.github.teamjegl.asset.application.WalletLedgerService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.MAX_SAFE_INTEGER
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.WalletErrorCodes
import com.github.teamjegl.asset.domain.WalletLedgerEntryType
import com.github.teamjegl.asset.domain.WalletMutationCommand
import com.github.teamjegl.asset.domain.WalletMutationOutcome
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.sha256Hex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(
    properties = [
        "asset.wallet.internal-api.enabled=true",
        "asset.wallet.real-currency-transfer.enabled=true",
    ],
)
class WalletLedgerConcurrencyTest {
    @Autowired
    private lateinit var service: WalletLedgerService

    @Autowired
    private lateinit var idempotencyStore: IdempotencyStore

    @Autowired
    private lateinit var db: JdbcClient

    @Autowired
    private lateinit var txTemplate: TransactionTemplate

    @TestConfiguration(proxyBeanMethods = false)
    class FailureConfig {
        @Bean
        @Primary
        fun failingStore(delegate: JdbcIdempotencyStore): IdempotencyStore =
            object : IdempotencyStore by delegate {
                override fun save(
                    scope: IdempotencyScope,
                    result: StoredIdempotencyResult,
                ) {
                    delegate.save(scope, result)
                    // Force a real primary key violation after all four writes.
                    if (scope.callerId == "client:duplicate-save") delegate.save(scope, result)
                }
            }
    }

    @Test
    fun `failed idempotency save rolls back balance ledger audit and snapshot`() {
        seedCurrency()
        val cmd = command("duplicate-save", newId(), "tmp-test", 10L)
        assertThrows(DuplicateKeyException::class.java) { service.issue(cmd) }
        assertTrue(service.listBalances(cmd.ownerId).isEmpty())
        assertTrue(service.listLedgerEntries(cmd.ownerId, cmd.currencyId).isEmpty())
        assertEquals(0L, countAudits(cmd.ownerId, cmd.currencyId))
        assertEquals(0L, countSnapshots(cmd))
    }

    @Test
    fun `concurrent first issues create one balance and retain every credit`() {
        seedCurrency()
        val cmd = command(ownerId = newId(), currencyId = "tmp-test", amount = 10L)
        val results = raceIssues { cmd.copy(idempotencyKey = newId()) }
        assertTrue(results.all { it is WalletMutationOutcome.Committed && !it.replayed })
        assertEquals(results.size * cmd.amount, service.listBalances(cmd.ownerId).single().available)
        assertEquals(results.size, service.listLedgerEntries(cmd.ownerId, cmd.currencyId).size)
        assertEquals(results.size.toLong(), countAudits(cmd.ownerId, cmd.currencyId))
        assertTrue(service.verifyBalanceInvariant(cmd.ownerId, cmd.currencyId).consistent)
    }

    @Test
    fun `concurrent identical issues commit once and replay the same snapshot`() {
        seedCurrency()
        val cmd = command(ownerId = newId(), currencyId = "tmp-test", amount = 10L)
        val results = raceIssues { cmd }
        val first = results.filterIsInstance<WalletMutationOutcome.Committed>().single { !it.replayed }
        val replay = first.copy(replayed = true)
        assertTrue(results.all { it === first || it == WalletMutationOutcome.InProgress || it == replay })
        assertEquals(replay, service.issue(cmd))
        assertEquals(cmd.amount, service.listBalances(cmd.ownerId).single().available)
        assertEquals(first.entry, service.listLedgerEntries(cmd.ownerId, cmd.currencyId).single())
        assertEquals(1L, countAudits(cmd.ownerId, cmd.currencyId))
        assertEquals(1L, countSnapshots(cmd))
    }

    @Test
    fun `caller ids preserve short clients and isolate long clients sharing a key`() {
        seedCurrency()
        val cmd = command(ownerId = newId(), currencyId = "tmp-test", amount = 1L)
        val clients = (248..255).map { "a".repeat(it) } + ("a".repeat(254) + "b")
        for (client in clients) {
            val request = cmd.copy(clientId = client)
            val first = service.issue(request) as WalletMutationOutcome.Committed
            assertFalse(first.replayed)
            val expected = if (client.length == 248) "client:$client" else "client-sha256:${sha256Hex(client)}"
            assertEquals(expected, first.entry.callerId)
            assertEquals(client, service.findAuditByEntryId(first.entry.id)?.clientId)
            assertEquals(first.copy(replayed = true), service.issue(request))
        }
        assertEquals(clients.size.toLong(), countSnapshots(cmd))
        assertThrows(AssetFailure::class.java) { cmd.copy(clientId = "a".repeat(256)) }
    }

    private fun raceIssues(command: () -> WalletMutationCommand): List<WalletMutationOutcome> {
        val participants = 8
        val barrier = CyclicBarrier(participants)
        val pool = Executors.newFixedThreadPool(participants)
        try {
            val futures =
                List(participants) {
                    pool.submit(
                        Callable {
                            val request = command()
                            barrier.await(10, TimeUnit.SECONDS)
                            service.issue(request)
                        },
                    )
                }
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun countSnapshots(cmd: WalletMutationCommand): Long =
        db
            .sql("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key = :key")
            .param("key", cmd.idempotencyKey)
            .query(Long::class.javaObjectType)
            .single()

    @Test
    fun `unknown and inactive currency rejections replay without writes`() {
        val tmpId = "tmp-inactive"
        seedCurrency(tmpId, false)
        val ownerId = newId()
        val unknownKey = newId()
        val unknownCmd =
            command(ownerId = ownerId, currencyId = "tmp-unknown-99", amount = 10L, idempotencyKey = unknownKey)
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.CURRENCY_NOT_ACTIVE, replayed = false),
            service.issue(unknownCmd),
        )
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.CURRENCY_NOT_ACTIVE, replayed = true),
            service.issue(unknownCmd),
        )

        val inactiveCmd = command(ownerId = ownerId, currencyId = tmpId, amount = 50L)
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.CURRENCY_NOT_ACTIVE, replayed = false),
            service.issue(inactiveCmd),
        )
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.CURRENCY_NOT_ACTIVE, replayed = true),
            service.issue(inactiveCmd),
        )
        assertTrue(service.listLedgerEntries(ownerId, tmpId).isEmpty())
    }

    @Test
    fun `same-user concurrent mixed issues and debits preserve balance and audit invariants`() {
        seedCurrency()
        val ownerId = newId()
        val initialAmount = 5_000L
        val seed = service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = initialAmount))
        assertTrue(seed is WalletMutationOutcome.Committed)

        val threadCount = 16
        val issueDelta = 120L
        val debitDelta = 45L
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures =
                (0 until threadCount).map { idx ->
                    pool.submit(
                        Callable {
                            startGate.await(10, TimeUnit.SECONDS)
                            if (idx % 2 == 0) {
                                service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = issueDelta))
                            } else {
                                service.debit(command(ownerId = ownerId, currencyId = "tmp-test", amount = debitDelta))
                            }
                        },
                    )
                }
            startGate.countDown()
            val outcomes = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertTrue(outcomes.all { it is WalletMutationOutcome.Committed && !it.replayed })
        } finally {
            pool.shutdownNow()
        }

        val expectedBalance = initialAmount + 8 * issueDelta - 8 * debitDelta
        val balances = service.listBalances(ownerId, "tmp-test")
        assertEquals(1, balances.size)
        assertEquals(expectedBalance, balances.single().available)

        val reconciliation = service.verifyBalanceInvariant(ownerId, "tmp-test")
        assertTrue(reconciliation.consistent)
        assertEquals(expectedBalance, reconciliation.balanceAvailable)
        assertEquals(expectedBalance, reconciliation.ledgerAvailableSum)

        val entries = service.listLedgerEntries(ownerId, "tmp-test", limit = 50)
        assertEquals(1 + threadCount, entries.size)
        entries.forEach { entry ->
            val audit = service.findAuditByEntryId(entry.id)
            assertNotNull(audit)
            assertEquals(entry.createdAt, audit!!.time)
            assertEquals(entry.availableAfter, audit.afterAvailable)
            assertEquals(entry.availableDelta, audit.afterAvailable - audit.beforeAvailable)
            assertEquals(0L, entry.reservedDelta)
            assertEquals(audit.beforeReserved, audit.afterReserved)
            assertEquals(entry.reasonCode, audit.reasonCode)
            assertEquals(entry.causeRef, audit.causeRef)
            assertEquals(entry.idempotencyKey, audit.idempotencyKey)
        }
        assertEquals(entries.size.toLong(), countAudits(ownerId, "tmp-test"))
    }

    @Test
    fun `concurrent debits prevent negative balance and enforce DB check constraint`() {
        seedCurrency()
        val ownerId = newId()
        assertTrue(
            service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = 100L))
                is WalletMutationOutcome.Committed,
        )

        val threads = 10
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val outcomes =
            try {
                val futures =
                    (0 until threads).map {
                        pool.submit(
                            Callable {
                                startGate.await(10, TimeUnit.SECONDS)
                                service.debit(command(ownerId = ownerId, currencyId = "tmp-test", amount = 30L))
                            },
                        )
                    }
                startGate.countDown()
                futures.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        val committedCount = outcomes.count { it is WalletMutationOutcome.Committed && !it.replayed }
        val insufficientCount =
            outcomes.count {
                it is WalletMutationOutcome.Rejected &&
                    it.code == WalletErrorCodes.INSUFFICIENT_BALANCE &&
                    !it.replayed
            }
        assertEquals(3, committedCount)
        assertEquals(7, insufficientCount)

        val finalBalance = service.listBalances(ownerId, "tmp-test").single()
        assertEquals(10L, finalBalance.available)
        assertEquals(0L, finalBalance.reserved)
        assertTrue(service.verifyBalanceInvariant(ownerId, "tmp-test").consistent)
        assertEquals(4, service.listLedgerEntries(ownerId, "tmp-test", limit = 50).size)
        assertEquals(4L, countAudits(ownerId, "tmp-test"))

        assertThrows(DataIntegrityViolationException::class.java) {
            db
                .sql("UPDATE wallet_balance SET available = -1 WHERE owner_type = 'USER' AND owner_id = :ownerId")
                .param("ownerId", ownerId)
                .update()
        }
    }

    @Test
    fun `reserved balance is never spendable by debit`() {
        seedCurrency()
        val reservedUserId = newId()
        assertTrue(
            service.issue(command(ownerId = reservedUserId, currencyId = "tmp-test", amount = 20L))
                is WalletMutationOutcome.Committed,
        )
        db
            .sql("UPDATE wallet_balance SET reserved = 100 WHERE owner_type = 'USER' AND owner_id = :ownerId")
            .param("ownerId", reservedUserId)
            .update()

        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.INSUFFICIENT_BALANCE, replayed = false),
            service.debit(command(ownerId = reservedUserId, currencyId = "tmp-test", amount = 30L)),
        )
        val afterPartialDebit =
            service.debit(command(ownerId = reservedUserId, currencyId = "tmp-test", amount = 15L))
                as WalletMutationOutcome.Committed
        assertEquals(5L, afterPartialDebit.balance.available)
        assertEquals(100L, afterPartialDebit.balance.reserved)
    }

    @Test
    fun `idempotency replays exact snapshot, detects mismatch, rejects in-progress, and isolates scopes`() {
        seedCurrency()
        val ownerId = newId()
        val sharedKey = newId()
        val firstCmd =
            command(
                clientId = "svc-a",
                ownerId = ownerId,
                currencyId = "tmp-test",
                amount = 100L,
                idempotencyKey = sharedKey,
            )

        val first = service.issue(firstCmd) as WalletMutationOutcome.Committed
        assertFalse(first.replayed)
        assertTrue(
            service.issue(command(clientId = "svc-a", ownerId = ownerId, currencyId = "tmp-test", amount = 50L))
                is WalletMutationOutcome.Committed,
        )

        val replayed = service.issue(firstCmd) as WalletMutationOutcome.Committed
        assertTrue(replayed.replayed)
        assertEquals(first.entry.id, replayed.entry.id)
        assertEquals(first.entry, replayed.entry)
        assertEquals(first.balance, replayed.balance)
        assertEquals(100L, replayed.balance.available)
        assertEquals(2, service.listLedgerEntries(ownerId, "tmp-test", limit = 50).size)

        val mismatchCmd = firstCmd.copy(amount = 200L)
        assertEquals(WalletMutationOutcome.KeyMismatch, service.issue(mismatchCmd))

        val otherClientCmd = firstCmd.copy(clientId = "svc-b")
        val otherClientOutcome = service.issue(otherClientCmd) as WalletMutationOutcome.Committed
        assertFalse(otherClientOutcome.replayed)

        val sameKeyDebit = service.debit(firstCmd) as WalletMutationOutcome.Committed
        assertFalse(sameKeyDebit.replayed)
        assertEquals(150L, sameKeyDebit.balance.available)

        val failUser = newId()
        val failKey = newId()
        val failDebitCmd =
            command(
                clientId = "svc-a",
                ownerId = failUser,
                currencyId = "tmp-test",
                amount = 40L,
                idempotencyKey = failKey,
            )
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.INSUFFICIENT_BALANCE, replayed = false),
            service.debit(failDebitCmd),
        )
        assertTrue(
            service.issue(command(clientId = "svc-a", ownerId = failUser, currencyId = "tmp-test", amount = 100L))
                is WalletMutationOutcome.Committed,
        )
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.INSUFFICIENT_BALANCE, replayed = true),
            service.debit(failDebitCmd),
        )
        assertEquals(100L, service.listBalances(failUser, "tmp-test").single().available)

        verifyInProgressContention(ownerId)
    }

    @Test
    fun `max safe integer overflow is definitively rejected and replayed without ledger writes`() {
        seedCurrency()
        val ownerId = newId()
        val nearMax = MAX_SAFE_INTEGER - 5L
        val seed = service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = nearMax))
        assertTrue(seed is WalletMutationOutcome.Committed)

        val overflowCmd = command(ownerId = ownerId, currencyId = "tmp-test", amount = 10L)
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.BALANCE_LIMIT_EXCEEDED, replayed = false),
            service.issue(overflowCmd),
        )
        assertEquals(
            WalletMutationOutcome.Rejected(WalletErrorCodes.BALANCE_LIMIT_EXCEEDED, replayed = true),
            service.issue(overflowCmd),
        )

        val exactFit =
            service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = 5L))
                as WalletMutationOutcome.Committed
        assertEquals(MAX_SAFE_INTEGER, exactFit.balance.available)
        assertEquals(2, service.listLedgerEntries(ownerId, "tmp-test", limit = 50).size)
        assertEquals(2L, countAudits(ownerId, "tmp-test"))
        assertTrue(service.verifyBalanceInvariant(ownerId, "tmp-test").consistent)
    }

    @Test
    fun `append-only triggers reject update and delete on wallet ledger and wallet audit tables`() {
        seedCurrency()
        val ownerId = newId()
        val committed =
            service.issue(command(ownerId = ownerId, currencyId = "tmp-test", amount = 75L))
                as WalletMutationOutcome.Committed
        val audit = requireNotNull(service.findAuditByEntryId(committed.entry.id))

        val ledgerUpdateEx =
            assertThrows(DataIntegrityViolationException::class.java) {
                db
                    .sql("UPDATE wallet_ledger_entry SET available_delta = 1 WHERE id = :id")
                    .param("id", committed.entry.id)
                    .update()
            }
        assertTrue(ledgerUpdateEx.message.orEmpty().contains("append-only"))

        val ledgerDeleteEx =
            assertThrows(DataIntegrityViolationException::class.java) {
                db
                    .sql("DELETE FROM wallet_ledger_entry WHERE id = :id")
                    .param("id", committed.entry.id)
                    .update()
            }
        assertTrue(ledgerDeleteEx.message.orEmpty().contains("append-only"))

        val auditUpdateEx =
            assertThrows(DataIntegrityViolationException::class.java) {
                db
                    .sql("UPDATE wallet_audit_record SET amount = 0 WHERE id = :id")
                    .param("id", audit.id)
                    .update()
            }
        assertTrue(auditUpdateEx.message.orEmpty().contains("append-only"))

        val auditDeleteEx =
            assertThrows(DataIntegrityViolationException::class.java) {
                db
                    .sql("DELETE FROM wallet_audit_record WHERE id = :id")
                    .param("id", audit.id)
                    .update()
            }
        assertTrue(auditDeleteEx.message.orEmpty().contains("append-only"))
    }

    @Test
    fun `missing wallet debit and replay leave no balance ledger or audit`() {
        seedCurrency()
        val ownerId = newId()
        val cmd = command(ownerId = ownerId, currencyId = "tmp-test", amount = 1L)
        for (replayed in listOf(false, true)) {
            assertEquals(WalletMutationOutcome.Rejected("ASSET_INSUFFICIENT_BALANCE", replayed), service.debit(cmd))
            assertTrue(service.listBalances(ownerId).isEmpty())
            assertTrue(service.listLedgerEntries(ownerId, cmd.currencyId).isEmpty())
            assertEquals(0L, countAudits(ownerId, cmd.currencyId))
        }
    }

    @Test
    fun `invalid currency amount and reason return upper snake validation code`() {
        val cmd = command(ownerId = newId(), currencyId = "tmp-test", amount = 1L)
        assertEquals("VALIDATION_FAILED", assertThrows(AssetFailure::class.java) { cmd.copy(amount = 0L) }.code)
        val invalidCurrency = assertThrows(AssetFailure::class.java) { cmd.copy(currencyId = "POINT") }
        assertEquals("VALIDATION_FAILED", invalidCurrency.code)
        assertEquals("VALIDATION_FAILED", assertThrows(AssetFailure::class.java) { cmd.copy(reasonCode = "bad") }.code)
    }

    private fun seedCurrency(
        id: String = "tmp-test",
        active: Boolean = true,
    ) {
        db
            .sql(
                """
                INSERT INTO currency_definition (id, display_name, precision, active, created_at, updated_at)
                VALUES (:id, 'Test', 0, :active, now(), now()) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", id)
            .param("active", active)
            .update()
    }

    private fun verifyInProgressContention(ownerId: UUID) {
        val key = newId()
        val cmd =
            command(
                clientId = "svc-lock",
                ownerId = ownerId,
                currencyId = "tmp-test",
                amount = 15L,
                idempotencyKey = key,
            )
        val scope = IdempotencyScope("client:${cmd.clientId}", WalletLedgerEntryType.ISSUE.operation, key)
        val lockedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val holder =
                executor.submit {
                    txTemplate.executeWithoutResult {
                        assertTrue(idempotencyStore.tryLock(scope))
                        lockedLatch.countDown()
                        assertTrue(releaseLatch.await(10, TimeUnit.SECONDS))
                    }
                }
            assertTrue(lockedLatch.await(10, TimeUnit.SECONDS))
            assertEquals(WalletMutationOutcome.InProgress, service.issue(cmd))
            releaseLatch.countDown()
            holder.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        val afterUnlock = service.issue(cmd) as WalletMutationOutcome.Committed
        assertFalse(afterUnlock.replayed)
    }

    private fun countAudits(
        ownerId: UUID,
        currencyId: String,
    ): Long =
        db
            .sql(
                """
                SELECT COUNT(*)
                FROM wallet_audit_record
                WHERE owner_type = 'USER' AND owner_id = :ownerId AND currency_id = :currencyId
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .param("currencyId", currencyId)
            .query(Long::class.javaObjectType)
            .single()

    private fun command(
        clientId: String = "wallet-test-client",
        ownerId: UUID,
        currencyId: String,
        amount: Long,
        reasonCode: String = "E2E_TEST_ISSUE",
        idempotencyKey: UUID = newId(),
    ): WalletMutationCommand =
        WalletMutationCommand(
            clientId = clientId,
            idempotencyKey = idempotencyKey,
            ownerId = ownerId,
            currencyId = currencyId,
            amount = amount,
            reasonCode = reasonCode,
            causeRef = ResourceRef("e2e", "test-case", "wallet-${idempotencyKey.toString().take(8)}"),
            requestId = newId(),
            correlationId = newId(),
        )

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            TestDatabase.register(registry)
        }
    }
}
