package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of what a teller does for members (#578, ADR 0067 M7, M10, M11): cash is taken
 * and paid once, in the books and in the till together, only at the teller's own open session.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class TellerApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private val payouts = PayoutRequests(requests)
        private val teller = TellerRequests(requests, fixture)

        /** A society whose checker holds the open till, and one member. */
        private data class Counter(
            val receiver: Receiver,
            val session: UUID,
            val member: UUID,
        ) {
            val society = receiver.payer.society
            val maker = receiver.payer.maker()
            val teller = receiver.payer.checker()
        }

        @Test
        fun `cash pays what is owed, fills the till and is printed on a slip`(): Unit =
            with(requests) {
                val at = counter()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val key = uuidV7()
                val payer = "payer_reference" to "Asha Mwangi"
                val taken =
                    teller
                        .take(at.receiver, at.session, at.member, "400", payer, key = key)
                        .expect(201)
                val receipt = taken.required("receipt")
                assertEquals("CASH", receipt.text("channel"))
                assertEquals("ALLOCATED", receipt.text("status"))
                assertEquals(at.session.toString(), receipt.text("till_session_id"))
                assertTrue(receipt.required("settlement_account_id").isNull)
                assertEquals(
                    listOf("LOAN" to "300.00", "HELD" to "100.00"),
                    taken.required("parts").toList().map { it.text("type") to it.text("amount") },
                )
                assertEquals("400", held(at))
                assertEquals("400", balance(at, at.society.cash))
                assertEquals("0", balance(at, at.receiver.clearing))
                assertEquals("-300", balance(at, at.receiver.income))
                assertEquals("-100", balance(at, at.receiver.held))
                val movement = movements(at).single()
                assertEquals("RECEIPT", movement.text("type"))

                val slip =
                    get(at.maker, "${ApiPaths.RECEIPTS}/${receipt.id()}/slip").expect(200)
                assertEquals("TILL-1", slip.text("till_code"))
                assertEquals("M-0001", slip.text("member_number"))
                assertEquals("S1", slip.text("reference"))
                assertEquals("400.00", slip.text("amount"))
                assertEquals("false", slip.text("reversed"))
                assertEquals(2, slip.required("parts").size())
                assertTrue("Asha" !in slip.toString())

                // The same request, and the same slip under another key, take nothing more.
                listOf(key, uuidV7()).forEach {
                    val again =
                        teller
                            .take(at.receiver, at.session, at.member, "400", payer, key = it)
                            .expect(201)
                    assertEquals(receipt.id(), again.required("receipt").id())
                }
                teller
                    .take(at.receiver, at.session, at.member, "401")
                    .refused(409, "payments.receipt_reference_conflict")
                assertEquals("400", held(at))
            }

        @Test
        fun `a till above its limit takes no more until cash has left it`(): Unit =
            with(requests) {
                val at = counter()
                teller.take(at.receiver, at.session, at.member, "1200").expect(201)
                teller
                    .take(at.receiver, at.session, at.member, "1", "reference" to "S2")
                    .refused(409, "payments.till_limit_exceeded")
                // The slip already taken is still answered.
                teller.take(at.receiver, at.session, at.member, "1200").expect(201)
                val payout = teller.payout(at.receiver.payer, at.member, "500")
                teller.pay(at.receiver, at.session, payout).expect(200)
                teller
                    .take(at.receiver, at.session, at.member, "1", "reference" to "S2")
                    .expect(201)
                assertEquals("701", held(at))
            }

        @Test
        fun `an approved payout is paid once and is over`(): Unit =
            with(requests) {
                val at = counter()
                fixture.payouts.owe(
                    at.receiver.payer,
                    at.member,
                    "bank-1",
                    "50",
                )
                val payout = teller.payout(at.receiver.payer, at.member, "250.50")
                teller
                    .pay(at.receiver, at.session, payout)
                    .refused(409, "payments.till_cash_insufficient")
                teller.take(at.receiver, at.session, at.member, "300").expect(201)
                val key = uuidV7()
                val paid = teller.pay(at.receiver, at.session, payout, key = key).expect(200)
                assertEquals("CONFIRMED", paid.text("status"))
                assertEquals(at.session.toString(), paid.text("till_session_id"))
                teller.pay(at.receiver, at.session, payout, key = key).expect(200)
                teller.pay(at.receiver, at.session, payout).expect(200)
                assertEquals("49.5", held(at))
                assertEquals("49.5", balance(at, at.society.cash))
                // What waits for the bank is still owed.
                assertEquals("-50", balance(at, at.receiver.payer.clearing))
                assertEquals(
                    listOf("-250.50", "300.00"),
                    movements(at).map { it.text("amount") }.sorted(),
                )
                payouts
                    .payout(at.maker, payout, "cancel", mapOf("reason" to "Not wanted"))
                    .refused(409, "payments.payout_wrong_status")
            }

        @Test
        fun `cash taken and cash paid are recorded as acts that matter`(): Unit =
            with(requests) {
                val at = counter()
                teller.take(at.receiver, at.session, at.member, "300").expect(201)
                val payout = teller.payout(at.receiver.payer, at.member, "250.50")
                teller.pay(at.receiver, at.session, payout).expect(200)
                val recorded =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                        .and(AUDIT_EVENT.ACTION.`in`("receipt.record", "payout.pay_cash"))
                        .fetch { it.action to it.severity }
                assertEquals(
                    setOf<Pair<String?, String?>>(
                        "receipt.record" to "HIGH",
                        "payout.pay_cash" to "HIGH",
                    ),
                    recorded.toSet(),
                )
            }

        @Test
        fun `only an approved payout in cash is paid`(): Unit =
            with(requests) {
                val at = counter()
                fixture.payouts.tills.stock(at.society.till, "900")
                val payer = at.receiver.payer
                fixture.payouts.owe(payer, at.member, "bank-1", "50")
                val byBank = waiting(at)
                payouts
                    .payout(at.teller, byBank, "approve")
                    .refused(409, "payments.payout_wrong_status")
                teller
                    .pay(at.receiver, at.session, byBank)
                    .refused(409, "payments.payout_wrong_status")
                val inCash = mapOf("channel" to "CASH", "row_version" to 0)
                payouts.payout(at.maker, byBank, "channel", inCash).expect(200)
                teller
                    .pay(at.receiver, at.session, byBank)
                    .refused(409, "payments.payout_wrong_status")
                payouts.payout(at.teller, byBank, "approve").expect(200)
                payouts
                    .payout(at.maker, byBank, "cancel", mapOf("reason" to "Not wanted"))
                    .expect(200)
                teller
                    .pay(at.receiver, at.session, byBank)
                    .refused(409, "payments.payout_wrong_status")
                assertEquals("900", held(at))
            }

        @Test
        fun `the person who released the money approves its payout only while the switch is off`() {
            val at = counter()
            val payer = at.receiver.payer.copy(officer = at.receiver.tenant.maker)
            fixture.payouts.owe(
                payer,
                at.member,
                "own-1",
                "50",
                PayoutChannel.CASH,
            )
            with(requests) {
                val own = waiting(at)
                payouts
                    .payout(at.maker, own, "approve")
                    .refused(403, "payments.payout_self_decision")
                fixture.payouts.tills.payments.switchOff(
                    at.receiver.tenant,
                    "require_maker_checker_for_payout_batches",
                )
                assertEquals(
                    "APPROVED",
                    payouts.payout(at.maker, own, "approve").expect(200).text("status"),
                )
            }
        }

        @Test
        fun `cash is given back only while its session is open`(): Unit =
            with(requests) {
                val at = counter()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val first = take(at, "300", "S1")
                val second = take(at, "200", "S2")
                val undo = receipts.requestReversal(at.teller, first).expect(201).id()
                assertEquals("500", held(at))
                receipts.decide(at.maker, undo, "approve").expect(200)
                assertEquals("200", held(at))
                assertEquals("200", balance(at, at.society.cash))
                // The test product goes on asking for the loan, so the second payment went to it.
                assertEquals("-200", balance(at, at.receiver.income))
                assertEquals(
                    setOf("RECEIPT", "REVERSAL"),
                    movements(at).map { it.text("type") }.toSet(),
                )
                val slip = get(at.maker, "${ApiPaths.RECEIPTS}/$first/slip").expect(200)
                assertEquals("true", slip.text("reversed"))

                val late = receipts.requestReversal(at.teller, second).expect(201).id()
                balancing(at)
                receipts
                    .decide(at.maker, late, "approve")
                    .refused(409, "payments.receipt_cash_session_over")
                receipts.decide(at.teller, late, "withdraw").expect(200)
                receipts
                    .requestReversal(at.teller, second)
                    .refused(409, "payments.receipt_cash_session_over")
                teller
                    .take(at.receiver, at.session, at.member, "1", "reference" to "S3")
                    .refused(409, "payments.till_session_not_open")
                assertEquals("200", held(at))
            }

        @Test
        fun `nobody serves members at a vault, another person's till or another branch`(): Unit =
            with(requests) {
                val at = counter()
                val vault =
                    fixture.payouts.tills
                        .open(at.society, at.society.vault, at.receiver.tenant.maker)
                        .id
                val body =
                    mapOf("member_id" to at.member, "amount" to "10", "reference" to "S1")
                send(at.maker, "${ApiPaths.TILL_SESSIONS}/$vault/receipts", body)
                    .refused(409, "payments.till_not_for_members")
                send(at.maker, "${ApiPaths.TILL_SESSIONS}/${at.session}/receipts", body)
                    .refused(403, "payments.till_session_not_teller")
                send(at.teller, "${ApiPaths.TILL_SESSIONS}/${uuidV7()}/receipts", body).expect(404)
                val elsewhere =
                    fixture.payouts.tills.payments
                        .outsider()
                fixture.payouts.tills.payments.grant(
                    at.receiver.tenant,
                    elsewhere,
                    PaymentPermissions.RECEIPT_RECORD,
                    PaymentPermissions.SESSION_OPERATE,
                    branch = at.receiver.otherBranch,
                )
                val stranger =
                    Caller(at.receiver.tenant.id, elsewhere, at.receiver.otherBranch)
                send(stranger, "${ApiPaths.TILL_SESSIONS}/${at.session}/receipts", body)
                    .expect(403)
                assertEquals("0", held(at))
            }

        private fun counter(): Counter {
            val receiver = fixture.receiver()
            return Counter(
                receiver = receiver,
                session = teller.open(receiver),
                member = fixture.payouts.member(receiver.payer, "M-0001"),
            )
        }

        private fun take(
            at: Counter,
            amount: String,
            slip: String,
        ): UUID =
            with(requests) {
                teller
                    .take(at.receiver, at.session, at.member, amount, "reference" to slip)
                    .expect(201)
                    .required("receipt")
                    .id()
            }

        /** The one payout that waits. */
        private fun waiting(at: Counter): UUID =
            with(requests) {
                get(at.maker, "${ApiPaths.PAYOUTS}?status=PENDING")
                    .expect(200)
                    .required("items")
                    .single()
                    .id()
            }

        /** The teller counts what the till holds, which ends the serving. */
        private fun balancing(at: Counter) {
            fixture.payouts.tills.count(
                at.society,
                at.session,
                at.receiver.tenant.checker,
                held(at).toInt(),
            )
            val session = dsl.fetchSingle(TILL_SESSION, TILL_SESSION.ID.eq(at.session))
            assertEquals("BALANCING", session.status)
        }

        private fun movements(at: Counter): List<JsonNode> =
            with(requests) {
                get(at.maker, "${ApiPaths.TILL_SESSIONS}/${at.session}/movements")
                    .expect(200)
                    .required("items")
                    .toList()
            }

        private fun held(at: Counter): String =
            fixture.payouts.tills
                .held(at.society.till)
                .toPlainString()

        private fun balance(
            at: Counter,
            account: UUID,
        ): String = fixture.payouts.balance(at.receiver.payer, account).toPlainString()
    }
