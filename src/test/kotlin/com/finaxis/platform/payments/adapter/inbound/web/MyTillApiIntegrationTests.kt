package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillKind
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of `GET /api/v1/till-sessions/mine`: a teller finds the till they hold, what
 * their day adds up to and what each movement was made for, and nobody else's.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class MyTillApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val teller = TellerRequests(requests, fixture)

        @Test
        fun `a person who holds no till is told so, with the day and the notes to count`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val society = receiver.payer.society
                fixture.payouts.tills.payments
                    .store(society.tenant, "cash_denominations", "1000,500,50")
                teller.open(receiver)

                val none = mine(receiver.payer.maker())
                assertTrue(none.required("till").isNull && none.required("session").isNull)
                assertEquals(0, none.required("totals").size())
                assertEquals(society.today.format(DAY), none.text("business_date"))
                assertEquals(
                    setOf("1000", "500", "50"),
                    none
                        .required("denominations")
                        .toList()
                        .map { it.asString() }
                        .toSet(),
                )
            }

        @Test
        fun `the day adds up by kind, and each line names what it was made for`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val session = teller.open(receiver)
                val member = fixture.payouts.member(receiver.payer, "M-0001")
                val receipts =
                    listOf("S1" to "300", "S2" to "100").map { (slip, amount) ->
                        teller
                            .take(receiver, session, member, amount, "reference" to slip)
                            .expect(201)
                            .required("receipt")
                    }
                val payout = teller.payout(receiver.payer, member, "150")
                val number =
                    teller.pay(receiver, session, payout).expect(200).text("payout_number")

                val mine = mine(receiver.payer.checker())
                assertEquals("250.00", mine.required("till").text("cash_balance"))
                assertEquals(session, mine.required("session").id())
                assertEquals(
                    listOf("RECEIPT 2 400.00", "PAYOUT 1 -150.00"),
                    mine.required("totals").toList().map {
                        listOf("type", "count", "amount").joinToString(" ") { key -> it.text(key) }
                    },
                )

                val newest = movements(receiver, session, "?newest_first=true")
                assertEquals(
                    listOf("PAYOUT", "RECEIPT", "RECEIPT"),
                    newest.map { it.required("origin").text("type") },
                )
                val paid = newest.first().required("origin")
                assertEquals(payout, paid.id())
                assertEquals(number, paid.text("number"))
                val oldest = movements(receiver, session)
                assertEquals(newest.map { it.id() }.reversed(), oldest.map { it.id() })
                val taken = oldest.first().required("origin")
                assertEquals(receipts.first().id(), taken.id())
                assertEquals(receipts.first().text("receipt_number"), taken.text("number"))
                assertEquals(member.toString(), taken.text("member_id"))
            }

        @Test
        fun `a day left open is shown until it is closed`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val holder = receiver.payer.checker()
                val session = teller.open(receiver)
                moveToTomorrow(receiver)
                assertEquals(session, mine(holder).required("session").id())

                val path = "${ApiPaths.TILL_SESSIONS}/$session"
                send(holder, "$path/count", mapOf("denominations" to emptyList<Any>())).expect(200)
                assertEquals("BALANCING", mine(holder).required("session").text("status"))
                send(holder, "$path/close").expect(200)
                assertTrue(mine(holder).required("session").isNull)

                val today = teller.open(receiver)
                assertEquals(today, mine(holder).required("session").id())
            }

        @Test
        fun `the transfers of one till are listed alone`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val society = receiver.payer.society
                val holder = receiver.payer.checker()
                fixture.payouts.tills.stock(society.till, "500")
                teller.open(receiver)
                val asked =
                    send(
                        holder,
                        ApiPaths.CASH_TRANSFERS,
                        mapOf(
                            "from_till_id" to society.till,
                            "to_till_id" to society.vault,
                            "amount" to "200.00",
                        ),
                    ).expect(201)
                val other = fixture.payouts.tills.till(society.tenant, "TILL-2", TillKind.TILL)
                listOf(society.till to 1, society.vault to 1, other to 0).forEach { (till, count) ->
                    val path = "${ApiPaths.CASH_TRANSFERS}?status=PENDING&till_id=$till"
                    val listed = get(holder, path).expect(200).required("items")
                    assertEquals(count, listed.size())
                    listed.forEach { assertEquals(asked.id(), it.id()) }
                }
            }

        @Test
        fun `a person without the view is refused`(): Unit =
            with(requests) {
                val society =
                    fixture
                        .receiver()
                        .payer.society
                val person =
                    fixture.payouts.tills.payments
                        .outsider()
                fixture.payouts.tills.payments.grant(
                    society.tenant,
                    person,
                    PaymentPermissions.SETTLEMENT_VIEW,
                )
                val caller = Caller(society.tenant.id, person, society.tenant.branch)
                get(caller, MINE).refused(403, "forbidden")
            }

        private fun mine(caller: Caller): JsonNode =
            with(requests) { get(caller, MINE).expect(200) }

        private fun movements(
            receiver: Receiver,
            session: UUID,
            query: String = "",
        ): List<JsonNode> =
            with(requests) {
                get(
                    receiver.payer.checker(),
                    "${ApiPaths.TILL_SESSIONS}/$session/movements$query",
                ).expect(200).required("items").toList()
            }

        private fun moveToTomorrow(receiver: Receiver) {
            val society = receiver.payer.society
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, society.today.plusDays(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.tenant.id))
                .execute()
        }

        private companion object {
            const val MINE = "${ApiPaths.TILL_SESSIONS}/mine"
            val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        }
    }
