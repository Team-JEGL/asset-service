package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.OpeningAction
import com.github.teamjegl.asset.application.OpeningCommand
import com.github.teamjegl.asset.application.OpeningRow
import com.github.teamjegl.asset.application.OpeningStore
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.newId
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

@Repository
class JdbcOpeningStore(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) : OpeningStore {
    override fun lock(command: OpeningCommand): OpeningRow {
        val create = command.action in setOf(OpeningAction.RESERVE, OpeningAction.FENCE)
        if (create) {
            db.update(
                "INSERT INTO asset_opening(opening_id,caller_id) VALUES (?,?) ON CONFLICT DO NOTHING",
                command.key,
                command.caller.clientId,
            )
        }
        val byOpening = create || command.action == OpeningAction.RELEASE_BY_OPENING
        val column = if (byOpening) "opening_id" else "reservation_id"
        val row =
            db
                .query(
                    "SELECT * FROM asset_opening WHERE $column = ? FOR UPDATE",
                    { rs, _ ->
                        if (rs.getString("caller_id") != command.caller.clientId) throw AssetFailure("AUTH_FORBIDDEN")
                        OpeningRow(
                            rs.getObject("opening_id", UUID::class.java),
                            rs.getObject("reservation_id", UUID::class.java),
                            rs.getString("status"),
                            rs.getString("early_compensation_hash"),
                        )
                    },
                    command.key,
                ).singleOrNull()
        return row ?: if (byOpening) OpeningRow(command.key, null, null) else throw AssetFailure("RESOURCE_NOT_FOUND")
    }

    override fun fence(id: UUID) {
        check(db.update("UPDATE asset_opening SET fenced=true WHERE opening_id=? AND reservation_id IS NULL", id) == 1)
    }

    override fun reserve(command: OpeningCommand): UUID? = eligibleVersion(command)?.let { reserveItem(command, it) }

    private fun reserveItem(
        command: OpeningCommand,
        version: Long,
    ): UUID? {
        val reservation = newId()
        val count =
            db.update(
                """
                UPDATE asset_opening SET reservation_id=?, item_id=?,holder_id=?,reserved_version=?,status='RESERVED'
                WHERE opening_id=? AND NOT fenced AND reservation_id IS NULL
                """.trimIndent(),
                reservation,
                command.item,
                command.holder,
                version + 1,
                command.key,
            )
        if (count == 0) return null
        check(
            db.update(
                """
                UPDATE inventory_item SET opening_lock=?,status='RESERVED',system_locked=true,
                    reservation_purpose='COMMUNITY_SPACE_OPENING',version=version+1,updated_at=clock_timestamp()
                WHERE id=? AND version=?
                """.trimIndent(),
                reservation,
                command.item,
                version,
            ) == 1,
        )
        record(command, command.key, reservation, "RESERVED", "RESERVE")
        return reservation
    }

    private fun eligibleVersion(command: OpeningCommand): Long? =
        db
            .query(
                """
                SELECT i.version FROM inventory_item i JOIN item_definition d ON d.id=i.definition_id
                WHERE i.id=? AND i.owner_id=? AND i.status='AVAILABLE' AND NOT i.system_locked
                  AND i.opening_lock IS NULL AND $ELIGIBLE
                FOR UPDATE OF i FOR SHARE OF d
                """.trimIndent(),
                { rs, _ -> rs.getLong(1) },
                command.item,
                command.holder,
            ).singleOrNull()

    override fun transition(
        command: OpeningCommand,
        row: OpeningRow,
        confirm: Boolean,
    ): Boolean {
        val reservation = requireNotNull(row.reservation)
        val policy = if (confirm) "AND i.version=r.reserved_version AND i.owner_id=r.holder_id AND $ELIGIBLE" else ""
        val item =
            db
                .query(
                    """
                    SELECT i.id FROM asset_opening r JOIN inventory_item i ON i.id=r.item_id
                    JOIN item_definition d ON d.id=i.definition_id
                    WHERE r.reservation_id=? AND r.status='RESERVED' AND i.opening_lock=r.reservation_id
                      AND i.status='RESERVED' AND i.system_locked AND i.reservation_purpose='COMMUNITY_SPACE_OPENING'
                      $policy
                    FOR UPDATE OF i FOR SHARE OF d
                    """.trimIndent(),
                    { rs, _ -> rs.getObject(1, UUID::class.java) },
                    reservation,
                ).singleOrNull() ?: return false
        val status = if (confirm) "CONFIRMED" else "RELEASED"
        check(
            db.update(
                """
                UPDATE inventory_item SET opening_lock=NULL,status=?,system_locked=false,
                    reservation_purpose=NULL,reservation_expires_at=NULL,version=version+1,
                    consumed_at=CASE WHEN ? THEN clock_timestamp() END,updated_at=clock_timestamp()
                WHERE id=? AND opening_lock=?
                """.trimIndent(),
                if (confirm) "CONSUMED" else "AVAILABLE",
                confirm,
                item,
                reservation,
            ) == 1,
        )
        check(db.update("UPDATE asset_opening SET status=? WHERE reservation_id=?", status, reservation) == 1)
        record(command, row.id, reservation, status, if (confirm) "CONFIRM" else "RELEASE")
        return true
    }

