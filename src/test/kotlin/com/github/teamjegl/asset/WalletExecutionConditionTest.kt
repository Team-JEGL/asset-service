package com.github.teamjegl.asset

import com.github.teamjegl.asset.AssetProperties.FeatureFlag
import com.github.teamjegl.asset.AssetProperties.WalletPermission
import com.github.teamjegl.asset.AssetProperties.WalletProperties
import com.github.teamjegl.asset.adapter.WalletController
import com.github.teamjegl.asset.application.IdempotencyStore
import com.github.teamjegl.asset.application.WalletLedgerService
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.WalletLedgerStore
import com.github.teamjegl.asset.domain.WalletMutationCommand
import com.github.teamjegl.asset.domain.WalletMutationOutcome
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpResponse
import java.time.Clock
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val PARTICIPANTS = 8

private fun walletProperties(
    internalApi: Boolean,
    realCurrencyTransfer: Boolean,
) = AssetProperties(
    wallet =
        WalletProperties(
            issuancePermissions = setOf(WalletPermission("test-service", "tmp-http", "TEST_ISSUE")),
            debitPermissions = setOf(WalletPermission("test-service", "tmp-http", "TEST_DEBIT")),
            internalApi = FeatureFlag(internalApi),
            realCurrencyTransfer = FeatureFlag(realCurrencyTransfer),
        ),
)

class WalletLedgerConditionTest {
    @ParameterizedTest
    @CsvSource("false,false", "true,false", "false,true", "true,true")
    fun `ledger commands reach storage only when both flags are on`(
        internalApi: Boolean,
        realCurrencyTransfer: Boolean,
    ) {
        val store = mock(WalletLedgerStore::class.java)
        val idempotency = mock(IdempotencyStore::class.java)
        val properties = walletProperties(internalApi, realCurrencyTransfer)
        val service =
            WalletLedgerService(store, idempotency, Clock.systemUTC(), JsonMapper.builder().build(), properties)
        val command =
            WalletMutationCommand(
                clientId = "test-service",
                idempotencyKey = newId(),
                ownerId = newId(),
                currencyId = "tmp-http",
                amount = 10L,
                reasonCode = "TEST_ISSUE",
                causeRef = ResourceRef("test", "order", "abc"),
                requestId = newId(),
                correlationId = newId(),
            )
        val outcomes = listOf(service.issue(command), service.debit(command))
        if (internalApi && realCurrencyTransfer) {
            // The mocked lock is never granted, so passing the flags surfaces as a request in progress.
            assertEquals(List(2) { WalletMutationOutcome.InProgress }, outcomes)
        } else {
            assertEquals(List(2) { WalletMutationOutcome.FeatureDisabled }, outcomes)
            verifyNoInteractions(idempotency)
        }
        verifyNoInteractions(store)
    }
}

abstract class WalletConditionFixture : WalletHttpFixture() {
    @Autowired
    private lateinit var store: WalletLedgerStore

    @Autowired
    private lateinit var idempotency: IdempotencyStore

    @Autowired
    private lateinit var jsonMapper: JsonMapper

    @Autowired
    private lateinit var transactions: TransactionTemplate

    protected val commands get() = listOf(Triple(issue, issuer, body), Triple(debit, spender, debitBody))

