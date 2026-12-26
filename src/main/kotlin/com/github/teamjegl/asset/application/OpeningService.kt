package com.github.teamjegl.asset.application

import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.requireUuidV7
import com.github.teamjegl.asset.domain.sha256Hex
import com.github.teamjegl.asset.domain.valid
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.util.UUID

enum class OpeningAction { RESERVE, CONFIRM, RELEASE, RELEASE_BY_OPENING, FENCE, COMPENSATE }

data class OpeningCaller(
    val clientId: String,
    val systemId: UUID,
) {
    init {
        valid(clientId.isNotBlank())
        requireUuidV7(systemId)
    }
}

data class OpeningCommand(
    val caller: OpeningCaller,
    val action: OpeningAction,
    val key: UUID,
    val holder: UUID? = null,
    val item: UUID? = null,
    val reason: String? = null,
) {
    init {
        requireUuidV7(key)
        valid((action == OpeningAction.RESERVE) == (holder != null))
        valid((action == OpeningAction.RESERVE) == (item != null))
        valid((action == OpeningAction.COMPENSATE) == (reason != null))
        holder?.let(::requireUuidV7)
        item?.let(::requireUuidV7)
    }
}

data class OpeningRow(
    val id: UUID,
    val reservation: UUID?,
    val status: String?,
    val earlyCompensationHash: String? = null,
)

interface OpeningStore {
    fun lock(command: OpeningCommand): OpeningRow

    fun fence(id: UUID)

    fun reserve(command: OpeningCommand): UUID?

    fun transition(
        command: OpeningCommand,
        row: OpeningRow,
        confirm: Boolean,
    ): Boolean

    fun bindEarlyCompensation(
        reservation: UUID,
        hash: String,
    )

    fun pending(
        reservation: UUID,
        hash: String,
    )
}

data class OpeningReply(
    val status: Int,
    val body: String? = null,
    val error: String? = null,
)

@Service
class OpeningService(
    private val store: OpeningStore,
    private val results: IdempotencyStore,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    @Transactional(rollbackFor = [Exception::class])
    fun execute(command: OpeningCommand): OpeningReply {
        val scope = IdempotencyScope("client:${command.caller.clientId}", "OPENING_${command.action}", command.key)
        val hash = sha256Hex(mapper.writeValueAsString(listOf(command.holder, command.item, command.reason)))
        if (!results.tryLock(scope)) throw AssetFailure("IDEMPOTENCY_REQUEST_IN_PROGRESS")
        results.find(scope)?.let {
            if (it.requestHash != hash) throw AssetFailure("IDEMPOTENCY_KEY_MISMATCH")
            return OpeningReply(it.responseStatus, it.responseBody, it.errorCode)
        }
        val row = store.lock(command)
        val reply = decide(command, row, hash)
        if (isTerminal(command, row, reply)) {
            results.save(scope, StoredIdempotencyResult(hash, reply.status, reply.error, reply.body, clock.instant()))
        }
        return reply
    }

    private fun isTerminal(
        command: OpeningCommand,
        row: OpeningRow,
        reply: OpeningReply,
    ): Boolean =
        when (command.action) {
            OpeningAction.COMPENSATE -> row.status != "RESERVED" && reply.status != PENDING
            OpeningAction.RELEASE_BY_OPENING -> row.reservation != null
            else -> true
        }

    private fun decide(
        command: OpeningCommand,
        row: OpeningRow,
        hash: String,
    ): OpeningReply =
        when (command.action) {
            OpeningAction.RESERVE -> {
                store.reserve(command)?.let { success("RESERVED", it, 201) }
                    ?: rejected("ASSET_RESERVE_REJECTED")
            }

            OpeningAction.FENCE -> {
                fence(row)
            }

            OpeningAction.RELEASE, OpeningAction.RELEASE_BY_OPENING -> {
                release(command, row)
            }

            OpeningAction.CONFIRM -> {
                if (row.status == "RESERVED" && store.transition(command, row, true)) {
                    success("CONFIRMED", command.key)
                } else {
                    rejected("ASSET_CONFIRM_REJECTED")
                }
            }

            OpeningAction.COMPENSATE -> {
                compensate(row, hash)
            }
        }

    private fun compensate(
        row: OpeningRow,
        hash: String,
    ): OpeningReply {
        val id = requireNotNull(row.reservation)
        if (row.earlyCompensationHash != null && row.earlyCompensationHash != hash) {
            throw AssetFailure("IDEMPOTENCY_KEY_MISMATCH")
        }
        if (row.status == "CONFIRMED") {
            store.pending(id, hash)
            return success("APPROVAL_PENDING", id, PENDING)
        }
        if (row.status == "RESERVED" && row.earlyCompensationHash == null) {
            store.bindEarlyCompensation(id, hash)
        }
        return rejected("ASSET_COMPENSATION_PRECONDITION_FAILED")
    }

    private fun release(
        command: OpeningCommand,
        row: OpeningRow,
    ): OpeningReply =
        when (row.status) {
            null -> {
                json(mapOf("result" to "RESERVATION_ABSENT"))
            }

            "CONFIRMED" -> {
                rejected("ASSET_RESERVATION_ALREADY_CONFIRMED")
            }

            else -> {
                if (row.status == "RESERVED" && !store.transition(command, row, false)) {
                    throw AssetFailure("DEPENDENCY_UNAVAILABLE")
                }
                success("RELEASED", requireNotNull(row.reservation))
            }
        }

    private fun fence(row: OpeningRow): OpeningReply =
        if (row.reservation == null) {
            store.fence(row.id)
            json(mapOf("result" to "RESERVATION_FENCED", "openingId" to row.id))
        } else {
            json(
                mapOf(
                    "result" to "EXISTING_RESERVATION",
                    "openingId" to row.id,
                    "reservationId" to row.reservation,
                    "reservationStatus" to row.status,
                ),
            )
        }

    private fun rejected(code: String) = OpeningReply(409, error = code)

    private fun success(
        result: String,
        id: UUID,
        status: Int = 200,
    ) = json(mapOf("result" to result, "reservationId" to id), status)

    private fun json(
        body: Map<String, Any?>,
        status: Int = 200,
    ) = OpeningReply(status, mapper.writeValueAsString(body))

    private companion object {
        const val PENDING = 202
    }
}
