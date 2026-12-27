package com.github.teamjegl.asset

import com.github.teamjegl.asset.adapter.isConnectionFailure
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Hikari reports a closed pool and a closed connection as a plain SQLException without SQLState, so the
 * classifier has to match its messages. These tests use the real pool and fail if an upgrade rewords them.
 */
class DatabaseFailureTest {
    private val connection = mock(Connection::class.java)

    private fun pool(): HikariDataSource {
        val driver = mock(DataSource::class.java)
        `when`(driver.connection).thenReturn(connection)
        `when`(connection.isValid(anyInt())).thenReturn(true)
        `when`(connection.autoCommit).thenReturn(true)
        return HikariDataSource(
            HikariConfig().apply {
                dataSource = driver
                maximumPoolSize = 1
            },
        )
    }

    @Test
    fun `real Hikari wording for a closed pool is a connection failure`() {
        val pool = pool().apply { close() }
        val failure =
            assertThrows(CannotCreateTransactionException::class.java) {
                TransactionTemplate(JdbcTransactionManager(pool)).executeWithoutResult { }
            }
        assertNull((failure.cause as SQLException).sqlState)
        assertTrue(failure.isConnectionFailure(), failure.cause?.message)
    }

    @Test
    fun `real Hikari wording for a rollback after a lost commit is a connection failure`() {
        doThrow(SQLException("private", "08006")).`when`(connection).commit()
        pool().use { pool ->
            val failure =
                assertThrows(TransactionSystemException::class.java) {
                    TransactionTemplate(JdbcTransactionManager(pool)).executeWithoutResult { }
                }
            val masking = failure.cause as SQLException
            assertEquals(SQLException::class.java, masking.javaClass)
            assertNull(masking.sqlState)
            assertTrue(failure.isConnectionFailure(), masking.message)
        }
    }
}