    @BeforeEach
    fun seedCurrency() {
        db
            .sql(
                """
                INSERT INTO currency_definition (id, display_name, precision, active, created_at, updated_at)
                VALUES ('tmp-http', 'HTTP', 0, true, now(), now()) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).update()
    }

    /** Commits an issuance (20) and a debit (10) with every condition met, whatever this context configures. */
    protected fun commitBoth(key: String) {
        val enabled = walletProperties(internalApi = true, realCurrencyTransfer = true)
        val service = WalletLedgerService(store, idempotency, Clock.systemUTC(), jsonMapper, enabled)
        val controller = WalletController(enabled, service, mapper)
        val jwt =
            Jwt
                .withTokenValue("test")
                .header("alg", "none")
                .subject("test-service")
                .build()

        fun request(
            payload: String,
            requestKey: String,
        ) = MockHttpServletRequest().apply {
            addHeader("Idempotency-Key", requestKey)
            setContent(payload.toByteArray())
        }
        transactions.executeWithoutResult {
            controller.issue(jwt, request(body, key))
            controller.issue(jwt, request(body, newId().toString()))
            controller.debit(jwt, request(debitBody, key))
        }
    }

    protected fun race(action: () -> HttpResponse<String>): List<HttpResponse<String>> {
        val barrier = CyclicBarrier(PARTICIPANTS)
        val pool = Executors.newFixedThreadPool(PARTICIPANTS)
        try {
            val futures =
                List(PARTICIPANTS) {
                    pool.submit(
                        Callable {
                            barrier.await(10, TimeUnit.SECONDS)
                            action()
                        },
                    )
                }
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    protected fun assertMutationsDisabled() {
        val key = newId().toString()
        commitBoth(key)
        val before = counts()
        val balance = store.listBalances(owner, null)
        for ((path, token, payload) in commands) {
            val payloads = listOf(payload, payload.replace("tmp-http", "tmp-other"), "{}")
            for (candidate in payloads) problem(call(path, token, candidate), 409, "ASSET_FEATURE_DISABLED")
            // A retry of a committed key follows the same order: flags precede the stored result.
            repeat(2) { problem(call(path, token, payload, key), 409, "ASSET_FEATURE_DISABLED") }
            race { call(path, token, payload, key) }.forEach { problem(it, 409, "ASSET_FEATURE_DISABLED") }
            race { call(path, token, payload) }.forEach { problem(it, 409, "ASSET_FEATURE_DISABLED") }
        }
        assertEquals(before, counts())
        assertEquals(balance, store.listBalances(owner, null))
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.wallet.issuance-permissions[0].client-id=test-service",
        "asset.wallet.issuance-permissions[0].currency-id=tmp-http",
        "asset.wallet.issuance-permissions[0].reason-code=TEST_ISSUE",
        "asset.wallet.debit-permissions[0].client-id=test-service",
        "asset.wallet.debit-permissions[0].currency-id=tmp-http",
        "asset.wallet.debit-permissions[0].reason-code=TEST_DEBIT",
    ],
)
class WalletBothFlagsOffTest : WalletConditionFixture() {
    @Test
    fun `mutations and balance query are disabled`() {
        assertMutationsDisabled()
        problem(call(balances, reader), 409, "ASSET_FEATURE_DISABLED")
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.wallet.internal-api.enabled=true",
        "asset.wallet.issuance-permissions[0].client-id=test-service",
        "asset.wallet.issuance-permissions[0].currency-id=tmp-http",
        "asset.wallet.issuance-permissions[0].reason-code=TEST_ISSUE",
        "asset.wallet.debit-permissions[0].client-id=test-service",
        "asset.wallet.debit-permissions[0].currency-id=tmp-http",
        "asset.wallet.debit-permissions[0].reason-code=TEST_DEBIT",
    ],
)
class WalletInternalApiOnlyTest : WalletConditionFixture() {
    @Test
    fun `mutations are disabled while the balance query stays available`() {
        assertMutationsDisabled()
        val listed = call(balances, reader)
        assertEquals(200, listed.statusCode(), listed.body())
        assertEquals(10L, mapper.readTree(listed.body()).at("/items/0/available").longValue())
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.wallet.real-currency-transfer.enabled=true",
        "asset.wallet.issuance-permissions[0].client-id=test-service",
        "asset.wallet.issuance-permissions[0].currency-id=tmp-http",
        "asset.wallet.issuance-permissions[0].reason-code=TEST_ISSUE",
        "asset.wallet.debit-permissions[0].client-id=test-service",
        "asset.wallet.debit-permissions[0].currency-id=tmp-http",
        "asset.wallet.debit-permissions[0].reason-code=TEST_DEBIT",
    ],
)
class WalletRealCurrencyTransferOnlyTest : WalletConditionFixture() {
    @Test
    fun `mutations and balance query are disabled`() {
        assertMutationsDisabled()
        problem(call(balances, reader), 409, "ASSET_FEATURE_DISABLED")
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.wallet.internal-api.enabled=true",
        "asset.wallet.real-currency-transfer.enabled=true",
        "asset.wallet.issuance-permissions[0].client-id=test-service",
        "asset.wallet.issuance-permissions[0].currency-id=tmp-http",
        "asset.wallet.issuance-permissions[0].reason-code=TEST_ISSUE",
    ],
)
class WalletBothFlagsOnTest : WalletConditionFixture() {
    @Test
    fun `concurrent requests with one key commit once and retries replay the result`() {
        val key = newId().toString()
        val before = counts()
        val (committed, waiting) = race { call(issue, issuer, body, key) }.partition { it.statusCode() == 201 }
        assertTrue(committed.isNotEmpty())
        waiting.forEach { problem(it, 409, "IDEMPOTENCY_REQUEST_IN_PROGRESS") }
        val replay = call(issue, issuer, body, key)
        assertEquals(201, replay.statusCode(), replay.body())
        assertEquals(setOf(replay.body()), committed.map { it.body() }.toSet())
        assertEquals(before.map { it + 1 }, counts())
    }

    @Test
    fun `allowlist precedes the stored result`() {
        val key = newId().toString()
        commitBoth(key)
        val before = counts()
        // Debit permissions are empty in this context, and issuance permits tmp-http only.
        problem(call(debit, spender, debitBody, key), 403, "ASSET_DEBIT_NOT_PERMITTED")
        val other = body.replace("tmp-http", "tmp-other")
        problem(call(issue, issuer, other, key), 403, "ASSET_ISSUANCE_NOT_PERMITTED")
        problem(call(issue, issuer, "{}", key), 400, "VALIDATION_FAILED")
        assertEquals(201, call(issue, issuer, body, key).statusCode())
        assertEquals(before, counts())
    }
}
