package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of cash above a teller's own limit (#578, ADR 0067 M11): another person whose
 * limit covers it allows it, once, for exactly what was asked, until the session is over.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class TellerApprovalApiIntegrationTests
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
        private val limits = AuthorityLimitRows(dsl)

        /** A society whose checker holds the open till and may handle 100 alone. */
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
        fun `cash above the limit is taken as another person allowed it, once`(): Unit =
            with(requests) {
                val at = counter()
                teller
                    .take(at.receiver, at.session, at.member, "100.01")
                    .refused(403, "payments.authority_limit_exceeded")
                assertEquals(listOf("receipt.record"), refusals(at))
                teller.take(at.receiver, at.session, at.member, "100").expect(201)

                askToTake(at, "100").refused(409, "payments.teller_approval_not_needed")
                val asked = askToTake(at, "250").expect(201)
                assertEquals("PENDING", asked.text("status"))
                val id = asked.id()
                takeWith(at, "250", id).refused(409, "payments.teller_approval_not_usable")
                teller
                    .decide(at.teller, id, "approve")
                    .refused(403, "payments.teller_approval_self_decision")
                teller.decide(at.maker, id, "approve").expect(200)
                takeWith(at, "251", id).refused(409, "payments.teller_approval_not_usable")
                val other = fixture.payouts.member(at.receiver.payer, "M-0002")
                teller
                    .take(
                        at.receiver,
                        at.session,
                        other,
                        "250",
                        "reference" to "S2",
                        "teller_approval_id" to id,
                    ).refused(409, "payments.teller_approval_not_usable")
                val receipt = takeWith(at, "250", id).expect(201).required("receipt").id()

                val used = get(at.maker, "${ApiPaths.TELLER_APPROVALS}/$id").expect(200)
                assertEquals("USED", used.text("status"))
                assertEquals(receipt.toString(), used.text("receipt_id"))
                assertEquals("false", used.text("self_approved"))
                teller
                    .take(
                        at.receiver,
                        at.session,
                        at.member,
                        "250",
                        "reference" to "S3",
                        "teller_approval_id" to id,
                    ).refused(409, "payments.teller_approval_not_usable")
                // The slip that used it is still answered.
                takeWith(at, "250", id).expect(201)
                assertEquals("350", held(at))
            }

        @Test
        fun `a payout above the limit waits for its approval`(): Unit =
            with(requests) {
                val at = counter()
                fixture.payouts.tills.stock(at.society.till, "500")
                val payout = teller.payout(at.receiver.payer, at.member, "300")
                teller
                    .pay(at.receiver, at.session, payout)
                    .refused(403, "payments.authority_limit_exceeded")
                val asked = askToPay(at, payout).expect(201)
                assertEquals("300.00", asked.text("amount"))
                assertEquals(at.member.toString(), asked.text("member_id"))
                askToPay(at, payout).refused(409, "payments.teller_approval_already_requested")
                teller.decide(at.maker, asked.id(), "approve").expect(200)
                teller.pay(at.receiver, at.session, payout, asked.id()).expect(200)
                assertEquals("200", held(at))
                assertEquals(
                    "USED",
                    get(at.maker, "${ApiPaths.TELLER_APPROVALS}/${asked.id()}")
                        .expect(200)
                        .text("status"),
                )
            }

        @Test
        fun `savings in cash need no approval of the payout, only a teller within a limit`(): Unit =
            with(requests) {
                val at = counter()
                fixture.payouts.tills.stock(at.society.till, "500")
                val small = savings(at, "100", "withdrawal-1")
                payouts(at, small, "approve").refused(409, "payments.payout_wrong_status")
                teller.pay(at.receiver, at.session, small).expect(200)
                val paid = get(at.maker, "${ApiPaths.PAYOUTS}/$small").expect(200)
                assertEquals("true", paid.text("teller_decides"))
                assertEquals("CONFIRMED", paid.text("status"))

                val large = savings(at, "101", "withdrawal-2")
                teller
                    .pay(at.receiver, at.session, large)
                    .refused(403, "payments.authority_limit_exceeded")
                val asked = askToPay(at, large).expect(201).id()
                teller.decide(at.maker, asked, "approve").expect(200)
                teller.pay(at.receiver, at.session, large, asked).expect(200)
                assertEquals("299", held(at))
            }

        @Test
        fun `a teller without a limit pays no savings alone`(): Unit =
            with(requests) {
                val at = counter(limited = false)
                fixture.payouts.tills.stock(at.society.till, "500")
                val payout = savings(at, "1", "withdrawal-1")
                teller
                    .pay(at.receiver, at.session, payout)
                    .refused(403, "payments.authority_limit_exceeded")
                val asked = askToPay(at, payout).expect(201).id()
                teller.decide(at.maker, asked, "approve").expect(200)
                teller.pay(at.receiver, at.session, payout, asked).expect(200)
                assertEquals("499", held(at))
            }

        @Test
        fun `the person who allows it needs a limit that covers it`(): Unit =
            with(requests) {
                val at = counter()
                limit(at, at.receiver.tenant.maker, AuthorityOperationClass.TELLER_RECEIPT, "200")
                val id = askToTake(at, "250").expect(201).id()
                teller
                    .decide(at.maker, id, "approve")
                    .refused(403, "payments.authority_limit_exceeded")
                teller.decide(at.maker, id, "reject").expect(400)
                val rejected = teller.decide(at.maker, id, "reject", "Too much").expect(200)
                assertEquals("REJECTED", rejected.text("status"))
                assertTrue(rejected.required("decision_reason").isNull)
                val read = get(at.maker, "${ApiPaths.TELLER_APPROVALS}/$id").expect(200)
                assertEquals("Too much", read.text("decision_reason"))
                teller
                    .decide(at.maker, id, "approve")
                    .refused(409, "payments.teller_approval_not_pending")
            }

        @Test
        fun `without a second person a teller allows their own, and it says so`(): Unit =
            with(requests) {
                val at = counter()
                val id = askToTake(at, "250").expect(201).id()
                fixture.payouts.tills.payments.switchOff(
                    at.receiver.tenant,
                    "require_maker_checker_for_teller_limits",
                )
                teller
                    .decide(at.teller, id, "reject", "No")
                    .refused(403, "payments.teller_approval_self_decision")
                val approved = teller.decide(at.teller, id, "approve").expect(200)
                assertEquals("true", approved.text("self_approved"))
                val severity =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                        .and(AUDIT_EVENT.ACTION.eq("teller_approval.approve"))
                        .fetchSingle()
                        .severity
                assertEquals("HIGH", severity)
                takeWith(at, "250", id).expect(201)
            }

        @Test
        fun `what is not used ends with the session`(): Unit =
            with(requests) {
                val at = counter()
                val withdrawn = askToTake(at, "250").expect(201).id()
                teller
                    .decide(at.maker, withdrawn, "withdraw")
                    .refused(403, "payments.teller_approval_not_requester")
                teller.decide(at.teller, withdrawn, "withdraw").expect(200)
                val waiting = askToTake(at, "250").expect(201).id()
                val allowed = askToTake(at, "250").expect(201).id()
                teller.decide(at.maker, allowed, "approve").expect(200)
                fixture.payouts.tills
                    .count(at.society, at.session, at.receiver.tenant.checker, 0)
                send(at.teller, "${ApiPaths.TILL_SESSIONS}/${at.session}/close").expect(200)

                val ended =
                    get(at.maker, "${ApiPaths.TELLER_APPROVALS}?status=EXPIRED")
                        .expect(200)
                        .required("items")
                        .toList()
                        .map { it.id() }
                assertEquals(setOf(waiting, allowed), ended.toSet())
                teller
                    .decide(at.maker, waiting, "approve")
                    .refused(409, "payments.teller_approval_not_pending")
                askToTake(at, "250").refused(409, "payments.till_session_not_open")
            }

        @Test
        fun `a request states a receipt or a payout, and is seen at its own branch only`(): Unit =
            with(requests) {
                val at = counter()
                val payout = teller.payout(at.receiver.payer, at.member, "300")
                listOf(
                    arrayOf<Pair<String, Any?>>("operation" to "RECEIPT", "member_id" to at.member),
                    arrayOf("operation" to "RECEIPT", "payout_id" to payout),
                    arrayOf("operation" to "PAYOUT", "payout_id" to payout, "amount" to "300"),
                    arrayOf("operation" to "PAYOUT"),
                ).forEach {
                    teller
                        .ask(at.receiver, at.session, *it)
                        .refused(422, "payments.teller_approval_invalid")
                }
                val id = askToTake(at, "250").expect(201).id()
                val elsewhere =
                    fixture.payouts.tills.payments
                        .outsider()
                fixture.payouts.tills.payments.grant(
                    at.receiver.tenant,
                    elsewhere,
                    PaymentPermissions.TELLER_APPROVE,
                    branch = at.receiver.otherBranch,
                )
                val stranger = Caller(at.receiver.tenant.id, elsewhere, at.receiver.otherBranch)
                get(stranger, "${ApiPaths.TELLER_APPROVALS}/$id").expect(403)
                val seen = get(stranger, ApiPaths.TELLER_APPROVALS).expect(200)
                assertEquals(0, seen.required("items").size())
                teller.decide(stranger, id, "approve").expect(403)
                get(at.maker, "${ApiPaths.TELLER_APPROVALS}/${uuidV7()}").expect(404)
                teller.decide(at.maker, uuidV7(), "approve").expect(404)
            }

        /** Savings of [amount] owed to the member in cash, as a withdrawal leaves them. */
        private fun savings(
            at: Counter,
            amount: String,
            reference: String,
        ): UUID =
            fixture.payouts
                .owe(
                    at.receiver.payer,
                    at.member,
                    reference,
                    amount,
                    PayoutChannel.CASH,
                    tellerDecides = true,
                ).payoutId

        private fun payouts(
            at: Counter,
            payout: UUID,
            verb: String,
        ) = requests.send(at.maker, "${ApiPaths.PAYOUTS}/$payout/$verb")

        private fun counter(limited: Boolean = true): Counter {
            val receiver = fixture.receiver()
            val at =
                Counter(
                    receiver = receiver,
                    session = teller.open(receiver),
                    member = fixture.payouts.member(receiver.payer, "M-0001"),
                )
            if (!limited) return at
            listOf(
                AuthorityOperationClass.TELLER_RECEIPT,
                AuthorityOperationClass.TELLER_PAYOUT,
            ).forEach { limit(at, receiver.tenant.checker, it, "100") }
            return at
        }

        private fun limit(
            at: Counter,
            person: UUID,
            operation: AuthorityOperationClass,
            amount: String,
        ) = limits.approved(
            LimitRow(
                organisation = at.receiver.tenant.id,
                subject = person,
                subjectType = AuthoritySubjectType.USER,
                operationClass = operation,
                amount = amount,
                from = at.society.today,
                proposedBy = at.receiver.tenant.maker,
                decidedBy = at.receiver.tenant.checker,
            ),
        )

        private fun askToTake(
            at: Counter,
            amount: String,
        ) = teller.ask(
            at.receiver,
            at.session,
            "operation" to "RECEIPT",
            "member_id" to at.member,
            "amount" to amount,
        )

        private fun askToPay(
            at: Counter,
            payout: UUID,
        ) = teller.ask(at.receiver, at.session, "operation" to "PAYOUT", "payout_id" to payout)

        /** Takes [amount] from the member under the slip `S9` with the approval [id]. */
        private fun takeWith(
            at: Counter,
            amount: String,
            id: UUID,
        ) = teller.take(
            at.receiver,
            at.session,
            at.member,
            amount,
            "reference" to "S9",
            "teller_approval_id" to id,
        )

        /** The acts that were refused and recorded as such. */
        private fun refusals(at: Counter): List<String?> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .map { it.action }

        private fun held(at: Counter): String =
            fixture.payouts.tills
                .held(at.society.till)
                .toPlainString()
    }
