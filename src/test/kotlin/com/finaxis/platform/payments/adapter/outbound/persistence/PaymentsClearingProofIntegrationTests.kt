package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.payments.ChequeFixture
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.ChequeRequests
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests
import com.finaxis.platform.payments.adapter.inbound.web.ReceiptRequests
import com.finaxis.platform.payments.adapter.inbound.web.checker
import com.finaxis.platform.payments.adapter.inbound.web.id
import com.finaxis.platform.payments.adapter.inbound.web.maker
import org.jooq.DSLContext
import org.jooq.Field
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The payments clearing proof (#573): the query an operator is handed and the count of the daily
 * sweep say the same of a sound tenant and of each violation, planted as the schema's owner.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList") // What Spring hands the test.
class PaymentsClearingProofIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
        private val sweep: JournalIntegrityScheduledProof,
        private val proof: JooqPaymentsClearingProof,
        private val database: IsolatedPostgresDatabase,
        private val jdbc: NamedParameterJdbcTemplate,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private lateinit var planted: UUID

        @Test
        fun `receipts, transfers between branches, payouts and what is undone leave it sound`() {
            val at = fixture.receiver()
            receive(at)
            assertEquals(emptyList(), findings(at))
            assertEquals(0, sweep.prove(at.tenant.id).moduleLedgerViolations)
        }

        @Test
        fun `money that passed through suspense leaves it sound, and is looked for there`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val bank = receipts.bank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                fixture.owes(at, member, ObligationType.LOAN, "300", branch = at.otherBranch)
                val item = receipts.unknown(at, bank, "500")
                receipts.unknown(at, bank, "70", "reference" to "FT2")
                val request = receipts.resolve(at.payer.maker(), item, member).expect(201).id()
                receipts.decideSuspense(at.payer.checker(), request, "approve").expect(200)
                planted = loanPart(at)
                assertEquals(emptyList(), findings(at))
                assertEquals(0, sweep.prove(at.tenant.id).moduleLedgerViolations)
                database.ownerDsl
                    .update(SUSPENSE_ITEM)
                    .set(SUSPENSE_ITEM.RELEASE_JOURNAL_ID, journal(at, at.income, at.held))
                    .where(SUSPENSE_ITEM.ID.eq(item))
                    .execute()
                assertFindings(at, "RECEIPT_NOT_CLEARED")
            }

        @Test
        fun `cheques that wait, clear, bounce and charge a fee leave it sound`(): Unit =
            with(requests) {
                val society = ChequeFixture(context, dsl).society()
                val at = society.receiver
                val cheques = ChequeRequests(this, context)
                val accounts = cheques.accounts(society)
                val member = fixture.payouts.member(at.payer, "M-0001")
                val ids =
                    listOf("1", "2", "3").map {
                        cheques
                            .receive(society, accounts, member, "cheque_number" to it)
                            .expect(201)
                            .id()
                    }
                assertEquals(emptyList(), findings(at))
                cheques.act(at.payer.maker(), ids[0], "clear").expect(200)
                cheques.bounce(at.payer.checker(), ids[1]).expect(200)
                // Pays the fee of the one that bounced.
                receipts.record(at, accounts.bank, member, "40").expect(201)
                assertEquals(emptyList(), findings(at))
                assertEquals(0, sweep.prove(at.tenant.id).moduleLedgerViolations)
            }

        @Test
        fun `a part that names another journal leaves its receipt uncleared`() {
            val at = fixture.receiver()
            receive(at)
            plant(mapOf(RECEIPT_ALLOCATION.JOURNAL_ENTRY_ID to journal(at, at.income, at.held)))
            assertFindings(at, "RECEIPT_NOT_CLEARED")
        }

        @Test
        fun `parts that do not add up leave a receipt that is not whole`() {
            val at = fixture.receiver()
            receive(at)
            plant(mapOf(RECEIPT_ALLOCATION.AMOUNT to BigDecimal("301")))
            assertFindings(at, "RECEIPT_NOT_WHOLE")
        }

        @Test
        fun `money in a clearing account that nothing explains is found`() {
            val at = fixture.receiver()
            receive(at)
            journal(at, at.income, at.clearing)
            assertFindings(at, "RECEIPTS_ACCOUNT")
            journal(at, at.income, at.payer.clearing)
            assertFindings(at, "PAYOUTS_ACCOUNT", "RECEIPTS_ACCOUNT")
            val today = at.payer.society.today
            assertEquals(1, proof.violations(at.tenant.id, today, today, 1), "bounded by its limit")
        }

        /** A loan of another branch, money held, some of it on its way out, and one undone. */
        private fun receive(at: Receiver) {
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.LOAN, "300", branch = at.otherBranch)
            with(requests) {
                receipts.record(at, bank, member, "500").expect(201)
                receipts.useHeld(at.payer.maker(), member, "payouts", "50").expect(201)
                val undone =
                    receipts
                        .record(at, bank, member, "70", "reference" to "FT2")
                        .expect(201)
                        .required("receipt")
                        .id()
                val request = receipts.requestReversal(at.payer.maker(), undone).expect(201).id()
                receipts.decide(at.payer.checker(), request, "approve").expect(200)
            }
            planted = loanPart(at)
        }

        /** The part that paid the loan, whose receipt every violation here is of. */
        private fun loanPart(at: Receiver): UUID =
            dsl
                .select(RECEIPT_ALLOCATION.ID)
                .from(RECEIPT_ALLOCATION)
                .where(RECEIPT_ALLOCATION.ORGANISATION_ID.eq(at.tenant.id))
                .and(RECEIPT_ALLOCATION.OBLIGATION_TYPE.eq("LOAN"))
                .and(RECEIPT_ALLOCATION.REVERSAL_JOURNAL_ID.isNull)
                .fetchSingle()
                .value1()!!

        /** Changes that part as the owner, whom no grant binds. */
        private fun plant(change: Map<Field<*>, Any>) {
            database.ownerDsl
                .update(RECEIPT_ALLOCATION)
                .set(change)
                .where(RECEIPT_ALLOCATION.ID.eq(planted))
                .execute()
        }

        private fun journal(
            at: Receiver,
            debit: UUID,
            credit: UUID,
        ): UUID =
            JournalSchemaFixture(dsl).insertBalancedJournal(
                JournalSchemaFixture.Tenant(
                    organisationId = at.tenant.id,
                    branchId = at.tenant.branch,
                    fiscalPeriodId =
                        dsl
                            .selectFrom(ACCOUNTING_FISCAL_PERIOD)
                            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(at.tenant.id))
                            .fetchSingle()
                            .id!!,
                    debitAccountId = debit,
                    creditAccountId = credit,
                ),
            )

        private fun assertFindings(
            at: Receiver,
            vararg expected: String,
        ) {
            assertEquals(expected.toList(), findings(at))
            assertEquals(expected.size, sweep.prove(at.tenant.id).moduleLedgerViolations)
        }

        private fun findings(at: Receiver): List<String> {
            val today = at.payer.society.today
            return jdbc
                .queryForList(
                    Files.readString(Path.of("docs/operations/sql/payments-clearing.sql")),
                    mapOf(
                        "organisation_id" to at.tenant.id,
                        "from_date" to today,
                        "to_date" to today,
                    ),
                ).map { it["finding"] as String }
        }
    }
