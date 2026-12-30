package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.RECEIPT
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
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of receipts (#573, ADR 0067 M3, M5 to M7): money is recorded once for each
 * reference, pays what the member owes in the branch that is owed, is held when nothing takes it,
 * and is undone as a whole by a second person.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class ReceiptApiIntegrationTests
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

        /** A society with a bank account and one member. */
        private data class Setting(
            val receiver: Receiver,
            val bank: UUID,
            val member: UUID,
        ) {
            val maker = receiver.payer.maker()
            val checker = receiver.payer.checker()
        }

        @Test
        fun `money pays what is owed in the usual order and the rest is held`() =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.DEPOSIT, "300")
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "500")
                val receipt =
                    receipts
                        .record(
                            at.receiver,
                            at.bank,
                            at.member,
                            "1000",
                            "payer_reference" to "Asha",
                        ).expect(201)
                assertEquals("R00000001", receipt.required("receipt").text("receipt_number"))
                assertEquals("PRIORITY", receipt.required("receipt").text("split_by"))
                assertEquals(
                    listOf("LOAN 500.00", "DEPOSIT 300.00", "HELD 200.00"),
                    receipt.parts(),
                )
                assertBalances(at, bank = "1000", clearing = "0", held = "-200", income = "-800")
                assertEquals("200.00", heldAt(at, at.receiver.tenant.branch))

                val read =
                    get(
                        at.checker,
                        "${ApiPaths.RECEIPTS}/${receipt.receiptId()}",
                    ).expect(200)
                assertEquals("Asha", read.text("payer_reference"))
                assertEquals(3, read.required("parts").size())
                assertEquals(1, audited(at, "receipt.record"))
            }

        @Test
        fun `a stated split is applied as it is, and one that does not fit is refused whole`() =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "500")
                val stated = split(Triple("LOAN", "LOAN-1", "300"), held = "100")
                receipts
                    .record(at.receiver, at.bank, at.member, "401", "split" to stated)
                    .refused(422, "payments.split_total_mismatch")
                fixture.product(ObligationType.LOAN).refusing += at.member
                receipts
                    .record(at.receiver, at.bank, at.member, "400", "split" to stated)
                    .refused(409, "payments.receipt_part_declined")
                assertEquals(0, stored(at))
                assertBalances(at, bank = "0", clearing = "0", held = "0", income = "0")

                fixture.product(ObligationType.LOAN).refusing -= at.member
                val receipt =
                    receipts
                        .record(at.receiver, at.bank, at.member, "400", "split" to stated)
                        .expect(201)
                assertEquals("EXPLICIT", receipt.required("receipt").text("split_by"))
                assertEquals(listOf("LOAN 300.00", "HELD 100.00"), receipt.parts())
            }

        @Test
        fun `what a product declines is held when the by-laws made the split`() {
            val at = setting()
            fixture.owes(at.receiver, at.member, ObligationType.LOAN, "500")
            fixture.product(ObligationType.LOAN).refusing += at.member
            val receipt =
                with(requests) {
                    receipts.record(at.receiver, at.bank, at.member, "400").expect(201)
                }
            assertEquals(listOf("HELD 400.00"), receipt.parts())
            assertBalances(at, bank = "400", clearing = "0", held = "-400", income = "0")
        }

        @Test
        fun `a reference is recorded once, and other facts under it are refused`() =
            with(requests) {
                val at = setting()
                val first = receipts.record(at.receiver, at.bank, at.member, "400").expect(201)
                val again =
                    receipts
                        .record(at.receiver, at.bank, at.member, "400.00", "reference" to " ft1 ")
                        .expect(201)
                assertEquals(first.receiptId(), again.receiptId())
                receipts
                    .record(at.receiver, at.bank, at.member, "401")
                    .refused(409, CONFLICT)
                receipts
                    .record(at.receiver, at.bank, at.member, "400", "split" to split(held = "400"))
                    .refused(409, CONFLICT)
                assertEquals(1, stored(at))
                assertBalances(at, bank = "400", clearing = "0", held = "-400", income = "0")

                val other =
                    receipts.bank(
                        at.receiver,
                        "code" to "SECOND",
                        "mapping_set_id" to fixture.secondSet(at.receiver),
                    )
                receipts.record(at.receiver, other, at.member, "400").expect(201)
                assertEquals(2, stored(at))
            }

        @Test
        fun `money for another branch clears in both and is held where it came`() {
            val at = setting()
            fixture.owes(
                at.receiver,
                at.member,
                ObligationType.LOAN,
                "300",
                branch = at.receiver.otherBranch,
            )
            val receipt =
                with(requests) {
                    receipts.record(at.receiver, at.bank, at.member, "500").expect(201)
                }
            assertEquals(listOf("LOAN 300.00", "HELD 200.00"), receipt.parts())
            val loan = receipt.required("parts").first()
            assertEquals(at.receiver.otherBranch.toString(), loan.text("branch_id"))
            assertTrue(!loan.required("clearing_journal_id").isNull)
            assertBalances(at, bank = "500", clearing = "0", held = "-200", income = "-300")

            undo(at, receipt.receiptId())
            assertBalances(at, bank = "0", clearing = "0", held = "0", income = "0")
        }

        @Test
        fun `a receipt needs a real amount, day, reference, member and account`() =
            with(requests) {
                val at = setting()
                val today = at.receiver.payer.society.today
                val late = today.plusDays(1).format(DAY)
                listOf(
                    ("amount" to "0") to "payments.amount_invalid",
                    ("amount" to "1.005") to "payments.amount_invalid",
                    ("reference" to " ") to "payments.receipt_reference_invalid",
                    ("reference" to "9".repeat(101)) to "payments.receipt_reference_invalid",
                    ("payer_reference" to " ") to "payments.receipt_payer_reference_invalid",
                    ("value_date" to late) to "payments.receipt_value_date_invalid",
                ).forEach { (change, code) ->
                    receipts.record(at.receiver, at.bank, at.member, "5", change).refused(422, code)
                }
                receipts.record(at.receiver, at.bank, uuidV7(), "5").expect(404)
                receipts.record(at.receiver, uuidV7(), at.member, "5").expect(404)
                val earlier = today.minusDays(3).format(DAY)
                val receipt =
                    receipts
                        .record(at.receiver, at.bank, at.member, "5", "value_date" to earlier)
                        .expect(201)
                        .required("receipt")
                assertEquals(earlier, receipt.text("value_date"))
                assertEquals(today.format(DAY), receipt.text("business_date"))
            }

        @Test
        fun `an account that clears elsewhere takes no receipt`() {
            val at = setting()
            val other =
                receipts.bank(
                    at.receiver,
                    "code" to "OLD",
                    "mapping_set_id" to
                        fixture.payouts.tills.payments
                            .settlementSet(at.receiver.tenant, "1018"),
                )
            with(requests) {
                receipts
                    .record(at.receiver, other, at.member, "5")
                    .refused(409, "payments.clearing_not_designated")
            }
        }

        @Test
        fun `held money pays what is owed later, once, and never more than is owed or held`() =
            with(requests) {
                val at = setting()
                receipts.record(at.receiver, at.bank, at.member, "400").expect(201)

                fun apply(
                    amount: String,
                    vararg changes: Pair<String, Any?>,
                ) = receipts.useHeld(at.maker, at.member, "applications", amount, *changes)
                apply("100").refused(409, NOT_APPLIED)
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                apply("401").refused(409, INSUFFICIENT)
                val elsewhere =
                    fixture.payouts.tills.payments
                        .tenant()
                        .branch
                apply("300", "branch_id" to elsewhere).refused(409, INSUFFICIENT)
                apply("350").refused(409, NOT_APPLIED)
                val applied = apply("300").expect(201)
                assertEquals("INTERNAL", applied.required("receipt").text("channel"))
                assertEquals(listOf("LOAN 300.00"), applied.parts())
                assertEquals(applied.receiptId(), apply("300").expect(201).receiptId())
                assertBalances(at, bank = "400", clearing = "0", held = "-100", income = "-300")
                assertEquals("100.00", heldAt(at, at.receiver.tenant.branch))

                undo(at, applied.receiptId())
                assertEquals("400.00", heldAt(at, at.receiver.tenant.branch))
                assertBalances(at, bank = "400", clearing = "0", held = "-400", income = "0")
            }

        @Test
        fun `held money is paid back as a payout, and is owed again when that is called off`() =
            with(requests) {
                val at = setting()
                receipts.record(at.receiver, at.bank, at.member, "400").expect(201)

                fun payBack(amount: String) =
                    receipts.useHeld(at.maker, at.member, "payouts", amount)
                payBack("401").refused(409, INSUFFICIENT)
                val elsewhere =
                    fixture.payouts.tills.payments
                        .tenant()
                        .branch
                receipts
                    .useHeld(at.maker, at.member, "payouts", "150", "branch_id" to elsewhere)
                    .refused(409, INSUFFICIENT)
                val payout = payBack("150").expect(201)
                assertEquals("CASH", payout.text("channel"))
                assertEquals(payout.id(), payBack("150").expect(201).id())
                payBack("151").refused(409, "payments.payout_source_conflict")
                assertEquals("250.00", heldAt(at, at.receiver.tenant.branch))
                assertBalances(at, bank = "400", clearing = "0", held = "-250", income = "0")

                PayoutRequests(requests)
                    .payout(at.checker, payout.id(), "cancel", mapOf("reason" to "Not wanted"))
                    .expect(200)
                assertEquals("400.00", heldAt(at, at.receiver.tenant.branch))
                assertBalances(at, bank = "400", clearing = "0", held = "-400", income = "0")
            }

        @Test
        fun `a second person undoes a receipt with everything it paid`() =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val id =
                    receipts
                        .record(
                            at.receiver,
                            at.bank,
                            at.member,
                            "400",
                        ).expect(201)
                        .receiptId()
                receipts
                    .requestReversal(at.maker, id, " ")
                    .refused(422, "payments.reason_required")
                val first = receipts.requestReversal(at.maker, id).expect(201).id()
                receipts
                    .requestReversal(at.checker, id)
                    .refused(409, "payments.receipt_reversal_already_requested")
                receipts.decide(at.maker, first, "approve").refused(403, SELF)
                receipts.decide(at.maker, first, "reject", "No").refused(403, SELF)
                receipts
                    .decide(at.checker, first, "withdraw")
                    .refused(403, "payments.receipt_reversal_not_requester")
                assertEquals(3, denied(at))
                receipts.decide(at.checker, first, "reject", "It is right").expect(200)
                val second = receipts.requestReversal(at.maker, id).expect(201).id()
                receipts.decide(at.maker, second, "withdraw").expect(200)

                val third = receipts.requestReversal(at.maker, id).expect(201).id()
                val done = receipts.decide(at.checker, third, "approve").expect(200)
                assertEquals("APPROVED", done.text("status"))
                assertEquals("REVERSED", done.text("outcome"))
                receipts.decide(at.checker, third, "approve").refused(409, NOT_PENDING)
                val read = get(at.maker, "${ApiPaths.RECEIPTS}/$id").expect(200)
                assertEquals("REVERSED", read.required("receipt").text("status"))
                assertTrue(
                    read.required("parts").all { !it.required("reversal_journal_id").isNull },
                )
                assertBalances(at, bank = "0", clearing = "0", held = "0", income = "0")
                receipts
                    .requestReversal(at.maker, id)
                    .refused(409, "payments.receipt_wrong_status")
                val list =
                    get(
                        at.maker,
                        "${ApiPaths.RECEIPT_REVERSALS}?status=APPROVED",
                    ).expect(200)
                assertEquals(listOf(third), list.required("items").toList().map { it.id() })
                val asked = { receipt: UUID ->
                    get(at.maker, "${ApiPaths.RECEIPT_REVERSALS}?receipt_id=$receipt")
                        .expect(200)
                        .required("items")
                        .toList()
                        .map { it.id() }
                }
                assertEquals(third, asked(id).first())
                assertEquals(emptyList(), asked(UUID.randomUUID()))
            }

        @Test
        fun `a receipt whose held money was used is not undone`() =
            with(requests) {
                val at = setting()
                val id =
                    receipts
                        .record(
                            at.receiver,
                            at.bank,
                            at.member,
                            "400",
                        ).expect(201)
                        .receiptId()
                receipts.useHeld(at.maker, at.member, "payouts", "150").expect(201)
                val request = receipts.requestReversal(at.maker, id).expect(201).id()
                receipts.decide(at.checker, request, "approve").refused(409, INSUFFICIENT)
                assertEquals("250.00", heldAt(at, at.receiver.tenant.branch))
            }

        @Test
        fun `whoever recorded a receipt never undoes it, even without a second person`() =
            with(requests) {
                val at = setting()
                fixture.payouts.tills.payments.switchOff(
                    at.receiver.tenant,
                    "require_maker_checker_for_receipt_reversals",
                )
                val id =
                    receipts
                        .record(
                            at.receiver,
                            at.bank,
                            at.member,
                            "400",
                        ).expect(201)
                        .receiptId()
                val own = receipts.requestReversal(at.maker, id).expect(201).id()
                receipts.decide(at.maker, own, "approve").expect(403)
                receipts.decide(at.maker, own, "withdraw").expect(200)
                val theirs = receipts.requestReversal(at.checker, id).expect(201).id()
                val done = receipts.decide(at.checker, theirs, "approve").expect(200)
                assertEquals("true", done.text("self_approved"))
            }

        @Test
        fun `a branch-scoped person sees and records only what is their branch's`(): Unit =
            with(requests) {
                val at = setting()
                val tenant = at.receiver.tenant
                val id =
                    receipts
                        .record(
                            at.receiver,
                            at.bank,
                            at.member,
                            "400",
                        ).expect(201)
                        .receiptId()
                val person =
                    fixture.payouts.tills.payments
                        .outsider()
                fixture.payouts.tills.payments.grant(
                    tenant,
                    person,
                    PaymentPermissions.RECEIPT_RECORD,
                    PaymentPermissions.RECEIPT_REVERSAL_REQUEST,
                    branch = at.receiver.otherBranch,
                )
                val caller = Caller(tenant.id, person, at.receiver.otherBranch)
                assertEquals("0", get(caller, ApiPaths.RECEIPTS).expect(200).total())
                get(caller, "${ApiPaths.RECEIPTS}?branch_id=${tenant.branch}").expect(403)
                get(caller, "${ApiPaths.RECEIPTS}/$id").expect(403)
                receipts.requestReversal(caller, id).expect(403)
                get(caller, heldMoney(at.member)).expect(403)
                get(at.maker, heldMoney(uuidV7())).expect(404)
                receipts
                    .useHeld(
                        caller,
                        at.member,
                        "applications",
                        "1",
                        "branch_id" to tenant.branch,
                    ).expect(403)
                val nobody =
                    Caller(
                        tenant.id,
                        fixture.payouts.tills.payments
                            .outsider(),
                    )
                get(nobody, ApiPaths.RECEIPTS).expect(403)
            }

        @Test
        fun `receipts are found by day, member, account, channel and status`(): Unit =
            with(requests) {
                val at = setting()
                receipts.record(at.receiver, at.bank, at.member, "400").expect(201)
                val today = at.receiver.payer.society.today
                val day = today.format(DAY)
                listOf(
                    "from=$day&to=$day" to "1",
                    "from=${today.plusDays(1).format(DAY)}" to "0",
                    "to=${today.minusDays(1).format(DAY)}" to "0",
                    "member_id=${at.member}&channel=BANK&status=ALLOCATED" to "1",
                    "member_id=${uuidV7()}" to "0",
                    "settlement_account_id=${at.bank}" to "1",
                    "channel=MOBILE_MONEY" to "0",
                    "status=REVERSED" to "0",
                ).forEach { (query, count) ->
                    assertEquals(
                        count,
                        get(at.maker, "${ApiPaths.RECEIPTS}?$query").expect(200).total(),
                        query,
                    )
                }
                get(at.maker, "${ApiPaths.RECEIPTS}?from=2026-01-01").expect(400)
                get(at.maker, "${ApiPaths.RECEIPTS}?size=1000").expect(400)
            }

        private fun setting(): Setting {
            val receiver = fixture.receiver()
            return Setting(
                receiver,
                receipts.bank(receiver),
                fixture.payouts.member(receiver.payer, "M-0001"),
            )
        }

        private fun undo(
            at: Setting,
            receipt: UUID,
        ) = with(requests) {
            val id = receipts.requestReversal(at.maker, receipt).expect(201).id()
            receipts.decide(at.checker, id, "approve").expect(200)
        }

        private fun heldAt(
            at: Setting,
            branch: UUID,
        ): String =
            with(requests) {
                get(at.maker, heldMoney(at.member))
                    .expect(200)
                    .branches()
                    .single { it.text("branch_id") == branch.toString() }
                    .text("amount")
            }

        private fun assertBalances(
            at: Setting,
            bank: String,
            clearing: String,
            held: String,
            income: String,
        ) {
            val receiver = at.receiver
            assertEquals(
                listOf(bank, clearing, held, income),
                listOf(
                    receiver.payer.bank,
                    receiver.clearing,
                    receiver.held,
                    receiver.income,
                ).map { fixture.payouts.balance(receiver.payer, it).toPlainString() },
            )
        }

        private fun stored(at: Setting): Int =
            dsl.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.receiver.tenant.id))

        private fun audited(
            at: Setting,
            action: String,
        ): Int = events(at, "SUCCESS", action)

        private fun denied(at: Setting): Int = events(at, "DENIED", "receipt.%")

        private fun events(
            at: Setting,
            outcome: String,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(at.receiver.tenant.id)
                    .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                    .and(AUDIT_EVENT.ACTION.like(action)),
            )

        private fun JsonNode.receiptId(): UUID = required("receipt").id()

        private fun JsonNode.parts(): List<String> =
            required("parts").toList().map { "${it.text("type")} ${it.text("amount")}" }

        private fun JsonNode.branches(): List<JsonNode> = required("branches").toList()

        private fun JsonNode.total(): String = required("page").text("total_items")

        private companion object {
            val DAY: DateTimeFormatter =
                DateTimeFormatter
                    .ofPattern("dd-MM-yyyy")
            const val CONFLICT = "payments.receipt_reference_conflict"
            const val INSUFFICIENT = "payments.held_money_insufficient"
            const val NOT_APPLIED = "payments.held_money_not_applied"
            const val NOT_PENDING = "payments.receipt_reversal_not_pending"
            const val SELF = "payments.receipt_reversal_self_decision"
        }
    }
