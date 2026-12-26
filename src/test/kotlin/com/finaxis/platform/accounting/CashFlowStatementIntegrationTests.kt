package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ClassifiedStatementFixture.Account
import com.finaxis.platform.accounting.ClassifiedStatementFixture.Books
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.CashFlowFigures
import com.finaxis.platform.accounting.application.reporting.CashFlowSectionFigures
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatement
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementQuery
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementService
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import com.finaxis.platform.accounting.application.reporting.IncomeStatementQuery
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The indirect cash flow (#526) over the worked example's journals on PostgreSQL, tied to the
 * balance sheet and the income statement, and its refusals.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class CashFlowStatementIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val statements: ClassifiedStatementService,
    private val financial: FinancialStatementService,
    private val projection: DailyBalanceProjectionService,
    private val classifications: GlAccountClassificationStore,
) {
    private val fixture = ClassifiedStatementFixture(dsl, database.ownerDsl)

    @Test
    fun `both years match the worked example and tie to the other statements`() {
        val books = fixture.books("cash-flow-example")
        fixture.workedExample(books)

        assertWorkedExample(books)
        // And again with the projection built, so the balances come from checkpoints.
        listOf(
            "2027-01-31",
            "2027-03-01",
            "2027-06-30",
            "2027-07-01",
            "2027-12-31",
            "2028-03-03",
            "2028-04-01",
        ).forEach { projection.settleDay(books.organisationId, LocalDate.parse(it)) }
        assertWorkedExample(books)
    }

    private fun assertWorkedExample(books: Books) {
        val first = cashFlow(books, "2027-01-01", "2027-12-31").current
        assertEquals(
            listOf(690, 50, 640, -100, 400, -200, 1750, 300, 1000, 2250, 3250).map { "$it" },
            figures(first.figures),
        )
        assertEquals(LocalDate.parse("2027-02-01"), first.dates.coversFrom)
        assertEquals(LocalDate.parse("2027-01-31"), first.dates.booksOpenedOn)
        assertEquals(
            listOf("-700", "500", "60"),
            amounts(first.figures.operating, "LOANS_TO_MEMBERS", "MEMBER_DEPOSITS", "DEPRECIATION"),
        )
        assertEquals(
            listOf("1000", "250", "500", "0"),
            amounts(
                first.figures.financing,
                "BORROWINGS",
                "SHARE_CAPITAL",
                "GRANTS_OTHER_CAPITAL",
                "RESERVES_RETAINED",
            ),
        )
        val second = cashFlow(books, "2028-01-01", "2028-12-31").current
        assertEquals(
            listOf(400, 0, 400, 0, 300, 0, 0, 0, 3250, 300, 3550).map { "$it" },
            figures(second.figures),
        )
        assertEquals(LocalDate.parse("2028-01-01"), second.dates.coversFrom)

        listOf("2027-12-31" to first.figures, "2028-12-31" to second.figures)
            .forEach { (end, figures) ->
                val sheet =
                    financial.balanceSheet(
                        BalanceSheetQuery(books.organisationId, books.actor, LocalDate.parse(end)),
                    )
                val cash =
                    sheet.assets.lines
                        .filter { it.accountId in setOf(books.id("bank"), books.id("usdBank")) }
                        .fold(BigDecimal.ZERO) { sum, line -> sum.add(line.amount) }
                assertEquals(0, cash.compareTo(figures.closingCash), end)
                assertEquals(first.dates.booksOpenedOn, sheet.booksOpenedOn)
                val income =
                    financial.incomeStatement(
                        IncomeStatementQuery(
                            books.organisationId,
                            books.actor,
                            fromDate = LocalDate.parse(end).withDayOfYear(1),
                            toDate = LocalDate.parse(end),
                        ),
                    )
                assertEquals(0, income.netIncome.compareTo(figures.netIncome), end)
            }
        assertEquals(0, second.figures.openingCash.compareTo(first.figures.closingCash))
    }

    @Test
    fun `the comparative is the same statement a year earlier`() {
        val books = fixture.books("cash-flow-comparative")
        fixture.workedExample(books)

        val both = cashFlow(books, "2028-01-01", "2028-12-31", comparative = true)
        val prior = cashFlow(books, "2027-01-01", "2027-12-31")

        assertEquals(prior.current, both.comparative)
        assertNull(cashFlow(books, "2028-01-01", "2028-12-31").comparative)
        // The window of the leap day alone has an empty comparative: every movement is nil.
        val empty =
            checkNotNull(cashFlow(books, "2028-02-29", "2028-02-29", true).comparative)
        assertEquals(LocalDate.parse("2027-03-01"), empty.dates.fromDate)
        assertEquals(LocalDate.parse("2027-02-28"), empty.dates.toDate)
        assertEquals("0", plain(empty.figures.netChangeInCash))

        fun sheet(
            asOf: String,
            comparative: Boolean = false,
        ) = financial.balanceSheet(
            BalanceSheetQuery(
                books.organisationId,
                books.actor,
                LocalDate.parse(asOf),
                comparative = comparative,
            ),
        )
        assertEquals(sheet("2027-12-31"), sheet("2028-12-31", true).comparative)

        fun income(
            year: Int,
            comparative: Boolean = false,
        ) = financial.incomeStatement(
            IncomeStatementQuery(
                books.organisationId,
                books.actor,
                fromDate = LocalDate.of(year, 1, 1),
                toDate = LocalDate.of(year, 12, 31),
                comparative = comparative,
            ),
        )
        assertEquals(income(2027), income(2028, true).comparative)
        assertEquals(LocalDate.parse("2027-02-01"), income(2027).coversFrom)
        val before = income(2026)
        assertEquals(LocalDate.parse("2027-01-31"), before.booksOpenedOn)
        assertNull(before.coversFrom, "the books opened after that year")
    }

    @Test
    fun `a branch shows what it paid for another branch's member`() {
        val books = fixture.books("cash-flow-branches")
        val a = books.tenant.branchId
        val b = fixture.journals.insertBranch(books.organisationId, "B-2")
        fixture.write(
            books,
            ClassifiedStatementFixture.Journal(
                "2028-05-01",
                listOf(
                    ClassifiedStatementFixture.Line("interBranch", 500),
                    ClassifiedStatementFixture.Line("bank", -500),
                ),
                branchId = a,
            ),
        )
        fixture.write(
            books,
            ClassifiedStatementFixture.Journal(
                "2028-05-01",
                listOf(
                    ClassifiedStatementFixture.Line("deposits", 500),
                    ClassifiedStatementFixture.Line("interBranch", -500),
                ),
                branchId = b,
            ),
        )

        fun at(branch: UUID?) =
            cashFlow(books, "2028-01-01", "2028-12-31", branchId = branch).current.figures

        fun read(figures: CashFlowFigures) =
            amounts(figures.operating, "MEMBER_DEPOSITS", "INTER_BRANCH") +
                plain(figures.netChangeInCash)
        assertEquals(listOf("0", "-500", "-500"), read(at(a)))
        assertEquals(listOf("-500", "500", "0"), read(at(b)))
        assertEquals(listOf("-500", "0", "-500"), read(at(null)))
    }

    @Test
    fun `each branch takes its own classes out, the head office's only tenant-wide`() {
        val books = fixture.books("cash-flow-branch-classes")
        val (a, b) = fixture.branchedExample(books)

        fun at(branch: UUID?) =
            figures(cashFlow(books, "2028-01-01", "2028-12-31", branchId = branch).current.figures)

        fun text(vararg values: Int) = values.map { "$it" }
        assertEquals(text(110, 0, 110, -10, 100, 0, 0, 10, 1000, 110, 1110), at(a))
        assertEquals(text(930, 0, 930, -30, 900, 0, 0, 30, 2000, 930, 2930), at(b))
        assertEquals(text(1052, 0, 1052, -45, 1007, 0, 0, 45, 3400, 1052, 4452), at(null))
    }

    @Test
    fun `a revaluation reversed in a later window shows there as an exchange effect`() {
        val books = fixture.books("cash-flow-late-reversal")
        val lines = fixture.revaluation(150, -100, -50)
        val revalued = fixture.post(books, "2027-06-30", lines, "REVALUATION")
        fixture.reverse(books, "2028-01-15", revalued, lines, revalues = true)

        val figures = cashFlow(books, "2028-01-01", "2028-12-31").current.figures

        assertEquals(
            listOf("-50", "0", "-50", "50", "0", "0", "0", "-150", "150", "-150", "0"),
            figures(figures),
        )
    }

    @Test
    fun `an unclassified inactive account refuses the statement and is named, a draft not`() {
        val books = fixture.books("cash-flow-unclassified")
        val other = fixture.books("cash-flow-other-tenant")
        fixture.account(other, Account("theirs", "1999", "ASSET"))
        status(fixture.account(books, Account("draft", "1900", "ASSET")), "DRAFT")

        assertEquals("0", plain(cashFlow(books, "2028-01-01", "2028-12-31").netChange()))

        status(fixture.account(books, Account("idle", "1910", "ASSET")), "INACTIVE")
        val refusal =
            assertFailsWith<ApplicationException> {
                cashFlow(books, "2028-01-01", "2028-12-31")
            }
        assertEquals(PostingErrorCodes.STATEMENT_ACCOUNTS_UNCLASSIFIED, refusal.code)
        assertTrue("1910" in refusal.safeDetail, refusal.safeDetail)
        assertTrue("1999" !in refusal.safeDetail, refusal.safeDetail)
        assertTrue("1900" !in refusal.safeDetail, refusal.safeDetail)
    }

    @Test
    fun `an account follows the line that replaced its own, in its own tenant only`() {
        val books = fixture.tenant("cash-flow-replaced-line")
        val account = fixture.journals.insertAccount(books.organisationId, "1000", "ASSET")
        val pack = RegulatoryBindingTestSupport(dsl, database.ownerDsl).insertPack()
        val lines = ReportingLineFixture(database.ownerDsl)
        val old =
            lines.line(LineRow(pack, effectiveTo = LocalDate.of(2026, 12, 31)))
        val successor =
            lines.line(LineRow(pack, effectiveFrom = LocalDate.of(2027, 1, 1)))
        ReportingLineFixture.classification(dsl, books.organisationId, account, old)

        fun linesOf(
            organisationId: UUID,
            asOf: LocalDate,
        ) = classifications.linesByAccount(
            organisationId,
            pack,
            asOf,
            ClassificationScheme.CASH_FLOW,
        )
        assertEquals(mapOf(account to successor), linesOf(books.organisationId, DAY))
        assertEquals(mapOf(account to old), linesOf(books.organisationId, DAY.minusYears(2)))
        assertEquals(emptyMap(), linesOf(fixture.tenant("cash-flow-third").organisationId, DAY))
    }

    @Test
    fun `the language is the pack's and a period names the window`() {
        val books = fixture.books("cash-flow-period")

        val statement =
            statements.cashFlowStatement(
                ClassifiedStatementQuery(
                    books.organisationId,
                    books.actor,
                    fiscalPeriodId = books.tenant.fiscalPeriodId,
                    comparative = true,
                ),
            )
        assertEquals("en", statement.languageCode)
        assertEquals(books.tenant.fiscalPeriodId, statement.current.dates.fiscalPeriodId)
        assertNull(checkNotNull(statement.comparative).dates.fiscalPeriodId)
        val refusal =
            assertFailsWith<ApplicationException> {
                statements.cashFlowStatement(
                    ClassifiedStatementQuery(
                        books.organisationId,
                        books.actor,
                        fiscalPeriodId = books.tenant.fiscalPeriodId,
                        languageCode = "sw",
                    ),
                )
            }
        assertEquals(PostingErrorCodes.STATEMENT_LANGUAGE_UNAVAILABLE, refusal.code)
    }

    @Test
    fun `share capital stored on a cash line refuses the cash flow by code`() {
        val books = fixture.books("cash-flow-equity-on-cash")
        fixture.account(
            books,
            Account("odd", "3900", "EQUITY", "CASH_EQUIVALENTS", "SHARE_CAPITAL"),
        )
        fixture.transfer(books, "2028-05-01", "bank", "odd", 250)

        val refusal =
            assertFailsWith<ApplicationException> {
                cashFlow(books, "2028-01-01", "2028-12-31")
            }

        assertEquals(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE, refusal.code)
        assertTrue("3900" in refusal.safeDetail, refusal.safeDetail)
    }

    @Test
    fun `a window in the first year of the calendar is answered`() {
        val books = fixture.books("cash-flow-year-one")

        val statement = cashFlow(books, "0001-01-01", "0001-12-31", comparative = true)

        assertEquals("0", plain(statement.netChange()))
        financial.balanceSheet(
            BalanceSheetQuery(
                books.organisationId,
                books.actor,
                LocalDate.parse("0001-01-01"),
                comparative = true,
            ),
        )
    }

    private fun status(
        accountId: UUID,
        status: String,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, status)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    private fun cashFlow(
        books: Books,
        from: String,
        to: String,
        comparative: Boolean = false,
        branchId: UUID? = null,
    ) = statements.cashFlowStatement(
        ClassifiedStatementQuery(
            organisationId = books.organisationId,
            actorId = books.actor,
            branchId = branchId,
            fromDate = LocalDate.parse(from),
            toDate = LocalDate.parse(to),
            comparative = comparative,
        ),
    )

    private fun ClassifiedStatement<CashFlowFigures>.netChange() = current.figures.netChangeInCash

    private fun plain(amount: BigDecimal) = amount.stripTrailingZeros().toPlainString()

    private fun amounts(
        section: CashFlowSectionFigures,
        vararg codes: String,
    ) = codes.map { code -> plain(section.lines.single { it.lineCode == code }.amount) }

    /**
     * Net income, opened earnings, net surplus, unrealised, operating, investing, financing,
     * exchange effect, opening cash, net change and closing cash, in that order.
     */
    private fun figures(figures: CashFlowFigures) =
        with(figures) {
            listOf(
                netIncome,
                openedEarnings,
                netSurplus,
                unrealisedExchangeDifferences,
                operating.total,
                investing.total,
                financing.total,
                exchangeEffectOnCash,
                openingCash,
                netChangeInCash,
                closingCash,
            ).map(::plain)
        }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2028, 12, 31)
    }
}
