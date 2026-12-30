package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.application.approval.PaymentApprovalType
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
 * Full-stack proof of the one list of what waits for a decision in payments: every kind is on it,
 * for who may decide it and where, without the caller's own.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class PaymentApprovalApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private val payouts = PayoutRequests(requests)
        private val teller = TellerRequests(requests, fixture)
        private val limits = AuthorityLimitRows(dsl)

        @Test
        fun `every kind waits for the other person, the teller's first`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val asked = asked(receiver)

                val waiting = items(receiver.payer.checker())
                assertEquals(asked.keys, waiting.map { it.type() }.toSet())
                waiting.forEach { assertEquals(asked[it.type()].toString(), it.text("record_id")) }
                assertEquals(
                    waiting.map { it.text("requested_at") }.sorted(),
                    waiting.map { it.text("requested_at") },
                )
                val transfer = waiting.single { it.type() == PaymentApprovalType.CASH_TRANSFER }
                assertEquals("200.00", transfer.text("amount"))
                assertEquals(receiver.tenant.maker.toString(), transfer.text("requested_by"))

                val teller = tellerAsks(receiver)
                val first = items(receiver.payer.maker()).first()
                assertEquals(PaymentApprovalType.TELLER_APPROVAL, first.type())
                assertEquals(teller.toString(), first.text("record_id"))
                assertEquals("250.00", first.text("amount"))
            }

        @Test
        fun `the counts agree with the list, and one's own are listed apart`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val asked = asked(receiver)
                val others = asked.keys - PaymentApprovalType.PAYOUT

                val counts = counts(receiver.payer.checker())
                assertEquals(asked.size.toLong(), counts.required("total").asLong())
                PaymentApprovalType.entries.forEach { type ->
                    val listed = items(receiver.payer.checker(), "?type=$type")
                    assertEquals(if (type in asked) 1 else 0, listed.size, type.name)
                    assertEquals(
                        listed.size,
                        counts.required("by_type").required(type.name).asInt(),
                        type.name,
                    )
                }

                val own = items(receiver.payer.maker(), "?own=true").map { it.type() }.toSet()
                // Whoever recorded a payment never undoes it, whatever the switches say.
                assertEquals(others - PaymentApprovalType.RECEIPT_REVERSAL, own)
                assertEquals(
                    setOf(PaymentApprovalType.PAYOUT),
                    items(receiver.payer.maker()).map { it.type() }.toSet(),
                )
            }

        @Test
        fun `a branch grant lists that branch, and no kind the whole tenant decides`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                asked(receiver)
                val tenant = receiver.tenant
                val branch = "?branch_id=${receiver.otherBranch}"
                val ofBranch = items(receiver.payer.checker(), "?branch_id=${tenant.branch}")
                assertTrue(ofBranch.any { it.type() == PaymentApprovalType.MEMBER_PAYOUT_ACCOUNT })
                assertTrue(ofBranch.all { it.text("branch_id") == tenant.branch.toString() })
                assertEquals(emptyList(), items(receiver.payer.checker(), branch))
                val here = approver(receiver, tenant.branch)
                val there = approver(receiver, receiver.otherBranch)

                assertEquals(
                    setOf(
                        PaymentApprovalType.CASH_TRANSFER,
                        PaymentApprovalType.PAYOUT,
                        PaymentApprovalType.MEMBER_PAYOUT_ACCOUNT,
                    ),
                    items(here).map { it.type() }.toSet(),
                )
                assertEquals(emptyList(), items(there))
                assertEquals(
                    setOf("CASH_TRANSFER", "TREASURY_TRANSFER", "PAYOUT", "MEMBER_PAYOUT_ACCOUNT"),
                    counts(there).required("by_type").propertyNames().toSet(),
                )
                get(here, "${ApiPaths.PAYMENT_APPROVALS}?type=PAYOUT_BATCH").expect(403)
                val nobody =
                    Caller(
                        tenant.id,
                        fixture.payouts.tills.payments
                            .outsider(),
                    )
                get(nobody, ApiPaths.PAYMENT_APPROVALS).expect(403)
                get(nobody, "${ApiPaths.PAYMENT_APPROVALS}/pending-count").expect(403)
                get(here, "${ApiPaths.PAYMENT_APPROVALS}?size=0").expect(400)
                get(here, "${ApiPaths.PAYMENT_APPROVALS}?type=LOAN").expect(400)
            }

        @Test
        fun `cash its teller decides on waits for nobody here, in the list or the count`(): Unit =
            with(requests) {
                val receiver = fixture.receiver()
                val payer = receiver.payer
                val member = fixture.payouts.member(payer, "M-0001")
                val cash = PayoutChannel.CASH
                fixture.payouts.owe(payer, member, "savings-1", "70", cash, tellerDecides = true)
                fixture.payouts.owe(payer, member, "loan-9", "80", cash)

                val waiting = items(payer.checker(), "?type=PAYOUT")

                assertEquals(listOf("80.00"), waiting.map { it.text("amount") })
                assertEquals(1, counts(payer.checker()).required("total").asInt())
            }

        /** What the maker (a payout: the officer) asks of the checker, one of each kind here. */
        private fun asked(receiver: Receiver): Map<PaymentApprovalType, UUID> =
            with(requests) {
                val payer = receiver.payer
                val society = payer.society
                val member = fixture.payouts.member(payer, "M-0001")
                val bank = receipts.bank(receiver)
                val receipt =
                    receipts
                        .record(receiver, bank, member, "400")
                        .expect(201)
                        .required("receipt")
                        .id()
                val unknown = receipts.unknown(receiver, bank, "90", "reference" to "FT2")
                fixture.payouts.tills.stock(society.vault, "1000")
                fixture.payouts.tills.open(society, society.vault, society.tenant.maker)
                fixture.payouts.owe(payer, member, "loan-9", "70", PayoutChannel.CASH)
                val transfer =
                    mapOf(
                        "from_till_id" to society.vault,
                        "to_till_id" to society.till,
                        "amount" to "200",
                        "reason" to "Change for the counter",
                    )
                val account =
                    mapOf(
                        "code" to "SECOND",
                        "name" to "Second account",
                        "kind" to "BANK",
                        "branch_id" to payer.tenant.branch,
                        "mapping_set_id" to fixture.secondSet(receiver),
                    )
                mapOf(
                    PaymentApprovalType.RECEIPT_REVERSAL to
                        receipts.requestReversal(payer.maker(), receipt).expect(201).id(),
                    PaymentApprovalType.SUSPENSE_RESOLUTION to
                        receipts.resolve(payer.maker(), unknown, member).expect(201).id(),
                    PaymentApprovalType.CASH_TRANSFER to
                        send(payer.maker(), ApiPaths.CASH_TRANSFERS, transfer).expect(201).id(),
                    PaymentApprovalType.MEMBER_PAYOUT_ACCOUNT to
                        payouts.propose(payer, member).expect(201).id(),
                    PaymentApprovalType.SETTLEMENT_ACCOUNT to
                        send(payer.maker(), ApiPaths.SETTLEMENT_ACCOUNTS, account)
                            .expect(201)
                            .id(),
                    PaymentApprovalType.PAYOUT to
                        get(payer.maker(), "${ApiPaths.PAYOUTS}?status=PENDING")
                            .expect(200)
                            .required("items")
                            .single()
                            .id(),
                )
            }

        /** The checker, at their open till, asks to take more than they may alone. */
        private fun tellerAsks(receiver: Receiver): UUID =
            with(requests) {
                val session = teller.open(receiver)
                limits.approved(
                    LimitRow(
                        organisation = receiver.tenant.id,
                        subject = receiver.tenant.checker,
                        subjectType = AuthoritySubjectType.USER,
                        operationClass = AuthorityOperationClass.TELLER_RECEIPT,
                        amount = "100",
                        from = receiver.payer.society.today,
                        proposedBy = receiver.tenant.maker,
                        decidedBy = receiver.tenant.checker,
                    ),
                )
                teller
                    .ask(
                        receiver,
                        session,
                        "operation" to "RECEIPT",
                        "member_id" to fixture.payouts.member(receiver.payer, "M-0002"),
                        "amount" to "250",
                    ).expect(201)
                    .id()
            }

        /** Somebody who may decide cash, payouts and payout accounts at [branch] only. */
        private fun approver(
            receiver: Receiver,
            branch: UUID,
        ): Caller {
            val payments = fixture.payouts.tills.payments
            val person = payments.outsider()
            payments.grant(
                receiver.tenant,
                person,
                PaymentPermissions.TRANSFER_APPROVE,
                PaymentPermissions.PAYOUT_APPROVE,
                PaymentPermissions.PAYOUT_ACCOUNT_APPROVE,
                branch = branch,
            )
            return Caller(receiver.tenant.id, person, branch)
        }

        private fun items(
            caller: Caller,
            query: String = "",
        ): List<JsonNode> =
            with(requests) {
                get(caller, ApiPaths.PAYMENT_APPROVALS + query)
                    .expect(200)
                    .required("items")
                    .toList()
            }

        private fun counts(caller: Caller): JsonNode =
            with(requests) {
                get(caller, "${ApiPaths.PAYMENT_APPROVALS}/pending-count").expect(200)
            }

        private fun JsonNode.type() = PaymentApprovalType.valueOf(text("type"))
    }
