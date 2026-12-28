package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositOpeningBooks
import com.finaxis.platform.deposits.DepositOpeningBooks.Companion.OPENING_DATE
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.TermInstruction
import com.finaxis.platform.jooq.tables.records.DepositTermRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Fixed and call deposits brought in while their term runs (#596, ADR 0068 N7, N14). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TermOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val interest: DepositInterestTask,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `a fixed deposit goes on at its own rate and ends on its own day`() {
        val at = Setting()
        at.bringIn(at.line(FIXED_TERM))

        val running = at.terms().single()
        assertEquals(
            listOf("RUNNING", "36500", "20", "50", "${FIXED_TERM.maturesOn}"),
            listOf(
                running.status,
                running.principal!!.plain(),
                running.ratePercent!!.plain(),
                running.earlyInterestPercent!!.plain(),
                "${running.maturesOn}",
            ),
        )

        at.left(LocalDate.of(2093, 6, 2))

        // The 100 the old books owed and two days at 20 are 140; 21 of it is tax.
        val (ended, next) = at.terms()
        assertEquals("ROLLED", ended.status)
        assertEquals("36500" to "10", next.principal!!.plain() to next.ratePercent!!.plain())
        assertEquals("36619", at.balance())
    }

    @Test
    fun `a term keeps the months it was placed for, from the end of a month too`() {
        val at = Setting()
        val lengths =
            listOf(
                LocalDate.of(2093, 1, 31) to LocalDate.of(2093, 6, 30) to 5,
                LocalDate.of(2093, 3, 31) to LocalDate.of(2093, 6, 30) to 3,
                LocalDate.of(2093, 3, 3) to LocalDate.of(2093, 6, 3) to 3,
                LocalDate.of(2092, 12, 15) to LocalDate.of(2093, 6, 14) to 5,
                LocalDate.of(2093, 5, 20) to LocalDate.of(2093, 6, 10) to 1,
            )
        at.bringIn(
            *lengths
                .mapIndexed { index, (dates, _) ->
                    val (placed, matures) = dates
                    val term = FIXED_TERM.copy(placedOn = placed, maturesOn = matures)
                    at.line(term).copy(lineReference = "OLD-$index")
                }.toTypedArray(),
        )

        assertEquals(
            lengths.map { (dates, months) -> "${dates.first}" to months }.toSet(),
            at.terms().map { "${it.placedOn}" to it.termMonths }.toSet(),
        )
    }

    @Test
    fun `a call deposit is brought in uncalled`() {
        val at = Setting(DepositProductType.CALL)
        at.bringIn(at.line(OpeningTerm(BigDecimal.TEN, FIXED_TERM.placedOn, null, null)))

        val running = at.terms().single()
        assertEquals(7, running.callNoticeDays)
        assertNull(running.maturesOn)
    }

    @Test
    fun `a term leaves with a reversed batch`() {
        val at = Setting()
        val batch = at.bringIn(at.line(FIXED_TERM))

        at.books.reverse(batch)

        assertEquals("0", at.balance())
        assertEquals(listOf("ENDED"), at.terms().map { it.status })
    }

    @Test
    fun `a term is stated for a term deposit, whole, and runs on the opening date`() {
        val at = Setting()
        val batch = at.books.draft()
        listOf(
            null,
            FIXED_TERM.copy(maturesOn = null),
            FIXED_TERM.copy(instruction = null),
            FIXED_TERM.copy(instruction = TermInstruction.PAY_OUT),
            FIXED_TERM.copy(maturesOn = OPENING_DATE),
            FIXED_TERM.copy(placedOn = OPENING_DATE.plusDays(1)),
            FIXED_TERM.copy(ratePercent = BigDecimal("100.5")),
        ).forEach { term ->
            assertEquals("deposits.opening_term_invalid", at.refused(batch, at.line(term)))
        }
        val savings = at.line(FIXED_TERM).copy(depositProductId = at.books.society.savings)
        assertEquals("deposits.opening_term_invalid", at.refused(batch, savings))
    }

    @Test
    fun `moving the opening date past a term's end holds the batch back`() {
        val at = Setting()
        val line = at.line(FIXED_TERM.copy(maturesOn = OPENING_DATE.plusDays(1)))
        val batch = at.stated(line)
        fixture.moveTo(at.books.society, OPENING_DATE.plusDays(3))
        at.books.date(batch, OPENING_DATE.plusDays(2))

        assertFailsWith<ApplicationException> { at.books.submit(batch) }
    }

    private inner class Setting(
        type: DepositProductType = DepositProductType.FIXED,
    ) {
        val books = DepositOpeningBooks(fixture, context, dsl, fixture.society(interestTax = "15"))
        private val member = fixture.member(books.society, "M-0001")
        private val product =
            fixture.product(books.society.tenant, SavingsPolicy, type, "TERM") {
                val fixed = type == DepositProductType.FIXED
                it.copy(
                    interestPayment = InterestPayment.AT_MATURITY,
                    rateTiers = listOf(RateTier(BigDecimal.ZERO, BigDecimal.TEN)),
                    termMonthsMin = 1.takeIf { fixed },
                    termMonthsMax = 12.takeIf { fixed },
                    callNoticeDays = 7.takeUnless { fixed },
                    dormancyMonths = null,
                    earlyInterestPercent = BigDecimal("50"),
                )
            }

        fun line(term: OpeningTerm?) =
            AccountOpeningBalance(
                member,
                product,
                BigDecimal(BALANCE),
                "OLD-1",
                accruedInterest = BigDecimal(OWED),
                term = term,
            )

        /** A draft that states [lines] against their control lines. */
        fun stated(vararg lines: AccountOpeningBalance): UUID =
            books.draft().also { batch ->
                books.detail(batch, SavingsPolicy, *lines)
                val branch = books.society.branch
                val (held, owed) =
                    listOf(BALANCE, OWED).map { "${BigDecimal(it) * lines.size.toBigDecimal()}" }
                books.lines(
                    batch,
                    Triple(AccountRole.SAVINGS_DEPOSITS, branch, held),
                    Triple(AccountRole.INTEREST_PAYABLE, branch, owed),
                )
            }

        fun bringIn(vararg lines: AccountOpeningBalance): UUID =
            stated(*lines).also {
                books.submit(it)
                books.approve(it)
            }

        fun refused(
            batch: UUID,
            line: AccountOpeningBalance,
        ): String =
            assertFailsWith<ApplicationException> { books.detail(batch, SavingsPolicy, line) }.code

        fun left(date: LocalDate) {
            fixture.moveTo(books.society, date.plusDays(1))
            interest.dayLeft(books.society.id, date)
        }

        fun terms(): List<DepositTermRecord> =
            dsl
                .selectFrom(DEPOSIT_TERM)
                .where(DEPOSIT_TERM.ORGANISATION_ID.eq(books.society.id))
                .orderBy(DEPOSIT_TERM.PLACED_ON)
                .fetch()

        fun balance(): String =
            dsl
                .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.ORGANISATION_ID.eq(books.society.id))
                .ledgerBalance!!
                .plain()
    }

    private companion object {
        const val BALANCE = "36500"
        const val OWED = "100"
        val FIXED_TERM =
            OpeningTerm(
                ratePercent = BigDecimal("20"),
                placedOn = LocalDate.of(2093, 3, 3),
                maturesOn = LocalDate.of(2093, 6, 3),
                instruction = TermInstruction.ROLL_PRINCIPAL,
            )

        fun BigDecimal.plain(): String = stripTrailingZeros().toPlainString()
    }
}
