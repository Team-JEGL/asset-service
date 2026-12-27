package com.github.teamjegl.asset

import com.github.teamjegl.asset.adapter.OpeningAccess
import com.github.teamjegl.asset.adapter.OpeningController
import com.github.teamjegl.asset.adapter.Problems
import com.github.teamjegl.asset.adapter.kafka.AssetOutboxRelay
import com.github.teamjegl.asset.application.OpeningAction
import com.github.teamjegl.asset.application.OpeningCaller
import com.github.teamjegl.asset.application.OpeningCommand
import com.github.teamjegl.asset.application.OpeningReply
import com.github.teamjegl.asset.application.OpeningService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.newId
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletResponse
import org.apache.kafka.clients.producer.ProducerRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest
class OpeningTest {
    @Autowired private lateinit var service: OpeningService

    @Autowired private lateinit var db: JdbcTemplate

    @Autowired private lateinit var tx: TransactionTemplate

    @Autowired private lateinit var mapper: ObjectMapper
    private val caller = OpeningCaller("test-community", newId())
    private val holder = newId()
    private val item = newId()
    private val opening = newId()
    private val reserve = OpeningCommand(caller, OpeningAction.RESERVE, opening, holder, item)
    private val fence = OpeningCommand(caller, OpeningAction.FENCE, opening)

    @BeforeEach
    fun seed() {
        val definition = newId()
        db.update(
            """
            INSERT INTO item_definition(id,code,kind,instance_type,default_binding,effect_type,target_domain,
                usable,created_at,updated_at)
            VALUES (?,?,'ENTITLEMENT','INSTANCE','USER_BOUND','CONSUMABLE','community.space-opening',true,now(),now())
            """.trimIndent(),
            definition,
            "test-$definition",
        )
        db.update(
            """
            INSERT INTO inventory_item(id,owner_type,owner_id,definition_id,status,binding,acquired_at,updated_at)
            VALUES (?,'USER',?,?,'AVAILABLE','USER_BOUND',now(),now())
            """.trimIndent(),
            item,
            holder,
            definition,
        )
    }

    @AfterEach
    fun drainFixture() {
        db.update(
            """
            UPDATE outbox_event SET published_at=now() WHERE partition_key IN
            (SELECT reservation_id::text FROM asset_opening WHERE item_id=?)
            """.trimIndent(),
            item,
        )
    }

    @Test
    fun `HTTP replay lost response and pending compensation`() {
        val controller = OpeningController(service, listOf(OpeningAccess { _, _ -> caller }), mapper)
        val mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(Problems(mapper)).build()

        fun send(
            path: String,
            key: UUID,
            status: Int,
            body: String = "",
        ): String {
            val response =
                mvc
                    .perform(
                        post("/api/v1/$path")
                            .header("Idempotency-Key", key.toString())
                            .contentType("application/json")
                            .content(body),
                    ).andReturn()
                    .response
            assertEquals(status, response.status, response.contentAsString)
            return response.contentAsString
        }
        val path = "opening-reservations"
        val body = """{"openingId":"$opening","holderRef":{"type":"USER","id":"$holder"},
            "entitlementItemRef":{"namespace":"asset","type":"item-instance","id":"$item"}}"""
        send(path, newId(), 400, body)
        send(path, opening, 400, body.replaceFirst("{", "{\"purpose\":null,"))
        val first = send(path, opening, 201, body)
        val id = UUID.fromString(mapper.readTree(first).path("reservationId").asString())
        send(path, opening, 422, body.replace(holder.toString(), newId().toString()))
        val early = send("$path/$id/compensate", id, 409, """{"reason":"private"}""")
        assertEquals("ASSET_COMPENSATION_PRECONDITION_FAILED", mapper.readTree(early).path("code").asString())
        assertEquals(0, count("idempotency_record WHERE operation='OPENING_COMPENSATE' AND idempotency_key=?", id))
        assertEquals(0, count("opening_pending_approval WHERE reservation_id=?", id))
        send("$path/$id/compensate", id, 422, """{"reason":"different"}""")
        val confirmed = send("$path/$id/confirm", id, 200)
        assertEquals(confirmed, send("$path/$id/confirm", id, 200))
        assertEquals(first, send(path, opening, 201, body))
        send("$path/$id/release", id, 409)
        send("$path/$id/compensate", id, 422, """{"reason":"different"}""")
        repeat(2) {
            val pending = send("$path/$id/compensate", id, 202, """{"reason":"private"}""")
            assertEquals("APPROVAL_PENDING", mapper.readTree(pending).path("result").asString())
        }
        send("$path/$id/compensate", id, 422, """{"reason":"different"}""")
        assertEquals(1, count("opening_pending_approval WHERE reservation_id=?", id))
        assertEquals(0, count("idempotency_record WHERE operation='OPENING_COMPENSATE' AND idempotency_key=?", id))
        assertEffects(id, listOf("RESERVED", "CONFIRMED"))
    }

