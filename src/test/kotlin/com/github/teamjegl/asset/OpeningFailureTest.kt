package com.github.teamjegl.asset

import com.github.teamjegl.asset.adapter.OpeningAccess
import com.github.teamjegl.asset.adapter.OpeningController
import com.github.teamjegl.asset.adapter.Problems
import com.github.teamjegl.asset.application.OpeningAction
import com.github.teamjegl.asset.application.OpeningCaller
import com.github.teamjegl.asset.application.OpeningCommand
import com.github.teamjegl.asset.application.OpeningService
import com.github.teamjegl.asset.domain.newId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import tools.jackson.databind.ObjectMapper
import java.sql.SQLException
import java.sql.SQLTransientConnectionException

class OpeningFailureTest {
    private val mapper = ObjectMapper()
    private val service = mock(OpeningService::class.java)
    private val caller = OpeningCaller("test-community", newId())
    private val controller = OpeningController(service, listOf(OpeningAccess { _, _ -> caller }), mapper)
    private val mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(Problems(mapper)).build()

    @Test
    fun `only connection failures advertise retries`() {
        for (state in listOf("08006", "57P01", "57P02", "57P03")) {
            checkResponse(DataAccessResourceFailureException("private", SQLException("private", state)), 503)
        }
        checkResponse(CannotCreateTransactionException("private", SQLTransientConnectionException("private")), 503)
        checkResponse(CannotCreateTransactionException("private", SQLException("pool closed")), 503)
    }

    @Test
    fun `cancellation constraints configuration and unrelated SQL failures stay internal`() {
        for (state in listOf("57014", "23505", "40P01", "40001", null)) {
            val sql = SQLException("private", state)
            checkResponse(CannotCreateTransactionException("private", sql), 500)
            checkResponse(DataAccessResourceFailureException("private", sql), 500)
            checkResponse(TransactionSystemException("private", sql), 500)
        }
        checkResponse(CannotCreateTransactionException("private", IllegalStateException("private")), 500)
        val rollback = TransactionSystemException("private", SQLException("Connection is closed"))
        rollback.initApplicationException(IllegalStateException("private"))
        checkResponse(rollback, 500)
    }

    private fun checkResponse(
        failure: RuntimeException,
        expected: Int,
    ) {
        val id = newId()
        doThrow(failure).`when`(service).execute(OpeningCommand(caller, OpeningAction.CONFIRM, id))
        val response =
            mvc
                .perform(
                    post("/api/v1/opening-reservations/$id/confirm").header("Idempotency-Key", id.toString()),
                ).andReturn()
                .response
        assertEquals(expected, response.status)
        val code = if (expected == 503) "DEPENDENCY_UNAVAILABLE" else "INTERNAL_ERROR"
        assertEquals(code, mapper.readTree(response.contentAsString).path("code").asString())
        assertEquals(if (expected == 503) listOf("1") else emptyList<String>(), response.getHeaders("Retry-After"))
        assertFalse(response.contentAsString.contains("private"))
    }
}
