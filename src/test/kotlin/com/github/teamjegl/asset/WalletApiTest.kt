package com.github.teamjegl.asset

import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.doThrow
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import javax.sql.DataSource

abstract class WalletHttpFixture {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    protected lateinit var mapper: ObjectMapper

    @Autowired
    protected lateinit var db: JdbcClient

    private val http = HttpClient.newHttpClient()
    protected val owner = newId()
    protected val issue = "/wallets/issuances"
    protected val debit = "/wallets/debits"
    protected val balances = "/users/$owner/wallet/balances"
    protected val issuer = MockIssuer.serviceToken("test-service", "asset.wallet:issue")
    protected val spender = MockIssuer.serviceToken("test-service", "asset.wallet:debit")
    protected val reader = MockIssuer.serviceToken("test-service", "asset.wallet:read")
    protected val body =
        """{"ownerRef":{"type":"USER","id":"$owner"},"currencyId":"tmp-http","amount":10,
        "reasonCode":"TEST_ISSUE","causeRef":{"namespace":"test","type":"order","id":"abc"}}"""
    protected val debitBody = body.replace("TEST_ISSUE", "TEST_DEBIT")

    protected fun call(
        path: String,
        token: String?,
        payload: String? = null,
        key: String? = newId().toString(),
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/internal$path"))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (payload != null) {
            if (key != null) builder.header("Idempotency-Key", key)
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload))
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    protected fun problem(
        response: HttpResponse<String>,
        status: Int,
        code: String,
    ) {
        assertEquals(status, response.statusCode(), response.body())
        assertEquals(code, mapper.readTree(response.body()).path("code").asString())
        assertEquals(emptyList<String>(), ProblemContract.violations(response.body()))
    }

    protected fun counts() =
        listOf("wallet_balance", "wallet_ledger_entry", "wallet_audit_record", "idempotency_record").map {
            db.sql("SELECT count(*) FROM $it").query(Long::class.javaObjectType).single()
        }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun register(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WalletApiDefaultsTest : WalletHttpFixture() {
    @Test
    fun `service identity and exact scope precede the disabled flag`() {
        val before = counts()
        val user = MockIssuer.userToken(owner.toString(), "asset.wallet:issue asset.wallet:read asset.wallet:debit")
        problem(call(issue, null, body), 401, "AUTH_UNAUTHENTICATED")
        problem(call(issue, user, body), 403, "AUTH_FORBIDDEN")
        problem(call(debit, user, body), 403, "AUTH_FORBIDDEN")
        problem(call(balances, user), 403, "AUTH_FORBIDDEN")
        for (claim in listOf("sid", "amr", "roles", "auth_time", "sub")) {
            val mixed = MockIssuer.serviceToken("test-service", "asset.wallet:read", mapOf(claim to "other"))
            problem(call(balances, mixed), 403, "AUTH_FORBIDDEN")
        }
        problem(call(issue, spender, body), 403, "AUTH_INSUFFICIENT_SCOPE")
        problem(call(debit, reader, body), 403, "AUTH_INSUFFICIENT_SCOPE")
        problem(call(balances, issuer), 403, "AUTH_INSUFFICIENT_SCOPE")
        problem(call(issue, issuer, "{}", null), 409, "ASSET_FEATURE_DISABLED")
        problem(call(debit, spender, debitBody), 409, "ASSET_FEATURE_DISABLED")
        problem(call(balances, reader), 409, "ASSET_FEATURE_DISABLED")
        assertEquals(before, counts())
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
        "asset.wallet.debit-permissions[0].client-id=test-service",
        "asset.wallet.debit-permissions[0].currency-id=tmp-http",
        "asset.wallet.debit-permissions[0].reason-code=TEST_DEBIT",
    ],
)
class WalletApiTest : WalletHttpFixture() {
    @MockitoSpyBean
    private lateinit var dataSource: DataSource

    @Test
    fun `postgres shutdown states are retryable but cancellation is not`() {
        for (state in listOf("57P01", "57P02", "57P03", "57014")) {
            val failure = DataAccessResourceFailureException("statement failed", SQLException("private-host", state))
            doThrow(failure).`when`(dataSource).connection
            val response = call(issue, issuer, body)
            if (state == "57014") {
                problem(response, 500, "INTERNAL_ERROR")
                assertTrue(response.headers().allValues("Retry-After").isEmpty())
            } else {
                problem(response, 503, "DEPENDENCY_UNAVAILABLE")
                assertEquals(listOf("1"), response.headers().allValues("Retry-After"))
            }
        }
    }

    @Test
    fun `closed pool without SQL state is unavailable`() {
        doThrow(SQLException("pool closed")).`when`(dataSource).connection
        val response = call(issue, issuer, body)
        problem(response, 503, "DEPENDENCY_UNAVAILABLE")
        assertEquals(listOf("1"), response.headers().allValues("Retry-After"))
    }

    @Test
    fun `connection failure returns a safe retry delay only for mutations`() {
        doThrow(SQLTransientConnectionException("private-db-host")).`when`(dataSource).connection
        for (response in listOf(call(issue, issuer, body), call(debit, spender, debitBody))) {
            problem(response, 503, "DEPENDENCY_UNAVAILABLE")
            assertEquals(listOf("1"), response.headers().allValues("Retry-After"))
            assertTrue("private-db-host" !in response.body())
        }
        val read = call(balances, reader)
        problem(read, 500, "INTERNAL_ERROR")
        assertTrue(read.headers().allValues("Retry-After").isEmpty())
    }

    @Test
    fun `unrelated transaction setup failure remains internal`() {
        doThrow(IllegalStateException("private-config")).`when`(dataSource).connection
        val response = call(issue, issuer, body)
        problem(response, 500, "INTERNAL_ERROR")
        assertTrue(response.headers().allValues("Retry-After").isEmpty())
        assertTrue("private-config" !in response.body())
    }

    @Test
    fun `only exact client currency reason and operation tuples are permitted`() {
        val before = counts()
        val other = MockIssuer.serviceToken("other", "asset.wallet:issue")
        problem(call(issue, other, body), 403, "ASSET_ISSUANCE_NOT_PERMITTED")
        problem(call(issue, issuer, body.replace("tmp-http", "tmp-other")), 403, "ASSET_ISSUANCE_NOT_PERMITTED")
        problem(call(issue, issuer, debitBody), 403, "ASSET_ISSUANCE_NOT_PERMITTED")
        problem(call(debit, spender, body), 403, "ASSET_DEBIT_NOT_PERMITTED")
        assertEquals(before, counts())
    }

    @Test
    fun `invalid inputs cannot reach the ledger`() {
        val before = counts()
        val amounts = listOf("0", "-1", "1.1", "9007199254740992", "18446744073709551617", "\"1\"", "null")
        val malformed =
            listOf(
                body.replace("tmp-http", "POINT"),
                body.replace("USER", "GROUP"),
                body.replace(owner.toString(), "bad"),
                body.replace("TEST_ISSUE", "free text"),
                body.replace("\"abc\"", "123"),
                body.replace("\"abc\"", "\"abc\",\"extra\":1"),
                body.replace("\"amount\":10", "\"amount\":1,\"amount\":10"),
                "$body {}",
                "{",
            )
        for (payload in malformed + amounts.map { body.replace(":10,", ":$it,") }) {
            problem(call(issue, issuer, payload), 400, "VALIDATION_FAILED")
        }
        problem(call(issue, issuer, body, null), 400, "VALIDATION_FAILED")
        problem(call(debit, spender, debitBody, "invalid"), 400, "VALIDATION_FAILED")
        problem(call("$balances?currencyId=POINT", reader), 400, "VALIDATION_FAILED")
        problem(call(balances.replace(owner.toString(), "bad"), reader), 400, "VALIDATION_FAILED")
        assertEquals(before, counts())
    }

    private fun seedCurrency() {
        db
            .sql(
                """
                INSERT INTO currency_definition (id, display_name, precision, active, created_at, updated_at)
                VALUES ('tmp-http', 'HTTP', 0, true, now(), now()) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).update()
    }

    @Test
    fun `session loss during statement and commit rolls back and allows safe retry`() {
        seedCurrency()
        db
            .sql(
                """
                CREATE FUNCTION stop_wallet_test_session() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_terminate_backend(pg_backend_pid());
                    RETURN NEW;
                END;
                $$
                """.trimIndent(),
            ).update()
        try {
            for (timing in listOf("IMMEDIATE", "DEFERRED")) {
                checkInterruptedMutation(timing, issue, issuer, body)
                checkInterruptedMutation(timing, debit, spender, debitBody)
            }
        } finally {
            db.sql("DROP FUNCTION stop_wallet_test_session()").update()
        }
    }

    private fun checkInterruptedMutation(
        timing: String,
        path: String,
        token: String,
        payload: String,
    ) {
        val key = newId().toString()
        val before = counts()
        db
            .sql(
                """
                CREATE CONSTRAINT TRIGGER interrupt_test_wallet AFTER INSERT ON wallet_ledger_entry
                DEFERRABLE INITIALLY $timing FOR EACH ROW WHEN (NEW.idempotency_key = '$key'::uuid)
                EXECUTE FUNCTION stop_wallet_test_session()
                """.trimIndent(),
            ).update()
        val failure =
            try {
                call(path, token, payload, key)
            } finally {
                db.sql("DROP TRIGGER interrupt_test_wallet ON wallet_ledger_entry").update()
            }
        problem(failure, 503, "DEPENDENCY_UNAVAILABLE")
        assertEquals(listOf("1"), failure.headers().allValues("Retry-After"))
        assertEquals(before, counts())
        val retry = call(path, token, payload, key)
        assertEquals(201, retry.statusCode(), retry.body())
        assertEquals(retry.body(), call(path, token, payload, key).body())
    }

    @ParameterizedTest
    @CsvSource(
        "57014,IMMEDIATE",
        "57014,DEFERRED",
        "23505,IMMEDIATE",
        "23505,DEFERRED",
        "40P01,IMMEDIATE",
        "40P01,DEFERRED",
    )
    fun `real PostgreSQL cancellation constraint and deadlock errors stay internal`(
        state: String,
        timing: String,
    ) {
        seedCurrency()
        val key = newId().toString()
        val before = counts()
        db
            .sql(
                """
                CREATE FUNCTION fail_wallet_test() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'private' USING ERRCODE = '$state';
                END;
                $$
                """.trimIndent(),
            ).update()
        val response =
            try {
                db
                    .sql(
                        """
                        CREATE CONSTRAINT TRIGGER fail_test_wallet AFTER INSERT ON wallet_ledger_entry
                        DEFERRABLE INITIALLY $timing FOR EACH ROW WHEN (NEW.idempotency_key = '$key'::uuid)
                        EXECUTE FUNCTION fail_wallet_test()
                        """.trimIndent(),
                    ).update()
                call(issue, issuer, body, key)
            } finally {
                db.sql("DROP TRIGGER IF EXISTS fail_test_wallet ON wallet_ledger_entry").update()
                db.sql("DROP FUNCTION fail_wallet_test()").update()
            }
        problem(response, 500, "INTERNAL_ERROR")
        assertTrue(response.headers().allValues("Retry-After").isEmpty())
        assertEquals(before, counts())
    }

    @Test
    fun `committed responses follow OpenAPI and replay the original snapshot`() {
        seedCurrency()
        val key = newId().toString()
        val issued = call(issue, issuer, body, key)
        assertEquals(201, issued.statusCode(), issued.body())
        assertEquals(emptyList<String>(), OpenApiContract.violations("WalletIssued", issued.body()))
        assertEquals(key, mapper.readTree(issued.body()).path("issuanceId").asString())
        val debited = call(debit, spender, debitBody, key)
        assertEquals(201, debited.statusCode(), debited.body())
        assertEquals(emptyList<String>(), OpenApiContract.violations("WalletDebited", debited.body()))
        assertEquals(key, mapper.readTree(debited.body()).path("debitId").asString())
        assertEquals(issued.body(), call(issue, issuer, body, key).body())
        problem(call(issue, issuer, body.replace(":10,", ":1,"), key), 422, "IDEMPOTENCY_KEY_MISMATCH")
        problem(call(debit, spender, debitBody), 409, "ASSET_INSUFFICIENT_BALANCE")
        val listed = call(balances, reader)
        assertEquals(200, listed.statusCode())
        assertEquals(emptyList<String>(), OpenApiContract.violations("WalletBalanceList", listed.body()))
        assertEquals(0L, mapper.readTree(listed.body()).at("/items/0/available").longValue())
        assertTrue(mapper.readTree(call("$balances?currencyId=tmp-other", reader).body()).path("items").isEmpty)
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "asset.wallet.internal-api.enabled=true",
        "asset.wallet.real-currency-transfer.enabled=true",
    ],
)
class WalletApiEmptyPermissionsTest : WalletHttpFixture() {
    @Test
    fun `enabling both flags alone grants no mutation permissions`() {
        val before = counts()
        problem(call(issue, issuer, body), 403, "ASSET_ISSUANCE_NOT_PERMITTED")
        problem(call(debit, spender, debitBody), 403, "ASSET_DEBIT_NOT_PERMITTED")
        val empty = call(balances, reader)
        assertEquals(200, empty.statusCode())
        assertEquals("""{"items":[]}""", empty.body())
        assertEquals(before, counts())
    }
}