    @Test
    fun `absence is not final and both releases preserve the user lock`() {
        val release = OpeningCommand(caller, OpeningAction.RELEASE_BY_OPENING, opening)
        assertTrue(service.execute(release).body!!.contains("RESERVATION_ABSENT"))
        val first = service.execute(reserve)
        val id = reservation(first)
        db.update("UPDATE inventory_item SET user_locked=true,version=version+1 WHERE id=?", item)
        val confirm = OpeningCommand(caller, OpeningAction.CONFIRM, id)
        assertEquals("ASSET_CONFIRM_REJECTED", service.execute(confirm).error)
        val released = service.execute(release)
        assertEquals(released, service.execute(OpeningCommand(caller, OpeningAction.RELEASE, id)))
        assertEquals(released, service.execute(release))
        assertEquals(first, service.execute(reserve))
        assertEquals(
            1,
            count("inventory_item WHERE id=? AND user_locked AND NOT system_locked AND status='AVAILABLE'", item),
        )
        assertEffects(id, listOf("RESERVED", "RELEASED"))
    }

    @Test
    fun `reserve wins while fence waits`() = race(true)

    @Test
    fun `fence wins while reserve waits`() = race(false)

    private fun race(reserveFirst: Boolean) {
        val winner = if (reserveFirst) reserve else fence
        val loser = if (reserveFirst) fence else reserve
        Executors.newSingleThreadExecutor().use { pool ->
            val future =
                tx.execute {
                    service.execute(winner)
                    val waiting = pool.submit<OpeningReply> { service.execute(loser) }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline && !blocked()) Thread.sleep(10)
                    assertTrue(blocked())
                    waiting
                }!!
            val second = future.get(10, TimeUnit.SECONDS)
            assertEquals(second, service.execute(loser))
            if (reserveFirst) {
                val id = reservation(service.execute(reserve))
                assertTrue(second.body!!.contains("EXISTING_RESERVATION"))
                assertEquals(id, reservation(second))
                assertEffects(id, listOf("RESERVED"))
            } else {
                assertEquals("ASSET_RESERVE_REJECTED", second.error)
                assertEquals(0, count("item_ledger_entry WHERE item_id=?", item))
                assertEquals(
                    1,
                    count("asset_opening WHERE opening_id=? AND fenced AND reservation_id IS NULL", opening),
                )
            }
        }
    }

    private fun blocked() =
        db.queryForObject(
            """
            SELECT EXISTS(SELECT FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))
            """.trimIndent(),
            Boolean::class.java,
        ) == true

    @Test
    fun `failure after saving result rolls back item ledger opening outbox and result`() {
        lateinit var id: UUID
        assertThrows(IllegalStateException::class.java) {
            tx.executeWithoutResult {
                id = reservation(service.execute(reserve))
                assertEffects(id, listOf("RESERVED"))
                error("before commit")
            }
        }
        assertEquals(0, count("asset_opening WHERE opening_id=?", opening))
        assertEquals(0, count("idempotency_record WHERE idempotency_key=?", opening))
        assertEquals(1, count("inventory_item WHERE id=? AND status='AVAILABLE' AND version=1", item))
        assertEffects(id, emptyList())
        assertEquals(201, service.execute(reserve).status)
    }

    @Test
    fun `owner rejection persists and missing reservation does not`() {
        val wrong = reserve.copy(holder = newId())
        assertEquals("ASSET_RESERVE_REJECTED", service.execute(wrong).error)
        assertEquals(
            "IDEMPOTENCY_KEY_MISMATCH",
            assertThrows(AssetFailure::class.java) { service.execute(reserve) }.code,
        )
        assertEquals(
            "RESOURCE_NOT_FOUND",
            assertThrows(AssetFailure::class.java) {
                service.execute(OpeningCommand(caller, OpeningAction.CONFIRM, newId()))
            }.code,
        )
    }

    @Test
    fun `uncommitted reserve rejects duplicate and competing opening cannot reuse the item`() {
        Executors.newSingleThreadExecutor().use { pool ->
            tx.executeWithoutResult {
                service.execute(reserve)
                val duplicate =
                    pool.submit<String> {
                        assertThrows(AssetFailure::class.java) { service.execute(reserve) }.code
                    }
                assertEquals("IDEMPOTENCY_REQUEST_IN_PROGRESS", duplicate.get(5, TimeUnit.SECONDS))
            }
        }
        val other = reserve.copy(key = newId())
        val rejected = service.execute(other)
        assertEquals("ASSET_RESERVE_REJECTED", rejected.error)
        service.execute(OpeningCommand(caller, OpeningAction.RELEASE_BY_OPENING, opening))
        assertEquals(rejected, service.execute(other))
        assertEquals(201, service.execute(other.copy(key = newId())).status)
    }

    @Test
    fun `relay restart after lost acknowledgement keeps event identity and key`() {
        val id = reservation(service.execute(reserve))

        @Suppress("UNCHECKED_CAST")
        val kafka = mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
        val records = mutableListOf<ProducerRecord<String, String>>()
        `when`(kafka.send(any<ProducerRecord<String, String>>())).thenAnswer { invocation ->
            records.add(invocation.getArgument(0))
            CompletableFuture.completedFuture(mock(SendResult::class.java))
        }
        repeat(2) { attempt ->
            tx.executeWithoutResult {
                AssetOutboxRelay(JdbcClient.create(db), kafka).publish()
                if (attempt == 0) it.setRollbackOnly()
            }
        }
        assertEquals(2, records.size)
        assertEquals(records.first().value(), records.last().value())
        records.forEach {
            assertEquals("asset.transaction.events", it.topic())
            assertEquals(id.toString(), it.key())
            assertEquals(
                "application/cloudevents+json; charset=UTF-8",
                String(it.headers().lastHeader("content-type").value()),
            )
        }
    }

    @Test
    fun `concurrent early and confirmed compensation retries share one pending case`() {
        val id = reservation(service.execute(reserve))
        val command = OpeningCommand(caller, OpeningAction.COMPENSATE, id, reason = "same")

        fun retryUnderContention(expected: Int) {
            Executors.newFixedThreadPool(3).use { pool ->
                tx.executeWithoutResult {
                    assertEquals(expected, service.execute(command).status)
                    val retries =
                        List(3) {
                            pool.submit<String> {
                                assertThrows(AssetFailure::class.java) { service.execute(command) }.code
                            }
                        }
                    retries.forEach { assertEquals("IDEMPOTENCY_REQUEST_IN_PROGRESS", it.get(5, TimeUnit.SECONDS)) }
                }
            }
            assertEquals(expected, service.execute(command).status)
        }
        retryUnderContention(409)
        assertEquals(0, count("opening_pending_approval WHERE reservation_id=?", id))
        assertEquals(200, service.execute(OpeningCommand(caller, OpeningAction.CONFIRM, id)).status)
        retryUnderContention(202)
        assertEquals(1, count("opening_pending_approval WHERE reservation_id=?", id))
        assertEquals(0, count("idempotency_record WHERE operation='OPENING_COMPENSATE' AND idempotency_key=?", id))
        assertEffects(id, listOf("RESERVED", "CONFIRMED"))
    }

    @Test
    fun `released reservation still stores definitive compensation rejection`() {
        val id = reservation(service.execute(reserve))
        val command = OpeningCommand(caller, OpeningAction.COMPENSATE, id, reason = "same")
        assertEquals(409, service.execute(command).status)
        service.execute(OpeningCommand(caller, OpeningAction.RELEASE, id))
        val rejection = service.execute(command)
        assertEquals("ASSET_COMPENSATION_PRECONDITION_FAILED", rejection.error)
        assertEquals(rejection, service.execute(command))
        assertEquals(1, count("idempotency_record WHERE operation='OPENING_COMPENSATE' AND idempotency_key=?", id))
        assertEquals(0, count("opening_pending_approval WHERE reservation_id=?", id))
        assertEffects(id, listOf("RESERVED", "RELEASED"))
    }

    private fun reservation(reply: OpeningReply) =
        UUID.fromString(mapper.readTree(reply.body!!).path("reservationId").asString())

    private fun count(
        from: String,
        id: UUID,
    ) = db.queryForObject("SELECT count(*) FROM $from", Int::class.java, id)

    private fun assertEffects(
        id: UUID,
        states: List<String>,
    ) {
        assertEquals(states.size, count("item_ledger_entry WHERE item_id=?", item))
        assertEquals(states.size, count("opening_transition WHERE reservation_id=?", id))
        val events =
            db
                .queryForList(
                    "SELECT payload FROM outbox_event WHERE partition_key=? ORDER BY sequence_number",
                    String::class.java,
                    id.toString(),
                ).map { mapper.readTree(it) }
        assertEquals(states, events.map { it.path("data").path("reservationStatus").asString() })
        assertEquals(states.size, events.map { it.path("id").asString() }.distinct().size)
        events.forEachIndexed { index, event ->
            assertEquals("asset.reservation.changed.v1", event.path("type").asString())
            assertEquals("reservation/$id", event.path("subject").asString())
            assertEquals(id.toString(), event.path("partitionkey").asString())
            val previous = event.path("data").path("previousStatus")
            if (index == 0) assertTrue(previous.isNull) else assertEquals(states[index - 1], previous.asString())
        }
    }

    @Nested
    inner class DatabaseFailure {
        private val mvc by lazy {
            val controller = OpeningController(service, listOf(OpeningAccess { _, _ -> caller }), mapper)
            MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(Problems(mapper)).build()
        }

        private fun call(
            id: UUID,
            action: String,
            body: String = "",
        ) = mvc
            .perform(
                post("/api/v1/opening-reservations/$id/$action")
                    .header("Idempotency-Key", id.toString())
                    .contentType("application/json")
                    .content(body),
            ).andReturn()

        private fun interrupted(
            id: UUID,
            timing: String,
            request: () -> MvcResult,
        ) {
            val name = "disconnect_" + id.toString().replace("-", "")
            db.execute(
                """
                CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_terminate_backend(pg_backend_pid());
                    RETURN NEW;
                END;
                $$
                """.trimIndent(),
            )
            val result =
                try {
                    db.execute(
                        """
                        CREATE CONSTRAINT TRIGGER $name AFTER UPDATE ON asset_opening
                        DEFERRABLE INITIALLY $timing FOR EACH ROW WHEN (NEW.reservation_id = '$id'::uuid)
                        EXECUTE FUNCTION $name()
                        """.trimIndent(),
                    )
                    request()
                } finally {
                    db.execute("DROP TRIGGER IF EXISTS $name ON asset_opening")
                    db.execute("DROP FUNCTION $name()")
                }
            val response = result.response
            assertEquals(503, response.status, result.resolvedException?.stackTraceToString())
            assertEquals(listOf("1"), response.getHeaders("Retry-After"))
            assertTrue(response.contentType.orEmpty().startsWith("application/problem+json"))
            val problem = mapper.readTree(response.contentAsString)
            assertEquals("DEPENDENCY_UNAVAILABLE", problem.path("code").asString())
            assertEquals("urn:team-jegl:problem:dependency-unavailable", problem.path("type").asString())
            assertEquals(503, problem.path("status").asInt())
            assertEquals(0, count("idempotency_record WHERE idempotency_key=?", id))
            assertEquals(1, count("asset_opening WHERE reservation_id=? AND status='RESERVED'", id))
            assertEquals(1, count("inventory_item WHERE opening_lock=? AND status='RESERVED'", id))
            assertEffects(id, listOf("RESERVED"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["IMMEDIATE", "DEFERRED"])
        fun `session loss during confirmation permits exactly one consumption`(timing: String) {
            val id = reservation(service.execute(reserve))
            interrupted(id, timing) { call(id, "confirm") }
            val retry = call(id, "confirm").response
            assertEquals(200, retry.status)
            assertEquals(retry.contentAsString, call(id, "confirm").response.contentAsString)
            assertEquals(1, count("idempotency_record WHERE idempotency_key=?", id))
            assertEquals(1, count("inventory_item WHERE id=? AND status='CONSUMED' AND version=3", item))
            assertEffects(id, listOf("RESERVED", "CONFIRMED"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["IMMEDIATE", "DEFERRED"])
        fun `failed early compensation does not bind a fingerprint`(timing: String) {
            val id = reservation(service.execute(reserve))
            interrupted(id, timing) { call(id, "compensate", """{"reason":"lost"}""") }
            assertEquals(0, count("asset_opening WHERE reservation_id=? AND early_compensation_hash IS NOT NULL", id))
            assertEquals(0, count("opening_pending_approval WHERE reservation_id=?", id))
            val body = """{"reason":"retry"}"""
            assertEquals(409, call(id, "compensate", body).response.status)
            assertEquals(200, call(id, "confirm").response.status)
            repeat(2) { assertEquals(202, call(id, "compensate", body).response.status) }
            assertEquals(422, call(id, "compensate", """{"reason":"lost"}""").response.status)
            assertEquals(1, count("opening_pending_approval WHERE reservation_id=?", id))
            assertEffects(id, listOf("RESERVED", "CONFIRMED"))
        }
    }

    /** The server commits, but the caller never sees the result and retries with the same key and body. */
    @Nested
    inner class LostResponse {
        private val lossy =
            mock(OpeningService::class.java) { invocation ->
                service.execute(invocation.getArgument(0))
                throw DataAccessResourceFailureException("private", SQLException("private", "08006"))
            }

        private fun mvc(
            target: OpeningService,
            vararg filters: Filter,
        ) = MockMvcBuilders
            .standaloneSetup(OpeningController(target, listOf(OpeningAccess { _, _ -> caller }), mapper))
            .setControllerAdvice(Problems(mapper))
            .addFilters<StandaloneMockMvcBuilder>(*filters)
            .build()

        private fun request(
            path: String,
            key: UUID,
            body: String,
        ) = post("/api/v1/$path")
            .header("Idempotency-Key", key.toString())
            .contentType("application/json")
            .content(body)

        /** Every row that a duplicate execution could add or change, including event and entry IDs. */
        private fun effects() =
            listOf(
                "inventory_item t WHERE t.id=?",
                "item_ledger_entry t WHERE t.item_id=?",
                "asset_opening t WHERE t.item_id=?",
                "opening_transition t JOIN asset_opening o USING (reservation_id) WHERE o.item_id=?",
                "opening_pending_approval t JOIN asset_opening o USING (reservation_id) WHERE o.item_id=?",
                "outbox_event t JOIN asset_opening o ON t.partition_key=o.reservation_id::text WHERE o.item_id=?",
                "idempotency_record t JOIN asset_opening o ON t.idempotency_key IN (o.opening_id,o.reservation_id) " +
                    "WHERE o.item_id=?",
            ).associateWith {
                db.queryForList("SELECT to_jsonb(t)::text FROM $it ORDER BY 1", String::class.java, item)
            }

        private fun loseThenRetry(
            loss: String,
            path: String,
            key: UUID,
            status: Int,
            body: String = "",
        ): String {
            val before = effects()
            if (loss == "HTTP_RESPONSE") {
                val dropped =
                    Filter { request, response, chain ->
                        chain.doFilter(request, response)
                        assertEquals(status, (response as HttpServletResponse).status)
                        throw IOException("response lost")
                    }
                assertThrows(IOException::class.java) { mvc(service, dropped).perform(request(path, key, body)) }
            } else {
                val lost = mvc(lossy).perform(request(path, key, body)).andReturn().response
                assertEquals(503, lost.status, lost.contentAsString)
                assertEquals(listOf("1"), lost.getHeaders("Retry-After"))
            }
            val committed = effects()
            assertNotEquals(before, committed)
            val replies =
                List(2) {
                    val retry = mvc(service).perform(request(path, key, body)).andReturn().response
                    assertEquals(status, retry.status, retry.contentAsString)
                    assertEquals(committed, effects())
                    mapper.readTree(retry.contentAsString)
                }
            if (status < 400) assertEquals(replies.first(), replies.last())
            return replies.first().path(if (status < 400) "result" else "code").asString()
        }

        private val reserveBody =
            """{"openingId":"$opening","holderRef":{"type":"USER","id":"$holder"},
            "entitlementItemRef":{"namespace":"asset","type":"item-instance","id":"$item"}}"""

        private fun reserveWithLoss(loss: String): UUID {
            assertEquals("RESERVED", loseThenRetry(loss, "opening-reservations", opening, 201, reserveBody))
            return reservation(service.execute(reserve))
        }

        @ParameterizedTest
        @ValueSource(strings = ["HTTP_RESPONSE", "COMMIT_ACKNOWLEDGEMENT"])
        fun `retries after confirmation and compensation commits add no effects`(loss: String) {
            val id = reserveWithLoss(loss)
            val compensate = "opening-reservations/$id/compensate"
            val reason = """{"reason":"same"}"""
            assertEquals("ASSET_COMPENSATION_PRECONDITION_FAILED", loseThenRetry(loss, compensate, id, 409, reason))
            assertEquals(0, count("opening_pending_approval WHERE reservation_id=?", id))
            assertEquals("CONFIRMED", loseThenRetry(loss, "opening-reservations/$id/confirm", id, 200))
            assertEquals("APPROVAL_PENDING", loseThenRetry(loss, compensate, id, 202, reason))
            assertEquals(1, count("opening_pending_approval WHERE reservation_id=?", id))
            assertEffects(id, listOf("RESERVED", "CONFIRMED"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["HTTP_RESPONSE", "COMMIT_ACKNOWLEDGEMENT"])
        fun `retries after a release commit add no effects`(loss: String) {
            val id = reserveWithLoss(loss)
            assertEquals("RELEASED", loseThenRetry(loss, "opening-reservations/$id/release", id, 200))
            assertEffects(id, listOf("RESERVED", "RELEASED"))
        }
    }

    companion object {
        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
    }
}
