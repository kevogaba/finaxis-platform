package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositOpeningBooks
import com.finaxis.platform.deposits.DepositOpeningBooks.Companion.OPENING_DATE
import com.finaxis.platform.deposits.DepositProductFixture
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.DepositBalanceRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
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

/**
 * The interest the old books owed savings accounts, brought in with their balances (#592, ADR 0068
 * N5, N14).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SavingsInterestOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val interest: DepositInterestTask,
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `an account goes on earning from the interest the old books owed it`() {
        val books = books()
        val batch = books.stated("36500", owed = "12.34", control = "12.34")
        books.submit(batch)
        books.approve(batch)

        val opened = balance(books)
        assertEquals(listOf("36500", "12.34"), opened.figures())
        assertEquals(OPENING_DATE, opened.accruedTo)
        val movement =
            dsl.fetchSingle(
                DEPOSIT_MOVEMENT,
                DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(books.society.id),
            )
        assertEquals("12.34", movement.accruedInterestChange!!.plain())

        left(books, OPENING_DATE.plusDays(1))
        assertEquals(listOf("36500", "15.34"), balance(books).figures(), "3 a day more")
    }

    @Test
    fun `interest the old books owed waits for the first terms of the product`() {
        val books = books()
        val batch = books.stated("36500", owed = "12.34", control = "12.34")
        books.submit(batch)
        books.approve(batch)
        fixture.products.publish(
            books.society.tenant,
            OPENING_DATE.plusDays(2),
            DepositProductFixture.ALL_TYPES,
            interestTax = "15",
        )
        database.ownerDsl
            .update(DEPOSIT_PRODUCT_VERSION)
            .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_FROM, LocalDate.of(2093, 7, 5))
            .where(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(books.society.savings))
            .execute()

        left(books, LocalDate.of(2093, 7, 2))
        assertEquals(listOf("36500", "12.34"), balance(books).figures())

        // The first terms pay what waited: 12.34 and the 3 of their first day, less 15%.
        left(books, LocalDate.of(2093, 7, 5))
        assertEquals(listOf("36513.04", "0"), balance(books).figures())
    }

    @Test
    fun `the lines must total the control line for interest`() {
        listOf("12.33", null).forEach { control ->
            val books = books()
            val batch = books.stated("36500", owed = "12.34", control = control)

            val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

            assertEquals("accounting.opening_subledger_detail_mismatch", refused.code)
        }
    }

    @Test
    fun `the interest leaves with a reversed batch, unless more was earned since`() {
        val books = books()
        val first = books.stated("36500", owed = "12.34", control = "12.34")
        books.submit(first)
        books.approve(first)
        books.reverse(first)
        assertEquals(listOf("0", "0"), balance(books).figures())

        val second = books.stated("36500", owed = "12.34", control = "12.34")
        books.submit(second)
        books.approve(second)
        left(books, OPENING_DATE.plusDays(1))

        val refused = assertFailsWith<ApplicationException> { books.reverse(second) }
        assertEquals("accounting.opening_after_first_journal", refused.code)
    }

    @Test
    fun `an amount of interest is whole cents, not negative, and for savings only`() {
        val books = books()
        val batch = books.draft()
        val saved = AccountOpeningBalance(books.member(), books.society.savings, TEN, "OLD-1")
        listOf("-1", "0.001").forEach {
            val refused =
                assertFailsWith<ApplicationException> {
                    books.detail(batch, SavingsPolicy, saved.copy(accruedInterest = BigDecimal(it)))
                }
            assertEquals("deposits.amount_invalid", refused.code)
        }
        val bosa =
            AccountOpeningBalance(
                saved.memberId,
                books.society.bosa,
                TEN,
                accruedInterest = BigDecimal.ONE,
            )
        val refused =
            assertFailsWith<ApplicationException> { books.detail(batch, BosaPolicy, bosa) }
        assertEquals("deposits.opening_line_invalid", refused.code)

        val none =
            books.detail(batch, SavingsPolicy, saved.copy(accruedInterest = BigDecimal.ZERO))
        assertEquals(0, none.single().owedInterest)
        assertNull(dsl.fetchOne(DEPOSIT_BALANCE, own(books)))
    }

    private fun books() = DepositOpeningBooks(fixture, context, dsl)

    private var members = 0

    private fun DepositOpeningBooks.member(): UUID =
        fixture.member(society, "M-${(++members).toString().padStart(4, '0')}")

    /** A draft with one savings account of [amount], owed [owed], against its control lines. */
    private fun DepositOpeningBooks.stated(
        amount: String,
        owed: String,
        control: String?,
    ): UUID {
        val batch = draft()
        detail(
            batch,
            SavingsPolicy,
            AccountOpeningBalance(
                member(),
                society.savings,
                BigDecimal(amount),
                "OLD-1",
                accruedInterest = BigDecimal(owed),
            ),
        )
        val lines =
            listOfNotNull(
                Triple(AccountRole.SAVINGS_DEPOSITS, society.branch, amount),
                control?.let { Triple(AccountRole.INTEREST_PAYABLE, society.branch, it) },
            )
        lines(batch, *lines.toTypedArray())
        return batch
    }

    private fun left(
        books: DepositOpeningBooks,
        date: LocalDate,
    ) {
        fixture.moveTo(books.society, date.plusDays(1))
        interest.dayLeft(books.society.id, date)
    }

    private fun own(books: DepositOpeningBooks) =
        DEPOSIT_BALANCE.ORGANISATION_ID.eq(books.society.id)

    /** The balance of the account that was opened last. */
    private fun balance(books: DepositOpeningBooks): DepositBalanceRecord =
        dsl
            .selectFrom(DEPOSIT_BALANCE)
            .where(own(books))
            .orderBy(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.desc())
            .limit(1)
            .fetchSingle()

    private fun DepositBalanceRecord.figures() =
        listOf(ledgerBalance!!.plain(), accruedInterest!!.plain())

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        val TEN = BigDecimal("10")
    }
}
