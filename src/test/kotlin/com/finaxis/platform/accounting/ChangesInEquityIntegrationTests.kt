package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ClassifiedStatementFixture.Books
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.ChangesInEquityFigures
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementQuery
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementService
import com.finaxis.platform.accounting.application.reporting.EquityRows
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The changes in equity (#526) over the worked example's journals on PostgreSQL, tied to the
 * balance sheet's equity at both ends.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChangesInEquityIntegrationTests(
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val statements: ClassifiedStatementService,
    private val financial: FinancialStatementService,
    private val projection: DailyBalanceProjectionService,
) {
    private val fixture = ClassifiedStatementFixture(dsl, database.ownerDsl)

    @Test
    fun `both years match the worked example and end at the balance sheet's equity`() {
        val books = fixture.books("equity-example")
        fixture.workedExample(books)

        assertWorkedExample(books)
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

        val both = equity(books, 2028, comparative = true)
        assertEquals(equity(books, 2027).current, both.comparative)
    }

    @Test
    fun `each branch shows its own close, the head office's only tenant-wide`() {
        val books = fixture.books("equity-branch-classes")
        val (a, b) = fixture.branchedExample(books)

        fun assertAt(
            branchId: UUID?,
            retained: List<String>,
            statutory: List<String>,
            unclosed: List<String>,
            total: List<String>,
        ) {
            val figures = equity(books, 2028, branchId = branchId).current.figures
            val columns = figures.components.associate { it.lineCode to rows(it.rows) }
            assertEquals(retained, columns["RETAINED_EARNINGS"])
            assertEquals(statutory, columns["STATUTORY_RESERVE"])
            assertEquals(unclosed, rows(figures.unclosedEarnings))
            assertEquals(total, rows(figures.total))
        }
        val nil = text(0, 0, 0, 0, 0, 0)
        assertAt(
            a,
            text(1000, 0, 110, 0, 0, 1110),
            nil,
            text(0, 110, -110, 0, 0, 0),
            text(1000, 110, 0, 0, 0, 1110),
        )
        assertAt(
            b,
            text(2000, 0, 930, 0, 0, 2930),
            nil,
            text(0, 930, -930, 0, 0, 0),
            text(2000, 930, 0, 0, 0, 2930),
        )
        assertAt(
            null,
            text(3400, 0, 1052, -50, 0, 4402),
            text(0, 0, 0, 50, 0, 50),
            text(0, 1052, -1052, 0, 0, 0),
            text(3400, 1052, 0, 0, 0, 4452),
        )
    }

    private fun assertWorkedExample(books: Books) {
        // opening, surplus, year-end close, appropriation, other, closing
        val first = equity(books, 2027).current.figures
        assertColumns(
            first,
            mapOf(
                "SHARE_CAPITAL" to listOf(1200, 0, 0, 0, 250, 1450),
                "GRANTS_DONATIONS" to listOf(0, 0, 0, 0, 500, 500),
                "RETAINED_EARNINGS" to listOf(750, 0, 690, 0, 0, 1440),
            ),
        )
        assertEquals(text(50, 640, -690, 0, 0, 0), rows(first.unclosedEarnings))
        assertEquals(text(2000, 640, 0, 0, 750, 3390), rows(first.total))

        val second = equity(books, 2028).current.figures
        assertColumns(
            second,
            mapOf(
                "GRANTS_DONATIONS" to listOf(500, 0, 0, 52, 0, 552),
                "STATUTORY_RESERVE" to listOf(0, 0, 0, 138, 0, 138),
                "RETAINED_EARNINGS" to listOf(1440, 0, 0, -190, 0, 1250),
            ),
        )
        assertEquals(text(0, 400, 0, 0, 0, 400), rows(second.unclosedEarnings))
        assertEquals(text(3390, 400, 0, 0, 0, 3790), rows(second.total))

        assertEquals(sheetEquity(books, "2027-12-31"), rows(first.total).last())
        assertEquals(sheetEquity(books, "2027-12-31"), rows(second.total).first())
        assertEquals(sheetEquity(books, "2028-12-31"), rows(second.total).last())
    }

    private fun sheetEquity(
        books: Books,
        asOf: String,
    ): String {
        val sheet =
            financial.balanceSheet(
                BalanceSheetQuery(books.organisationId, books.actor, LocalDate.parse(asOf)),
            )
        return sheet.equity.total
            .add(sheet.currentEarnings)
            .stripTrailingZeros()
            .toPlainString()
    }

    private fun assertColumns(
        figures: ChangesInEquityFigures,
        expected: Map<String, List<Int>>,
    ) = expected.forEach { (code, values) ->
        assertEquals(
            values.map { "$it" },
            rows(figures.components.single { it.lineCode == code }.rows),
            code,
        )
    }

    private fun equity(
        books: Books,
        year: Int,
        comparative: Boolean = false,
        branchId: UUID? = null,
    ) = statements.changesInEquity(
        ClassifiedStatementQuery(
            organisationId = books.organisationId,
            actorId = books.actor,
            branchId = branchId,
            fromDate = LocalDate.of(year, 1, 1),
            toDate = LocalDate.of(year, 12, 31),
            comparative = comparative,
        ),
    )

    private fun text(vararg values: Int) = values.map { "$it" }

    private fun rows(rows: EquityRows) =
        listOf(
            rows.opening,
            rows.surplus,
            rows.yearEndClose,
            rows.appropriation,
            rows.otherMovements,
            rows.closing,
        ).map { it.stripTrailingZeros().toPlainString() }
}
