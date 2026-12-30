package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * What a receipt can pay into a member's deposits, and what it makes of them (#589, ADR 0068 N3,
 * N4).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositObligationsIntegrationTests(
    private val dsl: DSLContext,
    private val obligations: DepositObligations,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `the by-laws ask for the product before the member has an account, and for it after`() {
        val society = fixture.society()
        fixture.products.approveBylaws(society.tenant, "500")
        val member = fixture.member(society, "M-0001")

        val offered = owed(society, member, society.today.plusMonths(1)).single()
        assertEquals("${society.bosa}", offered.reference)
        assertEquals(society.branch, offered.branchId)
        assertOwes("500", "1000", society.today, offered)

        applied(pay(society, member, offered.reference, "600"))

        val account = accountOf(member)
        val held = owed(society, member, society.today.plusMonths(1)).single()
        assertEquals("$account", held.reference)
        // The product's name, then the number that tells the member's accounts apart.
        val number =
            dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ID.eq(account)).accountNumber
        assertEquals("${offered.name}, $number", held.name)
        assertOwes("0", "400", null, held)
        assertOwes(
            "400",
            "900",
            society.today.plusMonths(1),
            owed(society, member, society.today.plusMonths(2)).single(),
        )
    }

    @Test
    fun `a member admitted within a month is asked from the next one`() {
        val society = fixture.society()
        fixture.products.approveBylaws(society.tenant, "500")
        val member = fixture.member(society, "M-0001", admittedOn = society.today.plusDays(9))

        assertOwes("0", "0", null, owed(society, member, society.today.plusDays(20)).single())
        val next = owed(society, member, society.today.plusMonths(1)).single()
        assertOwes("0", "500", null, next)
    }

    @Test
    fun `only the oldest account is asked by the by-laws, another what the member agreed to`() {
        val society = fixture.society()
        fixture.products.approveBylaws(society.tenant, "500")
        val second =
            fixture.product(society.tenant, BosaPolicy, DepositProductType.MEMBER_DEPOSIT, "EXTRA")
        val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member)
        val extra = fixture.open(society, member, BosaPolicy, second, "700")
        val main = fixture.open(society, member, BosaPolicy, society.bosa)

        val expected =
            owed(society, member, society.today).associate { it.reference to it.expected }
        // The extra account was opened first, so it is the one asked, at the amount agreed to.
        assertEquals(setOf("$savings", "$extra", "$main"), expected.keys)
        assertAmount("700", expected.getValue("$extra"))
        assertAmount("0", expected.getValue("$main"))
        assertAmount("0", expected.getValue("$savings"))
    }

    @Test
    fun `a member may not agree to less than the by-laws ask`() {
        val society = fixture.society()
        fixture.products.approveBylaws(society.tenant, "500")
        val member = fixture.member(society, "M-0001")

        assertEquals(
            "deposits.plan_below_minimum",
            assertFailsWith<InvalidOperationException> {
                fixture.open(society, member, BosaPolicy, society.bosa, "499.99")
            }.code,
        )
        fixture.open(society, member, BosaPolicy, society.bosa, "500")
    }

    @Test
    fun `a member who leaves owes nothing, and a closed account is not offered again`() {
        val society = fixture.society()
        val leaving = fixture.member(society, "M-0001", "EXITING")
        val member = fixture.member(society, "M-0002")
        applied(pay(society, member, "${society.bosa}", "100"))
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "CLOSED")
            .set(DEPOSIT_ACCOUNT.CLOSED_ON, society.today)
            .where(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
            .execute()

        assertEquals(emptyList(), owed(society, leaving, society.today))
        assertEquals(emptyList(), owed(society, member, society.today))
    }

    @Test
    fun `money nothing was due for goes to the oldest open ordinary savings account`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val holiday =
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.HOLIDAY, "HOL") {
                it.copy(withdrawalsFrom = 11, withdrawalsTo = 1)
            }
        assertNull(excess(society, member))
        fixture.openSavings(society, member, holiday)
        assertNull(excess(society, member))
        val (first, next) = List(2) { fixture.openSavings(society, member) }

        assertEquals("$first", excess(society, member)?.reference)
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "FROZEN")
            .where(DEPOSIT_ACCOUNT.ID.eq(first))
            .execute()
        assertEquals("$next", excess(society, member)?.reference)
    }

    @Test
    fun `a payment is applied once and undone with the receipt`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member)
        val first = pay(society, member, "$savings", "250", "receipt-1")

        assertEquals(first, pay(society, member, "$savings", "250", "receipt-1"))
        assertAmount("250", balanceOf(savings))

        val reverser = fixture.officer(society.id, "journal.reverse")
        fixture.posting(society, person = reverser) {
            obligations.reverse(
                ObligationReversal(society.id, reverser, "receipt-1", applied(first), "Wrong"),
            )
        }
        assertAmount("0", balanceOf(savings))
    }

    @Test
    fun `a product whose rule takes the money elsewhere is not ready, and declines`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        assertNull(unready(society))
        dsl
            .update(GL_ACCOUNT)
            .setNull(GL_ACCOUNT.DESIGNATION)
            .where(GL_ACCOUNT.ID.eq(society.tenant.accounts.getValue(AccountRole.CLEARING)))
            .execute()

        assertEquals("BOSA_CONTRIBUTION", unready(society))
        assertEquals(
            ObligationOutcome.Declined("deposits.not_cleared_by_receipts"),
            pay(society, member, "${society.bosa}", "100"),
        )
        assertEquals(
            ObligationOutcome.Declined("deposits.product_not_in_force"),
            pay(society, member, "${uuidV7()}", "100"),
        )
        // A savings product names no account of the member's own.
        assertEquals(
            ObligationOutcome.Declined("deposits.product_not_in_force"),
            pay(society, member, "${society.savings}", "100"),
        )
    }

    private fun unready(society: Society): String? =
        TransactionTemplate(transactionManager).execute {
            obligations.unready(society.id, society.today)
        }

    private fun owed(
        society: Society,
        member: UUID,
        on: LocalDate,
    ): List<Obligation> = obligations.obligationsOf(ObligationQuery(society.id, member, on))

    private fun excess(
        society: Society,
        member: UUID,
    ): Obligation? = obligations.excessTargetOf(ObligationQuery(society.id, member, society.today))

    private fun pay(
        society: Society,
        member: UUID,
        reference: String,
        amount: String,
        payment: String = "receipt-${uuidV7()}",
    ): ObligationOutcome =
        fixture.posting(society) {
            obligations.apply(
                ObligationPayment(
                    society.id,
                    society.cashier,
                    member,
                    reference,
                    BigDecimal(amount),
                    payment,
                ),
            )
        }

    private fun applied(outcome: ObligationOutcome): UUID =
        assertIs<ObligationOutcome.Applied>(outcome).journalEntryId

    private fun accountOf(member: UUID): UUID =
        dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.MEMBER_ID.eq(member)).id!!

    private fun balanceOf(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun assertOwes(
        due: String,
        expected: String,
        since: LocalDate?,
        actual: Obligation,
    ) {
        assertAmount(due, actual.due)
        assertAmount(expected, actual.expected)
        assertEquals(since, actual.dueSince)
    }

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")
}
