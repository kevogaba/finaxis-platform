package com.finaxis.platform.accounting.seed

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.JournalReversalFixture
import com.finaxis.platform.accounting.application.appropriation.AppropriationFixture
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftContent
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementQuery
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementService
import com.finaxis.platform.accounting.application.reporting.EquityRows
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The engine's own acts find what they need on an adopted seeded chart (#525): opening balances, a
 * cross-branch posting, the year-end close and the surplus appropriation, with a transfer to the
 * ordinary reserve. Run on one tenant of each market's chart, whose cash flow and changes in equity
 * (#526) then answer in every language of the pack.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartTemplateSeedPostingIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val engine: PostingEngine,
    private val jdbcTemplate: JdbcTemplate,
    organisations: OrganisationProvisioningService,
    private val context: ApplicationContext,
) {
    private val statements = context.getBean(ClassifiedStatementService::class.java)
    private val financial = context.getBean(FinancialStatementService::class.java)
    private val adoptions = context.getBean(ChartTemplateAdoptionService::class.java)
    private val manual = context.getBean(ManualJournalService::class.java)
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)

    @Test
    fun `the Kenyan chart takes opening, inter-branch, year-end close and appropriation`() {
        postThrough(
            Chart(
                TenantMarket.KENYA,
                vaultCash = "1.1.1.1.01",
                otherReserves = "3.2.1.1.02",
                loanInterest = "4.1.1.1.01",
                depositInterest = "5.1.1.1.01",
                languages = listOf("en"),
            ),
        )
    }

    @Test
    fun `the Tanzanian chart takes the same acts, with a transfer to other reserves`() {
        postThrough(
            Chart(
                TenantMarket.TANZANIA,
                vaultCash = "100000",
                otherReserves = "300901",
                loanInterest = "400004",
                depositInterest = "500008",
                languages = listOf("en", "sw"),
            ),
        )
    }

    @Test
    fun `a manual journal moves an opening balance off a listed loan account`() {
        val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context, "TZS")
        // The scenario's opening debits its "cash" account, here `100010`, as a mistake would.
        val s =
            scenario(
                fx,
                Chart(
                    TenantMarket.TANZANIA,
                    vaultCash = "100010",
                    otherReserves = "300901",
                    loanInterest = "400004",
                    depositInterest = "500008",
                ),
            )
        fx.openingAsOf(s, s.day.minusDays(1))
        val suspense =
            dsl
                .select(GL_ACCOUNT.ID)
                .from(GL_ACCOUNT)
                .where(GL_ACCOUNT.ORGANISATION_ID.eq(s.organisationId))
                .and(GL_ACCOUNT.ACCOUNT_CODE.eq("100022"))
                .fetchOne(GL_ACCOUNT.ID)!!

        moveByManualJournal(fx, s, from = s.tenant.debitAccountId, to = suspense)

        assertEquals(0, BigDecimal.ZERO.compareTo(net(s, s.tenant.debitAccountId)))
        assertEquals(0, BigDecimal("10000").compareTo(net(s, suspense)))
    }

    private fun moveByManualJournal(
        fx: AppropriationFixture,
        s: AppropriationFixture.Scenario,
        from: UUID,
        to: UUID,
    ) {
        fun line(
            number: Int,
            account: UUID,
            side: PostingSide,
        ) = ManualJournalLine(number, account, side, BigDecimal("10000"), "TZS", null)
        val content =
            ManualJournalDraftContent(
                title = "Move a mistaken opening balance",
                externalReference = null,
                narrative = "Opened on a listed loan account in error",
                branchId = null,
                transactionDate = s.day,
                valueDate = s.day,
                postingDate = s.day,
                lines = listOf(line(1, to, PostingSide.DEBIT), line(2, from, PostingSide.CREDIT)),
            )
        val draft =
            fx.reversalFixture.atTenantLevel(s.tenant, s.maker) {
                val created =
                    manual.create(CreateManualJournalCommand(fx.context(s, s.maker), content))
                manual.submit(ManualJournalTransitionCommand(fx.context(s, s.maker), created.id))
                created
            }
        fx.reversalFixture.atTenantLevel(s.tenant, s.checker) {
            manual.approve(ManualJournalTransitionCommand(fx.context(s, s.checker), draft.id))
        }
    }

    /** Debits less credits of the account's journal lines. */
    private fun net(
        s: AppropriationFixture.Scenario,
        account: UUID,
    ): BigDecimal =
        dsl
            .select(JOURNAL_LINE.DIRECTION, JOURNAL_LINE.FUNCTIONAL_AMOUNT)
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(s.organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .fetch()
            .fold(BigDecimal.ZERO) { total, row ->
                val amount = row.value2()!!
                if (row.value1() == PostingSide.DEBIT.name) total + amount else total - amount
            }

    private fun postThrough(chart: Chart) {
        val currency = chart.market.currencyCode
        val fx =
            AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context, currency)
        val s = scenario(fx, chart)
        fx.openingAsOf(s, s.day.minusDays(1))
        postAcrossBranches(fx, s, currency)
        fx.post(s, s.income, PostingSide.CREDIT, "3000")
        fx.post(s, s.income, PostingSide.CREDIT, "2000", branch = false)
        fx.endYear(s)
        fx.close(s)
        // Before the rebind: the classifications are of the seeded pack, which the test leaves.
        assertStatements(s, chart)
        val appropriating = fx.publish("20")
        fx.bind(s, appropriating)

        val posted = fx.approve(s, fx.submitted(s).id)

        assertEquals(AppropriationStatus.POSTED, posted.appropriation.status)
        val types =
            dsl
                .select(JOURNAL_ENTRY.ENTRY_TYPE)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(s.organisationId))
                .fetch(JOURNAL_ENTRY.ENTRY_TYPE)
                .toSet()
        assertTrue(
            types.containsAll(setOf("OPENING", "CLOSING", "APPROPRIATION")),
            "$types",
        )
        val transferred =
            dsl
                .select(JOURNAL_LINE.FUNCTIONAL_AMOUNT)
                .from(JOURNAL_LINE)
                .join(JOURNAL_ENTRY)
                .on(JOURNAL_ENTRY.ID.eq(JOURNAL_LINE.JOURNAL_ENTRY_ID))
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(s.organisationId))
                .and(JOURNAL_ENTRY.ENTRY_TYPE.eq("APPROPRIATION"))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(s.general))
                .and(JOURNAL_LINE.DIRECTION.eq(PostingSide.CREDIT.name))
                .fetchOne(JOURNAL_LINE.FUNCTIONAL_AMOUNT)!!
        assertEquals(0, BigDecimal("500").compareTo(transferred))
        // The classifications are of the seeded pack, so the statements are read under it.
        rebindSeeded(s, chart)
        assertAppropriationYear(s, retained = "-1500", retainedClosing = "13500")
        fx.bind(s, appropriating)
        fx.reverse(s, posted.appropriation.id)
        rebindSeeded(s, chart)
        assertAppropriationYear(s, retained = "0", retainedClosing = "15000")
    }

    private fun rebindSeeded(
        s: AppropriationFixture.Scenario,
        chart: Chart,
    ) {
        database.ownerDsl.execute(
            "UPDATE public.organisation_regulatory_binding SET pack_id = " +
                "(SELECT id FROM public.regulatory_pack WHERE pack_code = ?) " +
                "WHERE organisation_id = ? AND status = 'ACTIVE'",
            chart.market.packCode,
            s.organisationId,
        )
    }

    /**
     * The year after the close: no flow, no surplus, and the appropriation (or, once reversed by
     * the engine, nothing) in its own row.
     */
    private fun assertAppropriationYear(
        s: AppropriationFixture.Scenario,
        retained: String,
        retainedClosing: String,
    ) {
        val query = yearQuery(s, YEAR + 1, "en")
        val cashFlow = statements.cashFlowStatement(query).current.figures
        assertEquals("0", plain(cashFlow.netIncome))
        assertEquals("0", plain(cashFlow.netChangeInCash))
        assertEquals("15500", plain(cashFlow.closingCash))
        val changes = statements.changesInEquity(query).current.figures
        val earnings = changes.components.single { it.lineCode == "RETAINED_EARNINGS" }.rows
        assertEquals(
            listOf("15000", retained, "0", retainedClosing),
            listOf(
                earnings.opening,
                earnings.appropriation,
                earnings.otherMovements,
                earnings.closing,
            ).map(::plain),
        )
        assertEquals(
            listOf("15500", "0", "0", "0", "0", "15500"),
            rows(changes.total),
        )
    }

    private fun yearQuery(
        s: AppropriationFixture.Scenario,
        year: Int,
        language: String,
    ) = ClassifiedStatementQuery(
        s.organisationId,
        s.maker,
        fromDate = LocalDate.of(year, 1, 1),
        toDate = LocalDate.of(year, 12, 31),
        languageCode = language,
    )

    private fun rows(rows: EquityRows) =
        listOf(
            rows.opening,
            rows.surplus,
            rows.yearEndClose,
            rows.appropriation,
            rows.otherMovements,
            rows.closing,
        ).map(::plain)

    private fun plain(amount: BigDecimal) = amount.stripTrailingZeros().toPlainString()

    private fun assertStatements(
        s: AppropriationFixture.Scenario,
        chart: Chart,
    ) {
        val sheet =
            financial.balanceSheet(
                BalanceSheetQuery(s.organisationId, s.maker, LocalDate.of(YEAR, 12, 31)),
            )
        val equity = sheet.equity.total.add(sheet.currentEarnings)
        chart.languages.forEach { language ->
            val query = yearQuery(s, YEAR, language)
            // The opening 10,000, then 500 across branches and 5,000 of income, all in cash.
            val cashFlow = statements.cashFlowStatement(query).current.figures
            assertEquals(
                listOf("5000", "0", "10000", "500", "5500", "15500"),
                listOf(
                    cashFlow.netIncome,
                    cashFlow.openedEarnings,
                    cashFlow.openingCash,
                    cashFlow.financing.total,
                    cashFlow.netChangeInCash,
                    cashFlow.closingCash,
                ).map(::plain),
                language,
            )
            val changes = statements.changesInEquity(query).current.figures
            assertEquals(listOf("10000", "5000", "0", "0", "500", "15500"), rows(changes.total))
            assertEquals(
                listOf("0", "5000", "-5000", "0", "0", "0"),
                rows(changes.unclosedEarnings),
            )
            val earnings = changes.components.single { it.lineCode == "RETAINED_EARNINGS" }
            assertEquals(listOf("10000", "0", "5000", "0", "0", "15000"), rows(earnings.rows))
            assertEquals(0, equity.compareTo(changes.total.closing), language)
        }
    }

    private fun postAcrossBranches(
        fx: AppropriationFixture,
        s: AppropriationFixture.Scenario,
        currency: String,
    ) {
        val other = JournalSchemaFixture(dsl).insertBranch(s.organisationId, "B-2")
        val amount = MonetaryAmount(BigDecimal("500"), currency)
        val receipt =
            fx.reversalFixture.inContext(s.tenant, s.maker) {
                fx.postings.execute("Posting across branches") {
                    engine.post(
                        LedgerPostingRequest(
                            context =
                                AccountingContext(
                                    s.organisationId,
                                    s.tenant.branchId,
                                    s.maker,
                                ),
                            source =
                                AccountingSourceReference(
                                    "savings",
                                    "SAVINGS_DEPOSIT",
                                    uuidV7(),
                                    "seed-${uuidV7()}",
                                ),
                            eventCode = "SAVINGS_DEPOSIT",
                            entryType = JournalEntryType.STANDARD,
                            dates = PostingDateRequest(),
                            financialFacts =
                                listOf(
                                    FinancialFact("AMOUNT", amount),
                                    FinancialFact("AMOUNT", amount, branchId = other),
                                ),
                        ),
                    ) {
                        ResolvedLegs(
                            listOf(
                                PostingLeg(s.tenant.creditAccountId, PostingSide.CREDIT, amount),
                                PostingLeg(
                                    s.tenant.debitAccountId,
                                    PostingSide.DEBIT,
                                    amount,
                                    branchId = other,
                                ),
                            ),
                            null,
                        )
                    }
                }
            }
        assertEquals(2, receipt.journals.size)
    }

    /**
     * A tenant that adopted its market's seeded chart, with the fiscal year [AppropriationFixture]
     * works in. `debitAccountId` is the vault cash and `creditAccountId` the other reserves.
     */
    private fun scenario(
        fx: AppropriationFixture,
        chart: Chart,
    ): AppropriationFixture.Scenario {
        val maker = fx.reversalFixture.newChecker("seed-post-maker-${uuidV7()}")
        val organisationId = tenants.createActiveOrganisation("seedpost", maker, chart.market)
        val checker = administrator(fx, organisationId)
        val third = administrator(fx, organisationId)
        adopt(fx, chart.market.packCode, organisationId, maker, checker)
        val headOffice =
            dsl
                .select(BRANCH.ID)
                .from(BRANCH)
                .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                .and(BRANCH.BRANCH_CODE.eq("HEAD_OFFICE"))
                .fetchOne(BRANCH.ID)!!
        val day = LocalDate.of(YEAR, 6, 15)
        val periodId = fx.reversalFixture.openPeriodCovering(organisationId, day)
        wholeYear(organisationId, periodId, day)

        fun account(code: String) =
            dsl
                .select(GL_ACCOUNT.ID)
                .from(GL_ACCOUNT)
                .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(GL_ACCOUNT.ACCOUNT_CODE.eq(code))
                .fetchOne(GL_ACCOUNT.ID)!!

        fun designated(designation: String) =
            account(
                ChartTemplateSeedV1
                    .accountsOf(chart.market.countryCode)
                    .single { it.designation == designation }
                    .code,
            )
        val tenant =
            JournalReversalFixture.Tenant(
                organisationId = organisationId,
                branchId = headOffice,
                businessDate = day,
                periodId = periodId,
                debitAccountId = account(chart.vaultCash),
                creditAccountId = account(chart.otherReserves),
                checker = checker,
            )
        return AppropriationFixture.Scenario(
            tenant,
            AppropriationFixture.People(maker, checker, third),
            YEAR,
            AppropriationFixture.Accounts(
                income = account(chart.loanInterest),
                expense = account(chart.depositInterest),
                retained = designated("RETAINED_EARNINGS"),
                statutory = designated("STATUTORY_RESERVE"),
                general = account(chart.otherReserves),
            ),
        )
    }

    private fun adopt(
        fx: AppropriationFixture,
        packCode: String,
        organisationId: UUID,
        maker: UUID,
        checker: UUID,
    ) {
        val templateId =
            database.ownerJdbcTemplate.queryForObject(
                "SELECT t.id FROM public.chart_template t " +
                    "JOIN public.regulatory_pack p ON p.id = t.pack_id " +
                    "WHERE t.status = 'ACTIVE' AND p.pack_code = ?",
                UUID::class.java,
                packCode,
            )!!
        val requested =
            withRequestContext { adoptions.request(organisationId, maker, templateId, "en") }
        withRequestContext {
            fx.postings.execute("chart template approval") {
                adoptions.approve(organisationId, checker, requested.id)
            }
        }
    }

    /** Makes the period the whole year, so that closing it is the year-end close. */
    private fun wholeYear(
        organisationId: UUID,
        periodId: UUID,
        day: LocalDate,
    ) {
        dsl
            .update(ACCOUNTING_FISCAL_YEAR)
            .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(YEAR, 12, 31))
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
            .execute()
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, LocalDate.of(YEAR, 1, 1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, LocalDate.of(YEAR, 12, 31))
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(periodId))
            .execute()
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, day)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .execute()
    }

    private fun administrator(
        fx: AppropriationFixture,
        organisationId: UUID,
    ): UUID {
        val id = fx.reversalFixture.newChecker("seed-post-admin-${uuidV7()}")
        tenants.grantTenantAdmin(organisationId, id)
        return id
    }

    /** The accounts of one market's seeded chart that the scenario posts to. */
    private class Chart(
        val market: TenantMarket,
        val vaultCash: String,
        val otherReserves: String,
        val loanInterest: String,
        val depositInterest: String,
        val languages: List<String> = emptyList(),
    )

    private companion object {
        const val YEAR = 2087
    }
}
