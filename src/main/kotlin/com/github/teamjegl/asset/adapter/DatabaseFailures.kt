package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.domain.AssetFailure
import org.springframework.core.NestedRuntimeException
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLTransientConnectionException

/** Reports a lost database connection as a retryable 503. Every other failure is rethrown unchanged. */
internal fun <T> unavailableOnDisconnect(operation: () -> T): T =
    try {
        operation()
    } catch (failure: NestedRuntimeException) {
        if (!failure.isConnectionFailure()) throw failure
        throw AssetFailure("DEPENDENCY_UNAVAILABLE")
    }

private val shutdownStates = setOf("57P01", "57P02", "57P03")

internal fun NestedRuntimeException.isConnectionFailure(): Boolean {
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
// Hikari offers only this wording, no type or SQLState. DatabaseFailureTest guards it against upgrades.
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