    override fun bindEarlyCompensation(
        reservation: UUID,
        hash: String,
    ) {
        check(
            db.update(
                """
                UPDATE asset_opening SET early_compensation_hash=?
                WHERE reservation_id=? AND status='RESERVED' AND early_compensation_hash IS NULL
                """.trimIndent(),
                hash,
                reservation,
            ) == 1,
        )
    }

    override fun pending(
        reservation: UUID,
        hash: String,
    ) {
        db.update(
            """
            INSERT INTO opening_pending_approval(approval_id,reservation_id,request_hash)
            VALUES (?,?,?) ON CONFLICT (reservation_id) DO NOTHING
            """.trimIndent(),
            newId(),
            reservation,
            hash,
        )
        val original =
            db.queryForObject(
                "SELECT request_hash FROM opening_pending_approval WHERE reservation_id=?",
                String::class.java,
                reservation,
            )
        if (original != hash) throw AssetFailure("IDEMPOTENCY_KEY_MISMATCH")
    }

    private fun record(
        command: OpeningCommand,
        opening: UUID,
        reservation: UUID,
        status: String,
        action: String,
    ) {
        val ledger = newId()
        check(
            db.update(
                """
                INSERT INTO item_ledger_entry(id,item_id,owner_type,owner_id,definition_id,action,
                    actor_type,actor_id,item_version,idempotency_key,created_at)
                SELECT ?,i.id,i.owner_type,i.owner_id,i.definition_id,?,'SYSTEM',?,i.version,?,i.updated_at
                FROM inventory_item i JOIN asset_opening r ON i.id=r.item_id WHERE r.reservation_id=?
                """.trimIndent(),
                ledger,
                action,
                command.caller.systemId,
                command.key,
                reservation,
            ) == 1,
        )
        db.update(
            "INSERT INTO opening_transition(ledger_id,reservation_id,client_id,status) VALUES (?,?,?,?)",
            ledger,
            reservation,
            command.caller.clientId,
            status,
        )
        val event = newId()
        val time = clock.instant().truncatedTo(ChronoUnit.MILLIS).toString()
        val payload =
            mapper
                .createObjectNode()
                .put("id", event.toString())
                .put("specversion", "1.0")
                .put("time", time)
                .put("source", "/asset-service")
                .put("type", "asset.reservation.changed.v1")
                .put("subject", "reservation/$reservation")
                .put("partitionkey", reservation.toString())
                .put("datacontenttype", "application/json")
                .put("dataschema", "urn:team-jegl:contracts:asset-service:event:asset.reservation.changed.v1")
        val data = payload.putObject("data")
        data
            .put("openingId", opening.toString())
            .put("reservationId", reservation.toString())
            .put("reservationStatus", status)
        if (status == "RESERVED") data.putNull("previousStatus") else data.put("previousStatus", "RESERVED")
        db.update(
            """
            INSERT INTO outbox_event(id,topic,partition_key,payload,created_at)
            VALUES (?,'asset.transaction.events',?,?,clock_timestamp())
            """.trimIndent(),
            event,
            reservation.toString(),
            mapper.writeValueAsString(payload),
        )
    }

    private companion object {
        const val ELIGIBLE = """d.active AND d.usable AND d.target_domain='community.space-opening'
            AND d.effect_type='CONSUMABLE' AND i.binding IN ('NONE','USER_BOUND')
            AND NOT i.user_locked AND i.reservation_expires_at IS NULL"""
    }
}
