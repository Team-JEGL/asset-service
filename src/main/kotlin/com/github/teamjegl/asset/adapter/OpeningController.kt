package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.OpeningAction
import com.github.teamjegl.asset.application.OpeningCaller
import com.github.teamjegl.asset.application.OpeningCommand
import com.github.teamjegl.asset.application.OpeningService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.parseUuidV7
import com.github.teamjegl.asset.domain.valid
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.NestedRuntimeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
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

// No production resolver until client, scope and SYSTEM principal mappings are approved.
// AssetSecurity also denies these paths. A resolver must authenticate and authorize each action.
fun interface OpeningAccess {
    fun authorize(
        request: HttpServletRequest,
        action: OpeningAction,
    ): OpeningCaller
}

@RestController
class OpeningController(
    private val service: OpeningService,
    private val access: List<OpeningAccess>,
    mapper: ObjectMapper,
) {
    private val reader =
        mapper
            .readerFor(JsonNode::class.java)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    @PostMapping("/api/v1/opening-reservations", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun reserve(request: HttpServletRequest): ResponseEntity<String> {
        val caller = caller(request, OpeningAction.RESERVE)
        val body = body(request)
        valid(body.propertyNames().toSet() == setOf("openingId", "entitlementItemRef", "holderRef"))
        val holder = body.path("holderRef")
        valid(holder.propertyNames().toSet() == setOf("type", "id") && holder.string("type") == "USER")
        val item = body.path("entitlementItemRef")
        valid(item.propertyNames().toSet() == setOf("namespace", "type", "id"))
        valid(item.string("namespace") == "asset" && item.string("type") == "item-instance")
        return execute(
            OpeningCommand(
                caller,
                OpeningAction.RESERVE,
                key(request, body.string("openingId")),
                parseUuidV7(holder.string("id")),
                parseUuidV7(item.string("id")),
            ),
        )
    }

    @PostMapping("/api/v1/opening-reservations/{id}/confirm")
    fun confirm(
        request: HttpServletRequest,
        @PathVariable id: String,
    ) = submit(request, id, OpeningAction.CONFIRM)

    @PostMapping("/api/v1/opening-reservations/{id}/release")
    fun release(
        request: HttpServletRequest,
        @PathVariable id: String,
    ) = submit(request, id, OpeningAction.RELEASE)

    @PostMapping("/api/v1/openings/{id}/reservation/release")
    fun releaseByOpening(
        request: HttpServletRequest,
        @PathVariable id: String,
    ) = submit(request, id, OpeningAction.RELEASE_BY_OPENING)

    @PostMapping("/api/v1/openings/{id}/reservation/fence")
    fun fence(
        request: HttpServletRequest,
        @PathVariable id: String,
    ) = submit(request, id, OpeningAction.FENCE)

    @PostMapping("/api/v1/opening-reservations/{id}/compensate", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun compensate(
        request: HttpServletRequest,
        @PathVariable id: String,
    ): ResponseEntity<String> {
        val caller = caller(request, OpeningAction.COMPENSATE)
        val body = body(request)
        valid(body.propertyNames().toSet() == setOf("reason"))
        return execute(
            OpeningCommand(caller, OpeningAction.COMPENSATE, key(request, id), reason = body.string("reason")),
        )
    }

    private fun submit(
        request: HttpServletRequest,
        id: String,
        action: OpeningAction,
    ) = execute(OpeningCommand(caller(request, action), action, key(request, id)))

    private fun caller(
        request: HttpServletRequest,
        action: OpeningAction,
    ) = access.singleOrNull()?.authorize(request, action) ?: throw AssetFailure("AUTH_FORBIDDEN")

    private fun key(
        request: HttpServletRequest,
        id: String,
    ) = parseUuidV7(id).also { valid(request.getHeaders("Idempotency-Key").toList().singleOrNull() == id) }

    private fun execute(command: OpeningCommand): ResponseEntity<String> {
        val result = invoke(command)
        result.error?.let { throw AssetFailure(it) }
        return ResponseEntity.status(result.status).contentType(MediaType.APPLICATION_JSON).body(result.body)
    }

    private fun invoke(command: OpeningCommand) =
        try {
            service.execute(command)
        } catch (failure: NestedRuntimeException) {
            if (!failure.isConnectionFailure()) throw failure
            throw AssetFailure("DEPENDENCY_UNAVAILABLE")
        }

    private fun body(request: HttpServletRequest): JsonNode =
        try {
            reader.readTree(request.inputStream) ?: throw AssetFailure("VALIDATION_FAILED")
        } catch (_: JacksonException) {
            throw AssetFailure("VALIDATION_FAILED")
        } catch (_: IOException) {
            throw AssetFailure("VALIDATION_FAILED")
        }

    private fun JsonNode.string(name: String): String {
        val value = path(name)
        valid(value.isString)
        return value.asString()
    }
}

private val shutdownStates = setOf("57P01", "57P02", "57P03")

private fun NestedRuntimeException.isConnectionFailure(): Boolean {
    // Spring retains the application failure separately if the rollback also failed.
    val original = (this as? TransactionSystemException)?.applicationException ?: this
    return generateSequence<Throwable>(original) { it.cause }.any { failure ->
        when (failure) {
            is SQLTransientConnectionException, is SQLNonTransientConnectionException -> true
            is SQLException -> failure.sqlState?.startsWith("08") == true || failure.sqlState in shutdownStates
            is TransactionSystemException -> failure.closedConnectionOnRollback()
            is CannotCreateTransactionException, is CannotGetJdbcConnectionException -> failure.closedPool()
            else -> false
        }
    }
}

// A failed commit can be masked by Hikari's rollback on a closed proxy, with no SQLState.
// Do not treat an arbitrary state-less transaction or SQL failure as a disconnection.
private fun TransactionSystemException.closedConnectionOnRollback(): Boolean {
    val sql = cause as? SQLException ?: return false
    return sql.sqlState == null && sql.message == "Connection is closed"
}

private fun Throwable.closedPool(): Boolean {
    val sql = cause as? SQLException ?: return false
    val message = sql.message.orEmpty()
    return sql.sqlState == null && (
        message == "pool closed" ||
            (message.startsWith("HikariDataSource ") && message.endsWith(" has been closed."))
    )
}
