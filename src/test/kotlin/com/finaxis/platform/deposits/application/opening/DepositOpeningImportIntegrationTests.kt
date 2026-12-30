package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositOpeningBooks
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositOpeningCsv
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The files that bring a society's member accounts in (#601, ADR 0068 N14). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositOpeningImportIntegrationTests(
    private val dsl: DSLContext,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `two files open every account of the batch, terms and interest included`() {
        val at = Setting()
        at.member("M-0001")
        at.member("M-0002")

        val deposits = at.load(BosaPolicy, "M-0001,DEP,48000,2000", "M-0002,DEP,1000.50,")
        val savings =
            at.load(
                SavingsPolicy,
                "M-0001,SAV,OLD-1,400,14-02-2093,,,,,",
                "M-0001,SAV,OLD-2,100,,,,,,",
                "M-0002,TERM,OLD-3,36500,,99.99,20,01-02-2093,03-08-2093,ROLL_ALL",
            )

        assertEquals(listOf(true, true), listOf(deposits.loaded, savings.loaded))
        assertEquals(deposits.fileTotals.map { it.text() }, deposits.totals.map { it.text() })
        assertEquals("49000.5" to 2L, deposits.total())
        assertEquals("37000" to 3L, savings.total())
        at.approve("49000.50", "37000", "99.99")
        assertEquals(
            listOf("100", "1000.5", "36500", "400", "48000"),
            at.balances().sorted(),
        )
        val term = dsl.fetchSingle(DEPOSIT_TERM, DEPOSIT_TERM.ORGANISATION_ID.eq(at.id))
        assertEquals("20", term.ratePercent!!.stripTrailingZeros().toPlainString())
    }

    @Test
    fun `a batch whose control line differs from the file is not submitted`() {
        val at = Setting()
        at.member("M-0001")
        at.load(BosaPolicy, "M-0001,DEP,48000,")

        assertFailsWith<ApplicationException> { at.approve("47999.99") }
    }

    @Test
    fun `a file at fault loads nothing and names every row`() {
        val at = Setting()
        at.member("M-0001")
        at.member("M-0002", "EXITING")

        val report =
            at.load(
                SavingsPolicy,
                "M-0001,SAV,OLD-1,400,,,,,,",
                "M-0001,SAV,OLD-1,10,,,,,,",
                "M-0002,SAV,OLD-2,10,,,,,,",
                "M-0009,SAV,OLD-3,10,,,,,,",
                "M-0001,DEP,OLD-4,10,,,,,,",
                "M-0001,SAV,OLD-5,10.001,,,,,,",
                "M-0001,SAV,OLD-6,10,01-06-2093,,,,,",
                "M-0001,TERM,OLD-7,10,,,,,,",
                "M-0001,TERM,OLD-8,10,,,20,,,ROLL_ALL",
                "M-0001,SAV,OLD-9,ten,,,,,,",
            )

        assertFalse(report.loaded)
        assertEquals(10, report.rowCount)
        assertEquals(
            listOf(
                3 to "deposits.opening_line_repeated",
                4 to "member_unknown",
                5 to "member_unknown",
                6 to "product_unknown",
                7 to "deposits.amount_invalid",
                8 to "deposits.opening_last_use_invalid",
                9 to "deposits.opening_term_invalid",
                10 to "value_missing",
                11 to "amount_invalid",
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
        at.member("M-0002")

        val checked = at.load(BosaPolicy, "M-0001,DEP,100,", checkOnly = true)

        assertFalse(checked.loaded)
        assertEquals("100" to 1L, checked.total())
        assertEquals(0, at.stated())

        at.load(BosaPolicy, "M-0001,DEP,100,")
        val second = at.load(BosaPolicy, "M-0002,DEP,50,", "M-0001,DEP,70,")
        assertEquals("120" to 2L, second.total())
        val third = at.load(BosaPolicy, "M-0001,DEP,0,")
        assertEquals("50" to 1L, third.totals.single().text())
        assertTrue(third.fileTotals.isEmpty())
    }

    private fun DepositOpeningTotal.text() = amount.stripTrailingZeros().toPlainString() to accounts

    private fun DepositImportReport.total() = fileTotals.single().text()

    private inner class Setting {
        private val society = fixture.society(interestTax = "15")
        private val books = DepositOpeningBooks(fixture, context, dsl, society)
        private val batch = books.draft()
        val id: UUID = society.id

        init {
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.FIXED, "TERM") {
                it.copy(
                    interestPayment = InterestPayment.AT_MATURITY,
                    rateTiers = listOf(RateTier(BigDecimal.ZERO, BigDecimal.TEN)),
                    termMonthsMin = 1,
                    termMonthsMax = 12,
                    dormancyMonths = null,
                    earlyInterestPercent = BigDecimal("50"),
                )
            }
        }

        fun member(
            number: String,
            status: String = "ACTIVE",
        ) = fixture.member(society, number, status)

        fun load(
            policy: FamilyPolicy,
            vararg rows: String,
            checkOnly: Boolean = false,
        ): DepositImportReport {
            val header = DepositOpeningCsv.header(policy.openingColumns)
            val csv = (listOf(header) + rows).joinToString("\n")
            return books.load(batch, policy, csv, checkOnly)
        }

        /** Submits and approves the batch with these lines of the control accounts. */
        fun approve(
            deposits: String,
            savings: String? = null,
            interest: String? = null,
        ) {
            val lines =
                listOfNotNull(
                    Triple(AccountRole.MEMBER_DEPOSITS, society.branch, deposits),
                    savings?.let { Triple(AccountRole.SAVINGS_DEPOSITS, society.branch, it) },
                    interest?.let { Triple(AccountRole.INTEREST_PAYABLE, society.branch, it) },
                )
            books.lines(batch, *lines.toTypedArray())
            books.submit(batch)
            books.approve(batch)
        }

        fun balances(): List<String> =
            dsl
                .select(DEPOSIT_BALANCE.LEDGER_BALANCE)
                .from(DEPOSIT_BALANCE)
                .join(DEPOSIT_ACCOUNT)
                .on(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID))
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(id))
                .fetch { it.value1()!!.stripTrailingZeros().toPlainString() }

        fun stated(): Int =
            dsl.fetchCount(DEPOSIT_OPENING_LINE, DEPOSIT_OPENING_LINE.ORGANISATION_ID.eq(id))
    }
}
