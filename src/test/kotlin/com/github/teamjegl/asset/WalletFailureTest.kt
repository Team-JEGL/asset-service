package com.github.teamjegl.asset

import com.github.teamjegl.asset.AssetProperties.WalletPermission
import com.github.teamjegl.asset.adapter.WalletController
import com.github.teamjegl.asset.application.WalletLedgerService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.mockito.Mockito.mock
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import tools.jackson.databind.ObjectMapper
import java.sql.SQLException
import java.sql.SQLTransientConnectionException

class WalletFailureTest {
    private val jwt =
        Jwt
            .withTokenValue("test")
            .header("alg", "none")
            .subject("test-service")
            .build()

    @Test
    fun `only connection failures advertise retries`() {
        assertAll(
            listOf("08006", "57P01", "57P02", "57P03").map { state ->
                { retryable(DataAccessResourceFailureException("private", SQLException("private", state))) }
            },
        )
        retryable(CannotCreateTransactionException("private", SQLTransientConnectionException("private")))
        retryable(CannotGetJdbcConnectionException("private", SQLException("pool closed")))
        retryable(TransactionSystemException("private", SQLException("Connection is closed")))
        val lost = DataAccessResourceFailureException("private", SQLException("private", "57P01"))
        retryable(TransactionSystemException("private", SQLException("other")).apply { initApplicationException(lost) })
    }

    @Test
    fun `cancellation constraints deadlocks and unrelated SQL failures stay internal`() {
        val unrelated =
            listOf("57014", "23505", "40P01", "40001", null).flatMap { state ->
                val sql = SQLException("private", state)
                listOf(
                    CannotCreateTransactionException("begin $state", sql),
                    CannotGetJdbcConnectionException("acquire $state", sql),
                    TransactionSystemException("commit $state", sql),
                )
            }
        val statements =
            listOf(
                QueryTimeoutException("private", SQLException("private", "57014")),
                DuplicateKeyException("private", SQLException("private", "23505")),
                CannotAcquireLockException("private", SQLException("private", "40P01")),
            )
        val masked =
            statements.map { original ->
                TransactionSystemException("rollback", SQLException("Connection is closed"))
                    .apply { initApplicationException(original) }
            }
        assertAll((unrelated + statements + masked).map { failure -> { internal(failure) } })
    }

    private fun retryable(failure: RuntimeException) =
        both(failure) { assertEquals("DEPENDENCY_UNAVAILABLE", (it as? AssetFailure)?.code, failure.toString()) }

    private fun internal(failure: RuntimeException) = both(failure) { assertSame(failure, it, failure.toString()) }

    private fun both(
        failure: RuntimeException,
        check: (Throwable) -> Unit,
    ) {
        val permission = WalletPermission("test-service", "tmp-http", "TEST_REASON")
        val wallet =
            AssetProperties.WalletProperties(
                internalApi = AssetProperties.FeatureFlag(true),
                realCurrencyTransfer = AssetProperties.FeatureFlag(true),
                issuancePermissions = setOf(permission),
                debitPermissions = setOf(permission),
            )
        val ledger = mock(WalletLedgerService::class.java) { throw failure }
        val controller = WalletController(AssetProperties(wallet = wallet), ledger, ObjectMapper())
        check(assertThrows(RuntimeException::class.java) { controller.issue(jwt, request()) })
        check(assertThrows(RuntimeException::class.java) { controller.debit(jwt, request()) })
    }

    private fun request() =
        MockHttpServletRequest().apply {
            addHeader("Idempotency-Key", newId().toString())
            setContent(
                """{"ownerRef":{"type":"USER","id":"${newId()}"},"currencyId":"tmp-http","amount":10,
                "reasonCode":"TEST_REASON","causeRef":{"namespace":"test","type":"order","id":"abc"}}""".toByteArray(),
            )
        }
}
