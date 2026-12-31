package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanOpeningBooks
import com.finaxis.platform.lending.domain.LoanOpeningCsv
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The files that bring a society's running loans in (#618, ADR 0069 N17). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanOpeningImportIntegrationTests(
    private val dsl: DSLContext,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `an approved file opens its loans, and its totals are the batch's lines`() {
        val at = Setting()
        at.member("M-0001")
        at.member("M-0002")

        val report = at.load(at.late("M-0001", "OLD-1"), at.current("M-0002", "OLD-2"))

        assertTrue(report.loaded, "${report.problems}")
        assertEquals(report.fileTotals.map { it.text() }, report.totals.map { it.text() })
        assertEquals(listOf("2", "11000", "70", "35"), report.totals.single().text())
        at.books.lines(at.batch, "11000", "70", "35")
        at.books.submit(at.batch)
        at.books.approve(at.batch)
        assertEquals(mapOf("OLD-1" to "8000", "OLD-2" to "3000"), at.owed())
    }

    @Test
    fun `a file at fault loads nothing and names every row`() {
        val at = Setting()
        at.member("M-0001")
        at.member("M-0002", "EXITING")

        val report =
            at.load(
                at.late("M-0001", "OLD-1"),
                at.late("M-0001", "OLD-1"),
                at.late("M-0002", "OLD-2"),
                at.late("M-0009", "OLD-3"),
                at.late("M-0001", "OLD-4").replace(",${at.product},", ",NONE,"),
                at.late("M-0001", "OLD-5").replace(",8000,", ",13000,"),
                at.late("M-0001", "OLD-6").replace("30-04-2093", ""),
                at.late("M-0001", "OLD-7").replace(",7,30-06-2093", ",7,"),
                at.late("M-0001", "OLD-8").replace(",8000,", ",eight,"),
                at.late("M-0001", "OLD-9").replace("30-11-2092", ""),
            )

        assertFalse(report.loaded)
        assertEquals(10, report.rowCount)
        assertEquals(
            listOf(
                3 to "lending.opening_number_repeated",
                4 to "member_unknown",
                5 to "member_unknown",
                6 to "product_unknown",
                7 to "lending.opening_amount_invalid",
                8 to "lending.opening_date_invalid",
                9 to "lending.opening_instalments_invalid",
                10 to "amount_invalid",
                11 to "value_missing",
            ),
            report.problems.map { it.row to it.code },
        )
        assertTrue(report.fileTotals.isEmpty() && report.totals.isEmpty())
        assertEquals(0, at.stated())
    }

    @Test
    fun `a check loads nothing, and a second file replaces what it states again`() {
        val at = Setting()
        at.member("M-0001")
        val first = at.current("M-0001", "OLD-1")

        val checked = at.load(first, checkOnly = true)

        assertFalse(checked.loaded)
        assertEquals("3000", checked.fileTotals.single().text()[1])
        assertEquals(0, at.stated())

        at.load(first)
        val second = at.load(at.current("M-0001", "OLD-2"), first.replace(",3000,", ",2000,"))
        assertEquals(listOf("2", "5000", "0", "0"), second.totals.single().text())
        val third = at.load(first.replace(",3000,", ",0,"))
        assertEquals(listOf("1", "3000", "0", "0"), third.totals.single().text())
        assertTrue(third.fileTotals.isEmpty())
    }

    private fun LoanOpeningTotal.text() =
        listOf("$loans") + listOf(principal, accruedInterest, fees).map { it.plain() }

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private inner class Setting {
        val books = LoanOpeningBooks(fixture, context, dsl)
        val batch = books.draft()
        private val society: UUID = books.at.tenant.id
        val product: String =
            dsl.fetchSingle(LOAN_PRODUCT, LOAN_PRODUCT.ID.eq(books.at.product)).code!!

        fun member(
            number: String,
            status: String? = null,
        ) {
            val member = fixture.lending.member(books.at.tenant, number)
            status?.let {
                dsl
                    .update(MEMBER)
                    .set(MEMBER.STATUS, it)
                    .where(MEMBER.ID.eq(member))
                    .execute()
            }
        }

        /** The loan of [LoanOpeningBooks.late], as a row. */
        fun late(
            member: String,
            number: String,
        ) = "$member,$product,$number,30-11-2092,12000,8000,70,25,10,1000,40,30-04-2093,12,7," +
            "30-06-2093,,"

        /** The loan of [LoanOpeningBooks.current], as a row. */
        fun current(
            member: String,
            number: String,
        ) = "$member,$product,$number,30-11-2092,5000,3000,,,,,,,12,3,30-06-2093,,"

        fun load(
            vararg rows: String,
            checkOnly: Boolean = false,
        ): LoanImportReport {
            val csv = (listOf(LoanOpeningCsv.HEADER) + rows).joinToString("\n")
            return books.load(batch, csv, checkOnly)
        }

        /** The principal owed on each loan, by its number. */
        fun owed(): Map<String, String> =
            dsl
                .select(LOAN_ACCOUNT.LOAN_NUMBER, LOAN_BALANCE.PRINCIPAL_OUTSTANDING)
                .from(LOAN_BALANCE)
                .join(LOAN_ACCOUNT)
                .on(LOAN_ACCOUNT.ID.eq(LOAN_BALANCE.LOAN_ACCOUNT_ID))
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(society))
                .fetch()
                .associate { (number, principal) -> number!! to principal!!.plain() }

        fun stated(): Int =
            dsl.fetchCount(LOAN_OPENING_LINE, LOAN_OPENING_LINE.ORGANISATION_ID.eq(society))
    }
}
