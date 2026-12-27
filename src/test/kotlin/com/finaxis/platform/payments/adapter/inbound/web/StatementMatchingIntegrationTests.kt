package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.reconciliation.MatchingRun
import com.finaxis.platform.payments.application.reconciliation.StatementLineMatching
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What matching a statement does (#579, ADR 0067 M9): a payment a person recorded is found and
 * never taken twice, money nobody recorded is credited or waits, and a repeat changes nothing.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class StatementMatchingIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private val payouts = PayoutRequests(requests)
        private val statements = StatementRequests(requests, context)

        @Test
        fun `a line that shows a recorded receipt never takes the money again`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            with(requests) {
                receipts.record(at, bank, member, "50").expect(201)
                val first = line("FT1", "50.00", member = "M-0001", balance = "50.00")
                val import = statements.import(at, bank, first)
                assertEquals(mapOf("FT1" to "MATCHED"), statements.statuses(at.maker(), import))
                assertEquals("MATCHED", statements.status(at.maker(), import))
                statements.match(at, import)
                assertEquals(1, receiptsOf(at))
                assertEquals("50", balance(at, at.payer.bank))
                assertEquals(emptyList(), statements.exceptions(at.maker()))
            }
        }

        @Test
        fun `money nobody recorded goes to the member it names, or waits in suspense`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            val import =
                statements.import(
                    at,
                    bank,
                    line("A1", "30.00", member = "m-0001"),
                    line("A2", "20.00", member = "M-9999"),
                    line("A3", "10.00", balance = "60.00"),
                )
            val created = listOf("A1", "A2", "A3").associateWith { "CREATED_RECEIPT" }
            assertEquals(created, statements.statuses(at.maker(), import))
            assertEquals("MATCHED", statements.status(at.maker(), import))
            // What the member owes nothing for is held for them.
            assertEquals("-30", balance(at, at.held))
            assertEquals("-30", balance(at, at.suspense))
            val stored = dsl.selectFrom(RECEIPT).where(RECEIPT.ORGANISATION_ID.eq(at.tenant.id))
            assertEquals(
                mapOf<String?, UUID?>("A1" to member, "A2" to null, "A3" to null),
                stored.associate { it.externalReference to it.memberId },
            )
            assertEquals(setOf<String?>("STATEMENT"), stored.map { it.source }.toSet())
            assertEquals(emptyList(), statements.exceptions(at.maker()))
        }

        @Test
        fun `a payout is confirmed by the line that shows it, and a charge is an exception`() {
            val at = fixture.receiver()
            val bank =
                statements.bank(at, "payout_profile_id" to payouts.fileProfile(at.payer))
            val member = fixture.payouts.member(at.payer, "M-0001")
            payouts.account(at.payer, member)
            val payout = fixture.payouts.owe(at.payer, member, "LOAN-1", "40")
            with(requests) {
                val batch = payouts.prepare(at.payer, bank).expect(201).id()
                payouts.batch(at.payer.checker(), batch, "approve").expect(200)
                issue(at.payer, batch)
                val number = payout.payoutNumber
                val import =
                    statements.import(
                        at,
                        bank,
                        line(number, "40.00", type = "DR"),
                        line("FEE", "5.00", type = "DR"),
                    )
                assertEquals(
                    mapOf(number to "MATCHED", "FEE" to "UNMATCHED"),
                    statements.statuses(at.maker(), import),
                )
                // Every line was compared; the charge waits for a person as an exception.
                assertEquals("MATCHED", statements.status(at.maker(), import))
                val paid = get(at.maker(), "${ApiPaths.PAYOUTS}/${payout.payoutId}").expect(200)
                assertTrue("CONFIRMED" in paid.toString())
                val open = statements.exceptions(at.maker()).single()
                assertEquals("UNEXPLAINED_OUT", open.text("reason"))
            }
        }

        @Test
        fun `nothing is matched while the day is closed, and a person may ask again`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            day(at, "CLOSED")
            val import = statements.import(at, bank, line("A1", "30.00"))
            assertEquals(mapOf("A1" to "UNMATCHED"), statements.statuses(at.maker(), import))
            assertEquals(0, receiptsOf(at))
            day(at, "OPEN")
            with(requests) {
                val match = "${ApiPaths.STATEMENT_IMPORTS}/$import/match"
                send(at.maker(), match).expect(200)
                statements.match(at, import)
                assertEquals("MATCHED", statements.status(at.maker(), import))
                assertEquals(1, receiptsOf(at))
                send(at.maker(), match).refused(409, "payments.statement_not_waiting")
            }
        }

        @Test
        fun `a line and the receipt of its money are written together, or not at all`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            day(at, "CLOSED")
            val import = statements.import(at, bank, line("A1", "30.00"))
            day(at, "OPEN")
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    matchLine(at, bank, import) { error("The last step failed.") }
                }
            }
            // The money, and what waits in suspense.
            val written = mapOf("journal_entry" to 2L, "receipt" to 1L, "matched line" to 1L)
            atomicity(at).assertLeavesNoTrace(written) { matchLine(at, bank, import) }
            atomicity(at).assertLeavesNoTrace(emptyMap()) { matchLine(at, bank, import) }
        }

        /** Matches the one line of [import] in a posting transaction of its own, then [last]. */
        private fun matchLine(
            at: Receiver,
            bank: UUID,
            import: UUID,
            last: () -> Unit = {},
        ) {
            val organisation = at.tenant.id
            val account = checkNotNull(bean<SettlementAccountStore>().find(organisation, bank))
            val line =
                dsl
                    .selectFrom(STATEMENT_LINE)
                    .where(STATEMENT_LINE.STATEMENT_IMPORT_ID.eq(import))
                    .fetchSingle()
                    .id!!
            val run =
                MatchingRun(
                    account = account,
                    today = at.payer.society.today,
                    actor = PaymentActor(at.tenant.maker, organisation),
                    from = null,
                )
            TenantDataScope.within(organisation) {
                actingFor(organisation, at.tenant.maker, account.branchId) {
                    bean<PostingTransactions>().run("Matching a line") {
                        bean<StatementLineMatching>().match(run, line, credit = true)
                        last()
                    }
                }
            }
        }

        private fun atomicity(at: Receiver) =
            FinancialTransactionAtomicityFixture(
                dsl,
                bean<PlatformTransactionManager>(),
                listOf(
                    AtomicityProbe("journal_entry") {
                        val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id)
                        it.fetchCount(JOURNAL_ENTRY, own).toLong()
                    },
                    AtomicityProbe("receipt") {
                        it.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id)).toLong()
                    },
                    AtomicityProbe("matched line") {
                        val own = STATEMENT_LINE.ORGANISATION_ID.eq(at.tenant.id)
                        val matched = STATEMENT_LINE.RECEIPT_ID.isNotNull
                        it.fetchCount(STATEMENT_LINE, own.and(matched)).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

        private fun Receiver.maker() = payer.maker()

        private fun day(
            at: Receiver,
            status: String,
        ) = dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.STATUS, status)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(at.tenant.id))
            .execute()

        private fun receiptsOf(at: Receiver): Int =
            dsl.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id))

        private fun balance(
            at: Receiver,
            account: UUID,
        ): String = fixture.payouts.balance(at.payer, account).toPlainString()

        /** Does what the job does once the batch [id] is approved. */
        private fun issue(
            payer: Payer,
            id: UUID,
        ) = context
            .getBean(IssuePayoutBatchJobRequestHandler::class.java)
            .run(IssuePayoutBatchJobRequest(payer.tenant.id, id))
    }
