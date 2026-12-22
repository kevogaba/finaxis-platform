package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.InterBranchCloseCheck
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The period-end proofs of a posting across branches (#519, R5, ADR 0061 B2): the operator query
 * `inter-branch-net-zero.sql`, the scheduled proof's step and the close guard all read the
 * `INTER_BRANCH` account and must agree that a sound request nets to zero and a request that does
 * not is a finding. A planted imbalance keeps its journal balanced and its header true, so the only
 * defect is the one the new proofs are for.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of the proofs and their fixtures; one collaborator per read under test.
@Suppress("LongParameterList")
class InterBranchProofIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    private val engine: PostingEngine,
    private val postingTransactions: PostingTransactionBoundary,
    private val integrity: JournalIntegrityStore,
    private val scheduledProof: JournalIntegrityScheduledProof,
    private val closeCheck: InterBranchCloseCheck,
    private val lifecycle: FiscalPeriodLifecycleService,
    private val database: SharedTestContainers.IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
) {
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)
    private val schema = JournalSchemaFixture(dsl)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `the operator proof passes a sound cross-branch request and lists a planted imbalance`() {
        val tenant = posting.provisionTenant("ib-proof-sql")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p1")
        val inter = interBranchAccount(tenant)
        val receipt = inTransaction(tenant) { postAcross(tenant, "ib-proof-sql-1", branchB) }
        val day = tenant.businessDate
        assertTrue(proofs.interBranch(tenant.organisationId, day, day).isEmpty(), "sound")

        val counterpart = journalOf(receipt, branchB).journalEntryId
        plant(counterpart, tenant.debitAccountId, inter, ONE)
        try {
            val requests =
                proofs
                    .interBranch(tenant.organisationId, day, day)
                    .filter { it["scope"] == "REQUEST" }
            assertEquals(
                listOf(receipt.postingRequestId),
                requests.map { it["posting_request_id"] },
                "the request is listed once, by its request",
            )
            assertEquals(
                0,
                ONE.negate().compareTo(requests.single()["net"] as BigDecimal),
                "B's debit exceeds its balancing line by one",
            )
        } finally {
            plant(counterpart, tenant.debitAccountId, inter, ONE.negate())
        }
    }

    @Test
    fun `the scheduled proof and the integrity store find the planted imbalance and no other`() {
        val tenant = posting.provisionTenant("ib-proof-scheduled")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p2")
        val inter = interBranchAccount(tenant)
        val receipt = inTransaction(tenant) { postAcross(tenant, "ib-proof-sched-1", branchB) }
        val day = tenant.businessDate
        assertTrue(integrity.interBranchViolations(tenant.organisationId, day, day, 100).isEmpty())
        assertEquals(0, scheduledProof.prove(tenant.organisationId).interBranchViolations)

        val counterpart = journalOf(receipt, branchB).journalEntryId
        plant(counterpart, tenant.debitAccountId, inter, ONE)
        try {
            val findings = integrity.interBranchViolations(tenant.organisationId, day, day, 100)
            assertEquals(listOf(receipt.postingRequestId), findings.map { it.postingRequestId })
            assertEquals(
                listOf(receipt.journals.first().entryNumber),
                findings.map { it.primaryEntryNumber },
                "a finding names the request's primary journal",
            )
            assertEquals(0, ONE.negate().compareTo(findings.single().net))
            assertEquals(1, scheduledProof.prove(tenant.organisationId).interBranchViolations)
            assertTrue(
                integrity
                    .interBranchViolations(
                        tenant.organisationId,
                        day.plusDays(1),
                        day.plusDays(2),
                        100,
                    ).isEmpty(),
                "bounded by its window",
            )
            assertEquals(
                1,
                integrity.interBranchViolations(tenant.organisationId, day, day, 1).size,
                "bounded by its limit",
            )
        } finally {
            plant(counterpart, tenant.debitAccountId, inter, ONE.negate())
        }
    }

    @Test
    fun `the period close passes a sound cross-branch ledger`() {
        val tenant = posting.provisionTenant("ib-close-sound")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p3")
        interBranchAccount(tenant)
        inTransaction(tenant) { postAcross(tenant, "ib-close-sound-1", branchB) }

        closeCheck.requireNetZero(periodEnding(tenant))
    }

    @Test
    fun `the period close refuses a planted imbalance and names no amount`() {
        val tenant = posting.provisionTenant("ib-close-planted")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p4")
        val inter = interBranchAccount(tenant)
        val receipt = inTransaction(tenant) { postAcross(tenant, "ib-close-planted-1", branchB) }
        val counterpart = journalOf(receipt, branchB).journalEntryId
        plant(counterpart, tenant.debitAccountId, inter, ONE)
        try {
            val error =
                assertFailsWith<ConflictException> {
                    closeCheck.requireNetZero(periodEnding(tenant))
                }

            assertEquals(PostingErrorCodes.INTER_BRANCH_NOT_ZERO, error.code)
            assertTrue(
                error.safeDetail.none { it.isDigit() },
                "the detail names no amount, account or identifier",
            )
        } finally {
            plant(counterpart, tenant.debitAccountId, inter, ONE.negate())
        }
    }

    @Test
    fun `a period close through the lifecycle is refused by a planted imbalance and stays open`() {
        val tenant = posting.provisionTenant("ib-close-lifecycle")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p6")
        val inter = interBranchAccount(tenant)
        // The period is its year's final one, so its close also needs the retained-earnings
        // account (ADR 0059); the readiness check that refuses without it runs first.
        val retained = schema.insertAccount(tenant.organisationId, "3100", accountClass = "EQUITY")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "RETAINED_EARNINGS")
            .where(GL_ACCOUNT.ID.eq(retained))
            .execute()
        val receipt = inTransaction(tenant) { postAcross(tenant, "ib-close-lifecycle-1", branchB) }
        val counterpart = journalOf(receipt, branchB).journalEntryId
        plant(counterpart, tenant.debitAccountId, inter, ONE)
        try {
            val error =
                assertFailsWith<ConflictException> { closeThroughLifecycle(tenant) }

            assertEquals(PostingErrorCodes.INTER_BRANCH_NOT_ZERO, error.code)
            assertEquals("OPEN", periodStatus(tenant), "the refused close leaves the period open")
        } finally {
            plant(counterpart, tenant.debitAccountId, inter, ONE.negate())
        }
        closeThroughLifecycle(tenant)
        assertEquals("CLOSED", periodStatus(tenant), "a sound ledger closes")
    }

    @Test
    fun `restoring the planted journal makes every proof sound again`() {
        val tenant = posting.provisionTenant("ib-proof-restored")
        val branchB = schema.insertBranch(tenant.organisationId, "B-p5")
        val inter = interBranchAccount(tenant)
        val receipt = inTransaction(tenant) { postAcross(tenant, "ib-proof-restored-1", branchB) }
        val counterpart = journalOf(receipt, branchB).journalEntryId
        val day = tenant.businessDate

        plant(counterpart, tenant.debitAccountId, inter, ONE)
        plant(counterpart, tenant.debitAccountId, inter, ONE.negate())

        assertTrue(proofs.interBranch(tenant.organisationId, day, day).isEmpty())
        assertEquals(0, scheduledProof.prove(tenant.organisationId).interBranchViolations)
        closeCheck.requireNetZero(periodEnding(tenant))
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** The tenant's INTER_BRANCH account: an ordinary asset, designated by the owner's SQL. */
    private fun interBranchAccount(tenant: Tenant): UUID {
        val id = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(id))
            .execute()
        return id
    }

    /** Origin credits 500 to the liability; branch [counterpart] debits 500 to the asset. */
    private fun postAcross(
        tenant: Tenant,
        reference: String,
        counterpart: UUID,
    ): PostingReceipt =
        engine.post(request(tenant, reference, counterpart)) {
            ResolvedLegs(legs(tenant, counterpart), null)
        }

    private fun request(
        tenant: Tenant,
        reference: String,
        counterpart: UUID,
    ) = LedgerPostingRequest(
        context = posting.context(tenant),
        source = posting.source(reference),
        eventCode = "SAVINGS_DEPOSIT",
        entryType = JournalEntryType.STANDARD,
        narrative = "Cross-branch deposit",
        dates = PostingDateRequest(),
        financialFacts =
            listOf(
                FinancialFact("AMOUNT", MonetaryAmount(AMOUNT, KES)),
                FinancialFact("AMOUNT", MonetaryAmount(AMOUNT, KES), branchId = counterpart),
            ),
    )

    private fun legs(
        tenant: Tenant,
        counterpart: UUID,
    ) = listOf(
        PostingLeg(
            tenant.creditAccountId,
            PostingSide.CREDIT,
            MonetaryAmount(AMOUNT, KES),
            subledgerReference = "SAV-0001",
        ),
        PostingLeg(
            tenant.debitAccountId,
            PostingSide.DEBIT,
            MonetaryAmount(AMOUNT, KES),
            branchId = counterpart,
        ),
    )

    /** Runs [block] as one posting transaction in the tenant's context, as callers do. */
    private fun <T : Any> inTransaction(
        tenant: Tenant,
        block: () -> T,
    ): T =
        posting.inContext(tenant) {
            postingTransactions.execute("inter-branch-proof") { block() }
        }

    private fun journalOf(
        receipt: PostingReceipt,
        branch: UUID,
    ) = receipt.journals.single { it.branchId == branch }

    /**
     * Moves [delta] onto the counterpart journal's debit and onto its INTER_BRANCH balancing line
     * together, with its header totals, so the journal still balances and agrees with its lines,
     * while the request no longer nets to zero on INTER_BRANCH. Committed as the owner with every
     * trigger skipped, as a repair script would; the caller moves it back with the negated delta.
     */
    private fun plant(
        counterpart: UUID,
        debitAccount: UUID,
        inter: UUID,
        delta: BigDecimal,
    ) {
        JournalSchemaFixture.plantBypassingTriggers(database.ownerDsl) { planter ->
            planter.withDsl { planting ->
                planting
                    .update(JOURNAL_LINE)
                    .set(JOURNAL_LINE.AMOUNT, JOURNAL_LINE.AMOUNT.plus(delta))
                    .set(JOURNAL_LINE.FUNCTIONAL_AMOUNT, JOURNAL_LINE.FUNCTIONAL_AMOUNT.plus(delta))
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(counterpart))
                    .and(JOURNAL_LINE.GL_ACCOUNT_ID.`in`(debitAccount, inter))
                    .execute()
                planting
                    .update(JOURNAL_ENTRY)
                    .set(
                        JOURNAL_ENTRY.TOTAL_DEBIT_FUNCTIONAL,
                        JOURNAL_ENTRY.TOTAL_DEBIT_FUNCTIONAL.plus(delta),
                    ).set(
                        JOURNAL_ENTRY.TOTAL_CREDIT_FUNCTIONAL,
                        JOURNAL_ENTRY.TOTAL_CREDIT_FUNCTIONAL.plus(delta),
                    ).where(JOURNAL_ENTRY.ID.eq(counterpart))
                    .execute()
            }
        }
    }

    /**
     * Closes the tenant's period through the lifecycle service, which runs the close guard under
     * the period's lock. The close is direct and before the period's end, so the test does not
     * depend on the business calendar.
     */
    private fun closeThroughLifecycle(tenant: Tenant) {
        // The guard asks for a business date strictly after the period's last day, and this period
        // is its year's final one, which no override reaches.
        val monthEnd = posting.moveBusinessDateToMonthEnd(tenant)
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, monthEnd.plusDays(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
        posting.inContext(tenant) {
            lifecycle.close(
                FiscalPeriodStateChangeCommand(
                    key = FiscalPeriodKey(tenant.organisationId, tenant.periodId),
                    actorId = ACTOR,
                    reason = "Inter-branch close",
                ),
            )
        }
    }

    private fun periodStatus(tenant: Tenant): String =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.STATUS)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
            .fetchSingle()
            .value1()!!

    /** The period that ends on the tenant's business date, where its postings all fall. */
    private fun periodEnding(tenant: Tenant) =
        FiscalPeriodSnapshot(
            key = FiscalPeriodKey(tenant.organisationId, tenant.periodId),
            startDate = tenant.businessDate.withDayOfMonth(1),
            endDate = tenant.businessDate,
            status = FiscalPeriodStatus.OPEN,
        )

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val AMOUNT: BigDecimal = BigDecimal("500.00")
        val ONE: BigDecimal = BigDecimal("1.00")
        const val KES = "KES"
    }
}
