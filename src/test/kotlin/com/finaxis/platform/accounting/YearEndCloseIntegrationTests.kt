package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import com.finaxis.platform.accounting.application.reporting.IncomeStatementQuery
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The year-end close against PostgreSQL through the production engine (#370, ADR 0059): closing the
 * final period of a fiscal year posts one `CLOSING` journal per branch scope that clears income and
 * expense into the retained-earnings account, in the close's own transaction, and the reopen rules,
 * the readiness rules and the reports follow from it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// One scenario fixture and its assertions share the Spring context; splitting would copy it.
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class YearEndCloseIntegrationTests(
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val postingService: PostingService,
    private val lifecycle: FiscalPeriodLifecycleService,
    private val queries: FiscalCalendarQueryService,
    private val integrity: JournalIntegrityStore,
    private val reports: LedgerReportingService,
    private val statements: FinancialStatementService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val fx = JournalReversalFixture(dsl, engine, tenants, schema, postings)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `closing the final period clears income and expense into retained earnings`() {
        val s = scenario("ye-profit")
        post(s, s.income, PostingSide.CREDIT, "5000")
        post(s, s.expense, PostingSide.DEBIT, "2000")
        endYear(s)

        close(s)

        assertEquals("CLOSED", statusOf(s.periodId))
        val journal = closingJournals(s).single()
        assertEquals(LocalDate.of(s.year, 12, 31), postingDate(journal))
        val lines = linesOf(journal)
        assertEquals(3, lines.size)
        assertEquals(Line("DEBIT", "5000"), lines.getValue(s.income))
        assertEquals(Line("CREDIT", "2000"), lines.getValue(s.expense))
        assertEquals(Line("CREDIT", "3000"), lines.getValue(s.retained))
        assertTrue(
            dsl.fetchExists(
                POSTING_REQUEST,
                POSTING_REQUEST.ORGANISATION_ID
                    .eq(s.organisationId)
                    .and(POSTING_REQUEST.SOURCE_REFERENCE.like("fiscal-year-close:%:1")),
            ),
            "the source reference names the year, the branch scope and the close count",
        )
        val proof = closeLogMetadata(s).path("yearEndClose").path("journals")
        assertEquals(1, proof.size())
        assertEquals(journal.toString(), proof[0].path("journalEntryId").asText())
        assertEquals(2, proof[0].path("accountsCleared").asInt())
        assertEquals(1, auditFacts(s).path("journalsPosted").asInt())
    }

    @Test
    fun `a loss is debited to retained earnings`() {
        val s = scenario("ye-loss")
        post(s, s.income, PostingSide.CREDIT, "1000")
        post(s, s.expense, PostingSide.DEBIT, "1600")
        endYear(s)

        close(s)

        val lines = linesOf(closingJournals(s).single())
        assertEquals(Line("DEBIT", "600"), lines.getValue(s.retained))
    }

    @Test
    fun `a scope that breaks even posts no retained earnings line`() {
        val s = scenario("ye-even")
        post(s, s.income, PostingSide.CREDIT, "1000")
        post(s, s.expense, PostingSide.DEBIT, "1000")
        endYear(s)

        close(s)

        val lines = linesOf(closingJournals(s).single())
        assertEquals(setOf(s.income, s.expense), lines.keys)
    }

    @Test
    fun `a year with no income or expense closes and posts nothing`() {
        val s = scenario("ye-empty")
        endYear(s)

        close(s)

        assertEquals("CLOSED", statusOf(s.periodId))
        assertEquals(0, closingJournals(s).size)
        assertEquals(0, closeLogMetadata(s).path("yearEndClose").path("journals").size())
    }

    @Test
    fun `each branch scope is closed by a journal of its own`() {
        val s = scenario("ye-scopes")
        post(s, s.income, PostingSide.CREDIT, "700", branch = true)
        post(s, s.income, PostingSide.CREDIT, "300", branch = false)
        post(s, s.expense, PostingSide.DEBIT, "100", branch = false)
        endYear(s)

        close(s)

        val journals = closingJournals(s)
        assertEquals(2, journals.size, "one journal per branch scope")
        val byBranch = journals.associateBy { branchOf(it) }
        assertEquals(
            Line("CREDIT", "700"),
            linesOf(byBranch.getValue(s.branchId)).getValue(s.retained),
        )
        assertEquals(Line("CREDIT", "200"), linesOf(byBranch.getValue(null)).getValue(s.retained))
    }

    @Test
    fun `a close without a retained earnings account is refused and leaves no trace`() {
        val s = scenario("ye-no-account", withRetained = false)
        post(s, s.income, PostingSide.CREDIT, "500")
        endYear(s)
        val atomicity = FinancialTransactionAtomicityFixture(dsl, transactionManager, probes(s))

        atomicity.assertLeavesNoTrace(emptyMap()) {
            val failure = assertFailsWith<ApplicationException> { close(s) }
            assertEquals(PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_MISSING, failure.code)
        }

        assertEquals("OPEN", statusOf(s.periodId))
    }

    @Test
    fun `a close commits its status, log row, audit row and closing journal together`() {
        val s = scenario("ye-atomic")
        post(s, s.income, PostingSide.CREDIT, "500")
        endYear(s)
        val atomicity = FinancialTransactionAtomicityFixture(dsl, transactionManager, probes(s))

        atomicity.assertLeavesNoTrace(
            mapOf(
                "closing journals" to 1L,
                "closing lines" to 2L,
                "closed periods" to 1L,
                "close log rows" to 1L,
                "close audit rows" to 1L,
            ),
        ) { close(s) }

        // A second close of the closed period is refused and writes nothing: the close is not a
        // replayable posting, so there is no duplicate to apply once.
        atomicity.assertLeavesNoTrace(emptyMap()) {
            assertFailsWith<ApplicationException> { close(s) }
        }
    }

    @Test
    fun `another period of the year that is still open blocks the close of the final one`() {
        val s = scenario("ye-open-sibling")
        endYear(s)
        splitYear(s, earlierStatus = "OPEN", closedMiddle = true)

        val failure = assertFailsWith<ApplicationException> { close(s) }

        assertEquals(PostingErrorCodes.FISCAL_YEAR_HAS_OPEN_PERIOD, failure.code)
        assertEquals("OPEN", statusOf(s.periodId))
        assertEquals(0, closingJournals(s).size)
    }

    @Test
    fun `a final period never closes before its last day`() {
        val s = scenario("ye-early")
        // The business date stays inside the year, so the year has not ended.
        val failure = assertFailsWith<ApplicationException> { close(s, early = true) }

        assertEquals("accounting.fiscal_period_not_ended", failure.code)
        assertEquals("OPEN", statusOf(s.periodId))
    }

    @Test
    fun `reopening the final period is allowed and a re-close posts only the difference`() {
        val s = scenario("ye-reclose")
        post(s, s.income, PostingSide.CREDIT, "5000")
        endYear(s)
        close(s)

        reopen(s, s.periodId)
        post(s, s.income, PostingSide.CREDIT, "250", day = LocalDate.of(s.year, 12, 30))
        close(s)

        val journals = closingJournals(s)
        assertEquals(2, journals.size)
        val second = journals.single { linesOf(it).getValue(s.income).amount == "250" }
        assertEquals(Line("CREDIT", "250"), linesOf(second).getValue(s.retained))
        assertTrue(
            dsl.fetchExists(
                POSTING_REQUEST,
                POSTING_REQUEST.ORGANISATION_ID
                    .eq(s.organisationId)
                    .and(POSTING_REQUEST.SOURCE_REFERENCE.like("fiscal-year-close:%:2")),
            ),
            "the re-close counts its own posting",
        )
    }

    @Test
    fun `a re-close with nothing moved posts nothing`() {
        val s = scenario("ye-reclose-idle")
        post(s, s.income, PostingSide.CREDIT, "5000")
        endYear(s)
        close(s)

        reopen(s, s.periodId)
        close(s)

        assertEquals(1, closingJournals(s).size)
        assertEquals("CLOSED", statusOf(s.periodId))
    }

    @Test
    fun `an earlier period of a closed year cannot be reopened before the final one`() {
        val s = scenario("ye-reopen-order")
        endYear(s)
        val earlier = splitYear(s, earlierStatus = "CLOSED")
        close(s)

        val failure = assertFailsWith<ApplicationException> { reopen(s, earlier) }

        assertEquals(PostingErrorCodes.FISCAL_YEAR_CLOSED, failure.code)
        assertEquals("CLOSED", statusOf(earlier))
        reopen(s, s.periodId)
        reopen(s, earlier)
        assertEquals("OPEN", statusOf(earlier))
    }

    @Test
    fun `a closing journal cannot be reversed`() {
        val s = scenario("ye-no-reversal")
        post(s, s.income, PostingSide.CREDIT, "500")
        endYear(s)
        close(s)
        val journal = closingJournals(s).single()

        val failure =
            assertFailsWith<ApplicationException> {
                fx.inContext(s.tenant, s.second) {
                    postingService.reverse(
                        fx.command(
                            s.tenant,
                            journal,
                            "Undo the year-end close",
                            PostingDateRequest(postingDate = LocalDate.of(s.year, 12, 31)),
                        ),
                    )
                }
            }

        assertEquals(PostingErrorCodes.CLOSING_JOURNAL_NOT_REVERSIBLE, failure.code)
    }

    @Test
    fun `a closing journal enters the engine only from the accounting module`() {
        val s = scenario("ye-foreign-source")
        endYear(s)

        val failure =
            assertFailsWith<ApplicationException> {
                fx.atTenantLevel(s.tenant, s.admin) {
                    postings.execute("A closing journal from a product") {
                        engine.post(closingRequest(s, sourceModule = "LOANS")) {
                            ResolvedLegs(
                                listOf(
                                    PostingLeg(s.income, PostingSide.DEBIT, kes("1")),
                                    PostingLeg(s.retained, PostingSide.CREDIT, kes("1")),
                                ),
                                null,
                            )
                        }
                    }
                }
            }

        assertEquals("accounting.context_mismatch", failure.code)
        assertEquals(0, closingJournals(s).size)
    }

    @Test
    fun `an opening journal on income is in the income statement, as a standard one is`() {
        // ADR 0061 D5 and #520: an OPENING journal is an ordinary movement for the statements, not
        // a closing one, so the statement reads its income beside a standard expense.
        val s = scenario("ye-opening-report")
        post(
            s,
            s.income,
            PostingSide.CREDIT,
            "5000",
            branch = false,
            entryType = JournalEntryType.OPENING,
        )
        post(s, s.expense, PostingSide.DEBIT, "2000")

        val statement =
            fx.atTenantLevel(s.tenant, s.admin) {
                statements.incomeStatement(
                    IncomeStatementQuery(
                        s.organisationId,
                        s.admin,
                        fromDate = LocalDate.of(s.year, 1, 1),
                        toDate = LocalDate.of(s.year, 12, 31),
                    ),
                )
            }

        assertEquals(0, BigDecimal("3000").compareTo(statement.netIncome))
    }

    @Test
    fun `the income statement excludes the closing journal and the trial balance can too`() {
        val s = scenario("ye-reports")
        post(s, s.income, PostingSide.CREDIT, "5000")
        post(s, s.expense, PostingSide.DEBIT, "2000")
        endYear(s)
        close(s)
        val year = LocalDate.of(s.year, 1, 1)
        val end = LocalDate.of(s.year, 12, 31)

        val statement =
            fx.atTenantLevel(s.tenant, s.admin) {
                statements.incomeStatement(
                    IncomeStatementQuery(s.organisationId, s.admin, fromDate = year, toDate = end),
                )
            }
        val postClosing = trialBalance(s, year, end, exclude = false)
        val preClosing = trialBalance(s, year, end, exclude = true)

        assertEquals(0, BigDecimal("3000").compareTo(statement.netIncome))
        assertEquals(0, postClosing.getValue(s.income).closingSigned.signum())
        assertEquals(0, postClosing.getValue(s.expense).closingSigned.signum())
        assertEquals(
            0,
            BigDecimal("-3000").compareTo(postClosing.getValue(s.retained).closingSigned),
        )
        val preIncome = preClosing.getValue(s.income)
        assertEquals(0, BigDecimal("-5000").compareTo(preIncome.closingSigned))
        assertNull(preClosing[s.retained], "the closing journal is the account's only movement")
        val sheet =
            fx.atTenantLevel(s.tenant, s.admin) {
                statements.balanceSheet(BalanceSheetQuery(s.organisationId, s.admin, end))
            }
        assertTrue(sheet.balanced, "the balance sheet still balances after the close")
    }

    @Test
    fun `the preview shows what the close would post and posts nothing`() {
        val s = scenario("ye-preview")
        post(s, s.income, PostingSide.CREDIT, "5000")
        post(s, s.expense, PostingSide.DEBIT, "2000")

        val preview =
            fx.atTenantLevel(s.tenant, s.admin) {
                queries.yearEndClosePreview(s.organisationId, s.yearId, s.admin)
            }

        assertTrue(preview.retainedEarningsDesignated)
        assertEquals(LocalDate.of(s.year, 12, 31), preview.asOf)
        val scope = preview.plan.scopes.single()
        assertEquals(2, scope.lines.size)
        assertEquals(0, BigDecimal("3000").compareTo(scope.netEarnings))
        assertEquals(PostingSide.CREDIT, scope.retainedEarningsSide)
        assertEquals(0, closingJournals(s).size)
    }

    @Test
    fun `the proof finds no income or expense balance after a close and one after a stale close`() {
        val s = scenario("ye-proof")
        post(s, s.income, PostingSide.CREDIT, "5000")
        endYear(s)
        assertEquals(0, proofs.yearEndZeroProfitAndLoss(s.organisationId, s.yearId).size)

        close(s)
        assertEquals(0, proofs.yearEndZeroProfitAndLoss(s.organisationId, s.yearId).size)

        // A period reopened, posted into and put back to CLOSED outside the service: stale.
        reopen(s, s.periodId)
        post(s, s.income, PostingSide.CREDIT, "40", day = LocalDate.of(s.year, 12, 30))
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "CLOSED")
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(s.periodId))
            .execute()

        val rows = proofs.yearEndZeroProfitAndLoss(s.organisationId, s.yearId)
        assertEquals(1, rows.size)
        assertEquals(s.income, rows.single()["gl_account_id"])
        assertEquals(0, BigDecimal("-40").compareTo(rows.single()["signed_balance"] as BigDecimal))
    }

    @Test
    fun `the scheduled proof reads the newest closed year like the operator proof`() {
        val s = scenario("ye-scheduled-proof")
        post(s, s.income, PostingSide.CREDIT, "5000")
        endYear(s)
        assertNull(integrity.yearCloseResidue(s.organisationId, 100), "no year is closed yet")

        close(s)
        val clean = requireNotNull(integrity.yearCloseResidue(s.organisationId, 100))
        assertEquals(s.yearId, clean.fiscalYearId)
        assertEquals(LocalDate.of(s.year, 12, 31), clean.endDate)
        assertEquals(emptyList(), clean.findings, "a close leaves no income or expense balance")

        reopen(s, s.periodId)
        post(s, s.income, PostingSide.CREDIT, "40", day = LocalDate.of(s.year, 12, 30))
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "CLOSED")
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(s.periodId))
            .execute()

        val stale = requireNotNull(integrity.yearCloseResidue(s.organisationId, 100)).findings
        val operator = proofs.yearEndZeroProfitAndLoss(s.organisationId, s.yearId)
        assertEquals(1, stale.size)
        assertEquals(operator.map { it["gl_account_id"] }, stale.map { it.glAccountId })
        assertEquals(operator.map { it["branch_id"] }, stale.map { it.branchId })
        assertEquals(0, BigDecimal("-40").compareTo(stale.single().signedBalance))
        assertEquals(
            emptyList(),
            requireNotNull(integrity.yearCloseResidue(s.organisationId, 0)).findings,
            "bounded by its limit",
        )
        assertNull(
            integrity.yearCloseResidue(scenario("ye-scheduled-other").organisationId, 100),
            "and by its tenant: another tenant's closed year is not this one's",
        )
    }

    // ---- fixtures ----

    private data class Line(
        val side: String,
        val amount: String,
    )

    private class Scenario(
        val tenant: JournalReversalFixture.Tenant,
        val admin: UUID,
        val second: UUID,
        val income: UUID,
        val expense: UUID,
        val retained: UUID,
        val yearId: UUID,
        val year: Int,
    ) {
        val organisationId: UUID get() = tenant.organisationId
        val periodId: UUID get() = tenant.periodId
        val branchId: UUID get() = tenant.branchId
    }

    /** A tenant whose one period spans its whole fiscal year. */
    private fun scenario(
        label: String,
        withRetained: Boolean = true,
    ): Scenario {
        val admin = fx.newChecker("$label-admin-${UUID.randomUUID()}")
        val tenant = fx.provisionTenant(label, admin)
        val second = fx.newChecker("$label-second-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(tenant.organisationId, second)
        val year = tenant.businessDate.year
        val yearId =
            requireNotNull(
                dsl
                    .select(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID)
                    .from(ACCOUNTING_FISCAL_PERIOD)
                    .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
                    .fetchOne(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID),
            )
        dsl
            .update(ACCOUNTING_FISCAL_YEAR)
            .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(year, 12, 31))
            .where(ACCOUNTING_FISCAL_YEAR.ID.eq(yearId))
            .execute()
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, LocalDate.of(year, 1, 1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, LocalDate.of(year, 12, 31))
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
            .execute()
        return Scenario(
            tenant = tenant,
            admin = admin,
            second = second,
            income = chart.insertAccount(tenant.organisationId, "4010", accountClass = "INCOME"),
            expense = chart.insertAccount(tenant.organisationId, "5010", accountClass = "EXPENSE"),
            retained =
                if (withRetained) {
                    chart.insertAccount(
                        tenant.organisationId,
                        "3100",
                        accountClass = "EQUITY",
                        designation = "RETAINED_EARNINGS",
                    )
                } else {
                    chart.insertAccount(tenant.organisationId, "3200", accountClass = "EQUITY")
                },
            yearId = yearId,
            year = year,
        )
    }

    /**
     * Splits the period into an earlier one (January to November, in [earlierStatus]) and the
     * final one (December), and returns the earlier one's id.
     */
    private fun splitYear(
        s: Scenario,
        earlierStatus: String,
        closedMiddle: Boolean = false,
    ): UUID {
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, LocalDate.of(s.year, 12, 1))
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, 12)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(s.periodId))
            .execute()
        if (closedMiddle) {
            insertPeriod(s, 2, LocalDate.of(s.year, 7, 1), LocalDate.of(s.year, 11, 30), "CLOSED")
        }
        return insertPeriod(
            s,
            1,
            LocalDate.of(s.year, 1, 1),
            LocalDate.of(s.year, if (closedMiddle) 6 else 11, 30),
            earlierStatus,
        )
    }

    private fun insertPeriod(
        s: Scenario,
        number: Int,
        start: LocalDate,
        end: LocalDate,
        status: String,
    ): UUID {
        val now = java.time.OffsetDateTime.now()
        return requireNotNull(
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, s.organisationId)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, s.yearId)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, number)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period $number")
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, start)
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, end)
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_PERIOD.ID)
                .fetchOne()
                ?.id,
        )
    }

    private fun endYear(s: Scenario) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, LocalDate.of(s.year + 1, 1, 1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(s.organisationId))
            .execute()
    }

    private fun kes(amount: String) = MonetaryAmount(BigDecimal(amount), "KES")

    /** Posts a KES journal moving [account] by [amount] against the tenant's asset account. */
    private fun post(
        s: Scenario,
        account: UUID,
        side: PostingSide,
        amount: String,
        branch: Boolean = true,
        day: LocalDate = s.tenant.businessDate,
        entryType: JournalEntryType = JournalEntryType.STANDARD,
    ) {
        val other = if (side == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT
        val session: (() -> Unit) -> Unit =
            if (branch) {
                { fx.inContext(s.tenant, s.admin, it) }
            } else {
                { fx.atTenantLevel(s.tenant, s.admin, it) }
            }
        session {
            postings.execute("Posting a year-end scenario's journal") {
                engine.post(
                    LedgerPostingRequest(
                        context =
                            AccountingContext(
                                s.organisationId,
                                if (branch) s.branchId else null,
                                s.admin,
                            ),
                        source =
                            AccountingSourceReference(
                                AccountingSourceReference.ACCOUNTING_MODULE,
                                "YE_SCENARIO",
                                uuidV7(),
                                "ye-scenario-${uuidV7()}",
                            ),
                        eventCode = "YE_SCENARIO",
                        entryType = entryType,
                        dates = PostingDateRequest(postingDate = day),
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(account, side, kes(amount)),
                            PostingLeg(s.tenant.debitAccountId, other, kes(amount)),
                        ),
                        null,
                    )
                }
            }
        }
    }

    private fun closingRequest(
        s: Scenario,
        sourceModule: String,
    ) = LedgerPostingRequest(
        context = AccountingContext(s.organisationId, null, s.admin),
        source =
            AccountingSourceReference(sourceModule, "FISCAL_YEAR_CLOSE", s.yearId, "foreign-close"),
        eventCode = "FISCAL_YEAR_CLOSE",
        entryType = JournalEntryType.CLOSING,
        dates = PostingDateRequest(postingDate = LocalDate.of(s.year, 12, 31)),
    )

    /** Closes the scenario's final period as its administrator, inside the route's boundary. */
    private fun close(
        s: Scenario,
        early: Boolean = false,
    ) {
        fx.atTenantLevel(s.tenant, s.admin) {
            postings.execute("Closing a fiscal period") {
                lifecycle.close(
                    FiscalPeriodStateChangeCommand(
                        FiscalPeriodKey(s.organisationId, s.periodId),
                        s.admin,
                        reason = "Year end",
                        closeBeforePeriodEnd = early,
                    ),
                )
            }
        }
    }

    private fun reopen(
        s: Scenario,
        periodId: UUID,
    ) {
        fx.atTenantLevel(s.tenant, s.second) {
            lifecycle.reopen(
                FiscalPeriodStateChangeCommand(
                    FiscalPeriodKey(s.organisationId, periodId),
                    s.second,
                    reason = "A correction",
                ),
            )
        }
    }

    private fun trialBalance(
        s: Scenario,
        from: LocalDate,
        to: LocalDate,
        exclude: Boolean,
    ) = fx
        .atTenantLevel(s.tenant, s.admin) {
            reports.trialBalance(
                TrialBalanceQuery(
                    s.organisationId,
                    s.admin,
                    fromDate = from,
                    toDate = to,
                    excludeClosingJournals = exclude,
                ),
            )
        }.lines
        .associateBy { it.accountId }

    private fun probes(s: Scenario) =
        listOf(
            AtomicityProbe(
                "closing journals",
            ) { it.fetchCount(JOURNAL_ENTRY, closingOf(s)).toLong() },
            AtomicityProbe("closing lines") {
                it
                    .fetchCount(
                        JOURNAL_LINE,
                        JOURNAL_LINE.JOURNAL_ENTRY_ID.`in`(
                            it.select(JOURNAL_ENTRY.ID).from(JOURNAL_ENTRY).where(closingOf(s)),
                        ),
                    ).toLong()
            },
            AtomicityProbe("closed periods") {
                it
                    .fetchCount(
                        ACCOUNTING_FISCAL_PERIOD,
                        ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID
                            .eq(s.organisationId)
                            .and(ACCOUNTING_FISCAL_PERIOD.STATUS.eq("CLOSED")),
                    ).toLong()
            },
            AtomicityProbe("close log rows") {
                it
                    .fetchCount(
                        FISCAL_PERIOD_TRANSITION_LOG,
                        FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID
                            .eq(s.organisationId)
                            .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE")),
                    ).toLong()
            },
            AtomicityProbe("close audit rows") {
                it
                    .fetchCount(
                        AUDIT_EVENT,
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(s.organisationId)
                            .and(AUDIT_EVENT.ACTION.eq("fiscal_period.close"))
                            .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
                    ).toLong()
            },
        )

    private fun closingOf(s: Scenario) =
        JOURNAL_ENTRY.ORGANISATION_ID
            .eq(s.organisationId)
            .and(JOURNAL_ENTRY.ENTRY_TYPE.eq("CLOSING"))

    private fun closingJournals(s: Scenario): List<UUID> =
        dsl
            .select(JOURNAL_ENTRY.ID)
            .from(JOURNAL_ENTRY)
            .where(closingOf(s))
            .orderBy(JOURNAL_ENTRY.CREATED_AT)
            .fetch(JOURNAL_ENTRY.ID)
            .filterNotNull()

    private fun linesOf(journal: UUID): Map<UUID, Line> =
        dsl
            .selectFrom(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
            .fetch()
            .associate {
                requireNotNull(it.glAccountId) to
                    Line(
                        requireNotNull(it.direction),
                        requireNotNull(it.functionalAmount).stripTrailingZeros().toPlainString(),
                    )
            }

    private fun postingDate(journal: UUID) =
        dsl
            .select(JOURNAL_ENTRY.POSTING_DATE)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journal))
            .fetchSingle()
            .value1()

    private fun branchOf(journal: UUID): UUID? =
        dsl
            .select(JOURNAL_ENTRY.BRANCH_ID)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journal))
            .fetchSingle()
            .value1()

    private fun statusOf(periodId: UUID): String =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.STATUS)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(periodId))
            .fetchSingle()
            .value1()
            .orEmpty()

    private fun closeLogMetadata(s: Scenario): JsonNode =
        ObjectMapper().readTree(
            dsl
                .select(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                .from(FISCAL_PERIOD_TRANSITION_LOG)
                .where(FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID.eq(s.organisationId))
                .and(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(s.periodId))
                .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE"))
                .orderBy(FISCAL_PERIOD_TRANSITION_LOG.CREATED_AT.desc())
                .limit(1)
                .fetchSingle(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                ?.data(),
        )

    private fun auditFacts(s: Scenario): JsonNode =
        ObjectMapper().readTree(
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(s.organisationId))
                .and(AUDIT_EVENT.ENTITY_ID.eq(s.periodId))
                .and(AUDIT_EVENT.ACTION.eq("fiscal_period.close"))
                .orderBy(AUDIT_EVENT.EVENT_TIME.desc())
                .limit(1)
                .fetchSingle(AUDIT_EVENT.METADATA_JSONB)
                ?.data(),
        )
}
