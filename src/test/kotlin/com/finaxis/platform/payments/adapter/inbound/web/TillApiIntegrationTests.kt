package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.TillFixture
import com.finaxis.platform.payments.TillFixture.Society
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillKind
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/tills` and `/api/v1/till-sessions` (#570, ADR 0067 M10): who may
 * hold a till, how a day at it is counted and closed, and who opens it again.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class TillApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = TillFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `a till is created empty and its change is recorded`() =
            with(requests) {
                val society = fixture.society()
                val created = create(society, "TILL-9").expect(201)
                assertEquals("0.00", created.text("cash_balance"))
                assertEquals("5000.00", created.text("cash_limit"))
                assertEquals("KES", created.text("currency_code"))
                assertEquals("false", created.text("over_limit"))
                assertEquals(
                    created,
                    get(society.maker(), "$TILLS/${created.id()}").expect(200),
                )
                val columns =
                    dsl
                        .select(CONFIGURATION_CHANGE.COLUMN_AFFECTED)
                        .from(CONFIGURATION_CHANGE)
                        .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(created.id()))
                        .fetchSet(CONFIGURATION_CHANGE.COLUMN_AFFECTED)
                assertTrue("cash_limit" in columns && "branch_id" in columns)
            }

        @Test
        fun `a code is used once, a branch has one vault, and a till needs a limit`() =
            with(requests) {
                val society = fixture.society()
                create(society, "TILL-1").refused(409, "payments.till_code_taken")
                create(society, "VAULT-2", "kind" to "VAULT").refused(409, "payments.vault_exists")
                create(society, "TILL-2", "cash_limit" to null)
                    .refused(422, "payments.till_invalid")
                create(society, "TILL-2", "cash_limit" to "0.00")
                    .refused(422, "payments.till_invalid")
                create(society, "till").refused(422, "payments.till_invalid")

                dsl
                    .update(BRANCH)
                    .set(BRANCH.STATUS, "SUSPENDED")
                    .where(BRANCH.ID.eq(society.tenant.branch))
                    .execute()
                create(society, "TILL-2").refused(422, "payments.till_branch_not_active")
            }

        @Test
        fun `a till is edited from the version read, and closed only when empty and free`() =
            with(requests) {
                val society = fixture.society()
                val path = "$TILLS/${society.till}"
                val edit = mapOf("row_version" to 0, "name" to "Front", "cash_limit" to "700.00")
                val edited = send(society.maker(), path, edit, HttpMethod.PUT).expect(200)
                assertEquals("700.00", edited.text("cash_limit"))
                send(society.maker(), path, edit, HttpMethod.PUT)
                    .refused(409, "payments.till_stale")

                fixture.stock(society.till, "800")
                assertEquals("true", get(society.maker(), path).expect(200).text("over_limit"))
                send(society.maker(), "$path/close").refused(409, "payments.till_not_empty")
                fixture.stock(society.till, "0")
                fixture.open(society, society.till, society.tenant.checker)
                send(society.maker(), "$path/close").refused(409, "payments.till_in_session")

                val vault = "$TILLS/${society.vault}"
                assertEquals(
                    "CLOSED",
                    send(society.maker(), "$vault/close").expect(200).text("status"),
                )
                send(society.maker(), "$vault/sessions").refused(409, "payments.till_closed")
            }

        @Test
        @Timeout(30)
        fun `closing a till never waits for the act that holds its session`(): Unit =
            with(requests) {
                val society = fixture.society()
                val session = open(society.maker(), society.till).expect(201).id()
                dsl.transaction { held ->
                    held
                        .dsl()
                        .selectFrom(TILL_SESSION)
                        .where(TILL_SESSION.ID.eq(session))
                        .forUpdate()
                        .fetchSingle()
                    val close =
                        CompletableFuture.supplyAsync {
                            send(society.checker(), "$TILLS/${society.till}/close")
                                .refused(409, "payments.till_in_session")
                        }
                    close.get(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            }

        @Test
        fun `one person holds one till a day, and a till is held once`(): Unit =
            with(requests) {
                val society = fixture.society()
                val opened = open(society.maker(), society.till).expect(201)
                assertEquals("OPEN", opened.text("status"))
                assertEquals(society.tenant.maker.toString(), opened.text("teller_user_id"))

                open(society.checker(), society.till).refused(409, "payments.till_in_session")
                open(society.maker(), society.vault)
                    .refused(409, "payments.teller_session_exists")
                val listed =
                    get(society.maker(), "$TILLS/${society.till}/sessions").expect(200)
                assertEquals(
                    listOf(opened.id()),
                    listed.required("items").values().map { it.id() },
                )
            }

        @Test
        fun `a day is counted and closed, and a till that does not match waits`() =
            with(requests) {
                val society = fixture.society()
                fixture.payments.store(society.tenant, "cash_denominations", "1000,500,50")
                fixture.stock(society.vault, "1550")
                val id = open(society.maker(), society.vault).expect(201).id()
                act(society.maker(), id, "close").refused(409, NOT_OPEN)
                count(society.maker(), id, "200" to 1)
                    .refused(422, "payments.cash_count_invalid")
                count(society.checker(), id, "1000" to 1)
                    .refused(403, "payments.till_session_not_teller")
                count(society.maker(), id, "1000" to 1).refused(422, "payments.reason_required")

                val short =
                    count(society.maker(), id, "1000" to 1, "500" to 1, reason = "Miscounted")
                        .expect(200)
                assertEquals("-50.00", short.text("variance"))
                assertEquals("PENDING", short.text("variance_status"))
                act(society.maker(), id, "close").refused(409, "payments.till_variance_pending")

                assertEquals(
                    "OPEN",
                    act(society.maker(), id, "resume").expect(200).text("status"),
                )
                val exact =
                    count(society.maker(), id, "1000" to 1, "500" to 1, "50" to 1).expect(200)
                assertEquals("0.00", exact.text("variance"))
                assertEquals(3, exact.required("denominations").size())
                assertEquals(
                    "CLOSED",
                    act(society.maker(), id, "close").expect(200).text("status"),
                )
                val audit =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                        .fetch()
                        .formatJSON()
                        .withoutIdsAndTimes()
                assertTrue("till_session.count" in audit)
                assertTrue("Miscounted" !in audit && "1550" !in audit)
            }

        @Test
        fun `a teller's till closes empty`() =
            with(requests) {
                val society = fixture.society()
                fixture.stock(society.till, "100")
                val id = open(society.maker(), society.till).expect(201).id()
                count(society.maker(), id, "100" to 1).expect(200)
                act(society.maker(), id, "close").refused(409, "payments.till_not_empty")
            }

        @Test
        fun `only somebody else opens a closed session again, on its own day`() =
            with(requests) {
                val society = fixture.society()
                val id = open(society.maker(), society.till).expect(201).id()
                count(society.maker(), id).expect(200)
                act(society.checker(), id, "reopen", "Late member").refused(409, NOT_OPEN)
                act(society.maker(), id, "close").expect(200)

                act(society.maker(), id, "reopen", "Late member")
                    .refused(403, "payments.till_session_self_reopen")
                assertEquals(1, denied(society, "till_session.reopen"))
                act(society.checker(), id, "reopen", " ").refused(422, "payments.reason_required")
                val reopened = act(society.checker(), id, "reopen", "Late member").expect(200)
                assertEquals("OPEN", reopened.text("status"))
                assertEquals("Late member", reopened.text("reopen_reason"))
                assertTrue(reopened.required("counted_closing").isNull)

                count(society.maker(), id).expect(200)
                act(society.maker(), id, "close").expect(200)
                moveDay(society, days = 1)
                act(society.checker(), id, "reopen", "Late member").refused(409, NOT_OPEN)
            }

        @Test
        fun `no till is taken while the business day is not open`() =
            with(requests) {
                val society = fixture.society()
                moveDay(society, days = 0, status = "CLOSED")
                open(society.maker(), society.till)
                    .refused(409, "payments.business_day_not_open")
            }

        @Test
        fun `a person of one branch sees and works its tills alone`(): Unit =
            with(requests) {
                val society = fixture.society()
                val elsewhere = fixture.branch(society.tenant, "PAY-2")
                val other = fixture.till(society.tenant, "TILL-2", TillKind.TILL, elsewhere)
                val person = fixture.payments.outsider()
                fixture.payments.grant(
                    society.tenant,
                    person,
                    PaymentPermissions.SESSION_OPERATE,
                    branch = elsewhere,
                )
                val caller = Caller(society.tenant.id, person, elsewhere)

                val listed = get(caller, TILLS).expect(200).required("items").values()
                assertEquals(listOf(other), listed.map { it.id() })
                listOf(society.till, uuidV7()).forEach { till ->
                    get(caller, "$TILLS/$till").expect(403)
                    open(caller, till).expect(403)
                }
                val session = open(caller, other).expect(201).id()
                get(caller, "$SESSIONS/$session").expect(200)
                assertEquals(
                    0,
                    get(caller, "$SESSIONS/$session/movements")
                        .expect(200)
                        .required("items")
                        .size(),
                )
                get(society.maker(), "$TILLS/${uuidV7()}").expect(404)
                get(fixture.society().maker(), "$TILLS/$other").expect(404)
            }

        private fun PaymentRequests.create(
            society: Society,
            code: String,
            vararg changes: Pair<String, Any?>,
        ) = send(
            society.maker(),
            TILLS,
            mapOf<String, Any?>(
                "branch_id" to society.tenant.branch,
                "code" to code,
                "name" to "Counter",
                "kind" to "TILL",
                "cash_limit" to "5000.00",
            ) + changes,
        )

        private fun PaymentRequests.open(
            caller: Caller,
            till: UUID,
        ) = send(caller, "$TILLS/$till/sessions")

        private fun PaymentRequests.act(
            caller: Caller,
            session: UUID,
            verb: String,
            reason: String? = null,
        ) = send(caller, "$SESSIONS/$session/$verb", reason?.let { mapOf("reason" to it) })

        private fun PaymentRequests.count(
            caller: Caller,
            session: UUID,
            vararg counts: Pair<String, Int>,
            reason: String? = null,
        ) = send(
            caller,
            "$SESSIONS/$session/count",
            mapOf(
                "denominations" to
                    counts.map { (value, count) -> mapOf("value" to value, "count" to count) },
                "variance_reason" to reason,
            ),
        )

        private fun moveDay(
            society: Society,
            days: Long,
            status: String = "OPEN",
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, society.today.plusDays(days))
                .set(BUSINESS_DATE.STATUS, status)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.tenant.id))
                .execute()
        }

        private fun denied(
            society: Society,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(society.tenant.id)
                    .and(AUDIT_EVENT.ACTION.eq(action))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
            )

        private fun Society.maker() = Caller(tenant.id, tenant.maker, tenant.branch)

        private fun Society.checker() = Caller(tenant.id, tenant.checker, tenant.branch)

        private companion object {
            const val WAIT_SECONDS = 20L
            const val TILLS = ApiPaths.TILLS
            const val SESSIONS = ApiPaths.TILL_SESSIONS
            const val NOT_OPEN = "payments.till_session_not_open"
        }
    }
