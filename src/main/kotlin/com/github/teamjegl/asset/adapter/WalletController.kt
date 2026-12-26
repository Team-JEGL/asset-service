package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.AssetProperties
import com.github.teamjegl.asset.AssetProperties.WalletPermission
import com.github.teamjegl.asset.application.WalletLedgerService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.ResourceRef
import com.github.teamjegl.asset.domain.WalletMutationCommand
import com.github.teamjegl.asset.domain.WalletMutationOutcome
import com.github.teamjegl.asset.domain.isUuid7
import com.github.teamjegl.asset.domain.isValidCurrencyId
import com.github.teamjegl.asset.domain.newId
import com.github.teamjegl.asset.domain.parseUuidV7
import com.github.teamjegl.asset.domain.valid
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.NestedRuntimeException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLTransientConnectionException
import java.util.UUID

private val postgresShutdownStates = setOf("57P01", "57P02", "57P03")

@RestController
class WalletController(
    properties: AssetProperties,
    private val ledger: WalletLedgerService,
    mapper: ObjectMapper,
) {
    private val wallet = properties.wallet
    private val reader =
        mapper
            .readerFor(JsonNode::class.java)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    @PostMapping("/api/v1/internal/wallets/issuances", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun issue(
        @AuthenticationPrincipal jwt: Jwt,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any>> {
        val command = parseCommand(jwt, request)
        if (command.permission() !in wallet.issuancePermissions) throw AssetFailure("ASSET_ISSUANCE_NOT_PERMITTED")
        return response(mutate { ledger.issue(command) }, "ISSUED", "issuanceId")
    }

    @PostMapping("/api/v1/internal/wallets/debits", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun debit(
        @AuthenticationPrincipal jwt: Jwt,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any>> {
        val command = parseCommand(jwt, request)
        if (command.permission() !in wallet.debitPermissions) throw AssetFailure("ASSET_DEBIT_NOT_PERMITTED")
        return response(mutate { ledger.debit(command) }, "DEBITED", "debitId")
    }

    private fun mutate(operation: () -> WalletMutationOutcome): WalletMutationOutcome =
        try {
            operation()
        } catch (failure: NestedRuntimeException) {
            val unavailable =
                generateSequence<Throwable>(failure) { it.cause }.any {
                    val cause = it.cause
                    it is CannotGetJdbcConnectionException ||
                        (it is CannotCreateTransactionException && it.cause is SQLException) ||
                        (it is TransactionSystemException && cause is SQLException && cause.sqlState == null) ||
                        it is SQLTransientConnectionException ||
                        it is SQLNonTransientConnectionException ||
                        (it is SQLException && it.sqlState in postgresShutdownStates) ||
                        (it is SQLException && it.sqlState?.startsWith("08") == true)
                }
            if (!unavailable) throw failure
            throw AssetFailure("DEPENDENCY_UNAVAILABLE")
        }

    @GetMapping("/api/v1/internal/users/{userId}/wallet/balances")
    fun balances(
        @PathVariable userId: String,
        request: HttpServletRequest,
    ): ResponseEntity<*> {
        requireEnabled()
        val filters = request.getParameterValues("currencyId")
        valid(filters == null || filters.size == 1)
        val currency = filters?.single()
        valid(currency == null || publicCurrency(currency))
        val items = ledger.listBalances(parseUuidV7(userId), currency).filter { publicCurrency(it.currencyId) }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf("items" to items))
    }

    private fun publicCurrency(id: String) = id.startsWith("tmp-") && isValidCurrencyId(id)

    private fun requireEnabled() {
        if (!wallet.internalApi.enabled) throw AssetFailure("ASSET_FEATURE_DISABLED")
    }

    private fun WalletMutationCommand.permission() = WalletPermission(clientId, currencyId, reasonCode)

    private fun response(
        outcome: WalletMutationOutcome,
        result: String,
        idField: String,
    ): ResponseEntity<Map<String, Any>> {
        val errorCode =
            when (outcome) {
                is WalletMutationOutcome.Rejected -> outcome.code
                WalletMutationOutcome.KeyMismatch -> "IDEMPOTENCY_KEY_MISMATCH"
                WalletMutationOutcome.InProgress -> "IDEMPOTENCY_REQUEST_IN_PROGRESS"
                WalletMutationOutcome.FeatureDisabled -> "ASSET_FEATURE_DISABLED"
                is WalletMutationOutcome.Committed -> null
            }
        if (errorCode != null) throw AssetFailure(errorCode)
        val committed = outcome as WalletMutationOutcome.Committed
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(
            mapOf(
                "result" to result,
                idField to committed.entry.idempotencyKey,
                "entryId" to committed.entry.id,
                "balance" to committed.balance,
            ),
        )
    }

    private fun parseCommand(
        jwt: Jwt,
        request: HttpServletRequest,
    ): WalletMutationCommand {
        requireEnabled()
        val key = parseUuidV7(request.getHeaders("Idempotency-Key").toList().singleOrNull())
        val root = readBody(request)
        valid(root.propertyNames().toSet() == setOf("ownerRef", "amount", "currencyId", "reasonCode", "causeRef"))
        val owner = root.path("ownerRef")
        valid(owner.propertyNames().toSet() == setOf("type", "id") && owner.string("type") == "USER")
        val cause = root.path("causeRef")
        valid(cause.propertyNames().toSet() == setOf("namespace", "type", "id"))
        val currency = root.string("currencyId")
        valid(publicCurrency(currency))
        val amount = root.path("amount")
        valid(amount.isIntegralNumber && amount.canConvertToLong() && amount.longValue() > 0)
        return WalletMutationCommand(
            clientId = requireNotNull(jwt.subject),
            idempotencyKey = key,
            ownerId = parseUuidV7(owner.string("id")),
            currencyId = currency,
            amount = amount.longValue(),
            reasonCode = root.string("reasonCode"),
            causeRef = ResourceRef(cause.string("namespace"), cause.string("type"), cause.string("id")),
            requestId = request.traceHeader("X-Request-Id"),
            correlationId = request.traceHeader("X-Correlation-Id"),
        )
    }

    private fun readBody(request: HttpServletRequest): JsonNode =
        try {
            reader.readTree(request.inputStream) ?: throw AssetFailure("VALIDATION_FAILED")
        } catch (_: JacksonException) {
            throw AssetFailure("VALIDATION_FAILED")
        } catch (_: IOException) {
            throw AssetFailure("VALIDATION_FAILED")
        }

    private fun JsonNode.string(name: String): String {
        val value = path(name)
        valid(value.isString && '\u0000' !in value.asString())
        return value.asString()
    }

    private fun HttpServletRequest.traceHeader(name: String) =
        getHeader(name)?.takeIf(::isUuid7)?.let(UUID::fromString) ?: newId()
}
