package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqReconciliationPersonalData
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Money that went and came back, and records a person matches by hand (#579, ADR 0067 M9, M13):
 * each is booked once, seen by the right person, and still missed when no statement shows it.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class StatementOddCasesIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val owner: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private val payouts = PayoutRequests(requests)
        private val statements = StatementRequests(requests, context)

        @Test
        fun `money sent back before the statement came is not booked again`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = statements.bank(at)
                val item = receipts.unknown(at, bank, "50", "reference" to "ODD1")
                val refund =
                    arrayOf("kind" to "REFUND", "member_id" to null, "refund_reference" to "RV1")
                val asked = receipts.resolve(at.payer.maker(), item, null, *refund)
                val id = asked.expect(201).id()
                receipts.decideSuspense(at.payer.checker(), id, "approve").expect(200)

                val lines = arrayOf(line("ODD1", "50.00"), line("RV1", "50.00", type = "DR"))
                val import = statements.import(at, bank, *lines)

                assertEquals(
                    mapOf("ODD1" to "MATCHED", "RV1" to "MATCHED"),
                    statements.statuses(at.payer.maker(), import),
                )
                assertEquals(1, dsl.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id)))
                assertEquals("0", balance(at, at.payer.bank))
                assertEquals("0", balance(at, at.suspense))
            }

        @Test
        fun `a payout that came back is no payment by the member it was for`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = payingBank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                fixture.payouts.member(at.payer, "M-0002")
                val (payout, _) = paid(at, bank, member)
                val failure = mapOf("failure_code" to "REJECTED")
                payouts.payout(at.payer.maker(), payout, "fail", failure).expect(200)

                val import =
                    statements.import(
                        at,
                        bank,
                        line("RET9", "40.00", member = "M-0001"),
                        line("DEP1", "40.00", member = "M-0002"),
                    )

                assertEquals(
                    mapOf("RET9" to "UNMATCHED", "DEP1" to "CREATED_RECEIPT"),
                    statements.statuses(at.payer.maker(), import),
                )
                val open = statements.exceptions(at.payer.maker()).map { it.text("reason") }
                assertEquals("UNEXPLAINED_IN", open.single { it != "NOT_ON_STATEMENT" })
            }

        @Test
        fun `money the size of a transfer on its way waits, whoever the line names`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = statements.bank(at)
                fixture.payouts.member(at.payer, "M-0001")
                receipts.record(at, bank, null, "10", "reference" to "OLD").expect(201)
                onItsWay(at, bank, "40")

                val import =
                    statements.import(
                        at,
                        bank,
                        line("OLD", "10.00"),
                        line("DEP1", "40.00", member = "M-0001"),
                    )

                assertEquals(
                    mapOf("OLD" to "MATCHED", "DEP1" to "UNMATCHED"),
                    statements.statuses(at.payer.maker(), import),
                )
            }

        @Test
        fun `whoever asked for a payout may not say that a line is it`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = payingBank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                val (payout, batch) = paid(at, bank, member)
                val asker = third(at)
                owner
                    .ownerDsl
                    .update(PAYOUT_INSTRUCTION)
                    .set(PAYOUT_INSTRUCTION.PROPOSED_BY, asker.user)
                    .where(PAYOUT_INSTRUCTION.ID.eq(payout))
                    .execute()
                val exception = unexplainedOut(at, bank)

                listOf("PAYOUT" to payout, "PAYOUT_BATCH" to batch).forEach { (kind, id) ->
                    val record = mapOf("kind" to kind, "record_id" to id)
                    statements
                        .resolve(asker, exception, "MATCHED", "record" to record)
                        .refused(403, "payments.reconciliation_not_independent")
                }
                val record = mapOf("kind" to "PAYOUT", "record_id" to payout)
                val settled =
                    statements
                        .resolve(third(at), exception, "MATCHED", "record" to record)
                        .expect(200)
                assertEquals("false", settled.text("independence_waived"))
            }

        @Test
        fun `what was written of a file is exported to its only member, and erased`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = payingBank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                val (_, batch) = paid(at, bank, member)
                val exception = unexplainedOut(at, bank)
                val record = mapOf("kind" to "PAYOUT_BATCH", "record_id" to batch)
                statements
                    .resolve(third(at), exception, "MATCHED", "record" to record)
                    .expect(200)

                assertEquals(listOf(StatementRequests.NOTE), notes(at, member))
                val data = context.getBean(JooqReconciliationPersonalData::class.java)
                context.getBean(TransactionTemplate::class.java).executeWithoutResult {
                    data.erase(at.tenant.id, member, at.tenant.maker)
                }
                assertEquals(
                    "[erased]",
                    dsl
                        .fetchSingle(
                            RECONCILIATION_EXCEPTION,
                            RECONCILIATION_EXCEPTION.ID.eq(exception),
                        ).resolutionNote,
                )
            }

        @Test
        fun `a note about a file of several members is given to none of them`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = payingBank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                val other = fixture.payouts.member(at.payer, "M-0002")
                payouts.account(at.payer, other)
                fixture.payouts.owe(at.payer, other, "LOAN-2", "40")
                val (_, batch) = paid(at, bank, member)
                val exception = unexplainedOut(at, bank, "80.00")
                val record = mapOf("kind" to "PAYOUT_BATCH", "record_id" to batch)
                statements
                    .resolve(third(at), exception, "MATCHED", "record" to record)
                    .expect(200)

                assertEquals(emptyList(), notes(at, member))
                assertEquals(emptyList(), notes(at, other))
            }

        @Test
        fun `a receipt whose line turned out to be another one is still missed`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = statements.bank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                receipts.record(at, bank, member, "50").expect(201)
                val other =
                    receipts
                        .record(at, bank, member, "60", "reference" to "FT2")
                        .expect(201)
                        .required("receipt")
                        .id()
                statements.import(at, bank, line("FT1", "60.00"))
                val differs =
                    statements
                        .exceptions(at.payer.maker())
                        .single { it.text("reason") == "AMOUNT_DIFFERS" }
                val record = mapOf("kind" to "RECEIPT", "record_id" to other)
                statements
                    .resolve(third(at), differs.id(), "MATCHED", "record" to record)
                    .expect(200)

                statements.import(at, bank, line("A1", "10.00"))

                val missed = statements.exceptions(at.payer.maker())
                assertEquals(
                    listOf("NOT_ON_STATEMENT" to differs.text("record_id")),
                    missed.map { it.text("reason") to it.text("record_id") },
                )
            }

        private fun payingBank(at: Receiver): UUID =
            statements.bank(at, "payout_profile_id" to payouts.fileProfile(at.payer))

        /** Pays 40 to [member] in a file with whatever else waits: the payout and its batch. */
        private fun paid(
            at: Receiver,
            bank: UUID,
            member: UUID,
        ): Pair<UUID, UUID> =
            with(requests) {
                payouts.account(at.payer, member)
                val payout = fixture.payouts.owe(at.payer, member, "LOAN-1", "40").payoutId
                val batch = payouts.prepare(at.payer, bank).expect(201).id()
                payouts.batch(at.payer.checker(), batch, "approve").expect(200)
                context
                    .getBean(IssuePayoutBatchJobRequestHandler::class.java)
                    .run(IssuePayoutBatchJobRequest(at.tenant.id, batch))
                payouts.batch(at.payer.maker(), batch, "export").expect(200)
                payout to batch
            }

        /** An exception about [amount] that left under a reference nobody knows. */
        private fun unexplainedOut(
            at: Receiver,
            bank: UUID,
            amount: String = "40.00",
        ): UUID {
            statements.import(at, bank, line("B77", amount, type = "DR"))
            return with(requests) {
                statements
                    .exceptions(at.payer.maker())
                    .single { it.text("reason") == "UNEXPLAINED_OUT" }
                    .id()
            }
        }

        /** Plants a transfer of [amount] that was sent to [bank]. */
        private fun onItsWay(
            at: Receiver,
            bank: UUID,
            amount: String,
        ) {
            val now = OffsetDateTime.now()
            val journal =
                dsl
                    .selectFrom(JOURNAL_ENTRY)
                    .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id))
                    .fetch()
                    .first()
                    .id
            dsl
                .insertInto(CASH_TRANSFER)
                .set(CASH_TRANSFER.ORGANISATION_ID, at.tenant.id)
                .set(CASH_TRANSFER.FROM_TILL_ID, at.payer.society.vault)
                .set(CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID, bank)
                .set(CASH_TRANSFER.AMOUNT, BigDecimal(amount))
                .set(CASH_TRANSFER.EXPECTED_ON, at.payer.society.today)
                .set(CASH_TRANSFER.STATUS, "SENT")
                .set(CASH_TRANSFER.SENT_JOURNAL_ID, journal)
                .set(CASH_TRANSFER.PROPOSED_BY, at.tenant.maker)
                .set(CASH_TRANSFER.PROPOSED_AT, now)
                .set(CASH_TRANSFER.DECIDED_BY, at.tenant.checker)
                .set(CASH_TRANSFER.DECIDED_AT, now)
                .set(CASH_TRANSFER.CREATED_AT, now)
                .set(CASH_TRANSFER.UPDATED_AT, now)
                .execute()
        }

        private fun notes(
            at: Receiver,
            member: UUID,
        ): List<String> =
            TenantDataScope.within(at.tenant.id) {
                context
                    .getBean(JooqReconciliationPersonalData::class.java)
                    .of(at.tenant.id, member)
                    .flatMap { it.notes }
            }

        /** Somebody who had no part in anything yet. */
        private fun third(at: Receiver): Caller {
            val people = fixture.payouts.tills.payments
            val person = people.outsider()
            people.grant(at.tenant, person, PaymentPermissions.RECONCILIATION_RESOLVE)
            return Caller(at.tenant.id, person, at.tenant.branch)
        }

        private fun balance(
            at: Receiver,
            account: UUID,
        ): String = fixture.payouts.balance(at.payer, account).toPlainString()
    }
