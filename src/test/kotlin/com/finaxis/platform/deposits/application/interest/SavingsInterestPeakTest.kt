package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositProductFixture
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.time.measureTime

/**
 * A day and a month's end of a large society's savings (#602): every account earns, and at the
 * month's end every account is paid less the tax, each step timed and the accounts counted.
 *
 * **Not part of `test`, `check` or `qualityGate`.** `./gradlew savingsInterestPeak` runs it alone;
 * `docs/development/savings-interest-peak-test.md` says how to choose the volume and read the
 * result.
 */
@Tag("interest-peak")
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SavingsInterestPeakTest(
    private val dsl: DSLContext,
    private val task: DepositInterestTask,
    private val database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `every account of a large society earns each day and is paid once at the month's end`() {
        val accounts = Integer.getInteger("peak.accounts", LARGE_SOCIETY)
        val society = fixture.society(interestTax = "15")
        plant(society, accounts)

        timed("a day", accounts) { left(society, FIRST) }
        assertEquals(accounts, earning(society))
        timed("the 28 days after it", accounts) { left(society, MONTH_END.minusDays(1)) }
        timed("the month's end", accounts) { left(society, MONTH_END) }

        assertEquals(accounts to accounts, paid(society))
        left(society, MONTH_END)
        assertEquals(accounts to accounts, paid(society), "a month is paid once")
    }

    /** Gives [society] [accounts] members with savings of [SAVED] each, all of one posting. */
    private fun plant(
        society: Society,
        accounts: Int,
    ) {
        val member = fixture.member(society, "M-0000001")
        val account = fixture.openSavings(society, member)
        val total = (SAVED * accounts.toBigDecimal()).toPlainString()
        fixture.credit(society, member, CreditTarget.Account(account), total)
        database.ownerDsl.execute(MEMBERS, accounts, account)
        COPIES.forEach { database.ownerDsl.execute(it, account) }
        database.ownerDsl.execute("ANALYZE")
    }

    private fun left(
        society: Society,
        date: LocalDate,
    ) {
        fixture.moveTo(society, date.plusDays(1))
        task.dayLeft(society.id, date)
    }

    private fun earning(society: Society): Int =
        dsl.fetchCount(
            DEPOSIT_BALANCE,
            DEPOSIT_BALANCE.ORGANISATION_ID
                .eq(society.id)
                .and(DEPOSIT_BALANCE.ACCRUED_INTEREST.gt(BigDecimal.ZERO)),
        )

    /** The accounts that were paid, and the payments: the same number when each was paid once. */
    private fun paid(society: Society): Pair<Int, Int> =
        dsl
            .select(DSL.countDistinct(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID), DSL.count())
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id))
            .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.eq("INTEREST"))
            .fetchSingle()
            .let { it.value1() to it.value2() }

    private fun timed(
        name: String,
        accounts: Int,
        step: () -> Unit,
    ) = println("interest-peak $name: $accounts accounts in ${measureTime(step)}")

    private companion object {
        /** The members of the largest society known, unless the run says otherwise. */
        const val LARGE_SOCIETY = 98_000
        val SAVED: BigDecimal = BigDecimal("1000")
        val FIRST: LocalDate = DepositProductFixture.BUSINESS_DATE
        val MONTH_END: LocalDate = FIRST.withDayOfMonth(FIRST.lengthOfMonth())

        /** Copies the one real saver as many times as asked. */
        const val MEMBERS =
            """
            INSERT INTO member (organisation_id, member_number, member_type, status,
                home_branch_id, display_name, admitted_on, created_at, updated_at)
            SELECT m.organisation_id, 'M-' || lpad(n::text, 7, '0'), m.member_type, m.status,
                m.home_branch_id, 'Peak ' || n, m.admitted_on, m.created_at, m.updated_at
            FROM generate_series(2, ?) n, deposit_account d
            JOIN member m ON m.id = d.member_id
            WHERE d.id = ?
            """

        /** Gives each copy an account and its part of the one posting. */
        val COPIES =
            listOf(
                """
                INSERT INTO deposit_account (organisation_id, member_id, deposit_product_id,
                    deposit_family, branch_id, account_number, status, opened_on, created_at,
                    updated_at)
                SELECT d.organisation_id, m.id, d.deposit_product_id, d.deposit_family, d.branch_id,
                    'S-' || m.member_number, d.status, d.opened_on, d.created_at, d.updated_at
                FROM deposit_account d
                JOIN member m ON m.organisation_id = d.organisation_id AND m.id <> d.member_id
                WHERE d.id = ?
                """,
                """
                UPDATE deposit_movement SET amount = 1000 WHERE deposit_account_id = ?
                """,
                """
                INSERT INTO deposit_movement (organisation_id, deposit_account_id, deposit_family,
                    movement_type, amount, value_date, source_reference, journal_entry_id,
                    created_at)
                SELECT v.organisation_id, a.id, v.deposit_family, v.movement_type, v.amount,
                    v.value_date, v.source_reference, v.journal_entry_id, v.created_at
                FROM deposit_movement v
                JOIN deposit_account a
                    ON a.organisation_id = v.organisation_id AND a.id <> v.deposit_account_id
                WHERE v.deposit_account_id = ?
                """,
                """
                INSERT INTO deposit_balance (deposit_account_id, organisation_id, ledger_balance,
                    accrued_interest, last_member_activity_on, last_movement_id, created_at,
                    updated_at)
                SELECT v.deposit_account_id, v.organisation_id, v.amount, 0, v.value_date, v.id,
                    v.created_at, v.created_at
                FROM deposit_movement d
                JOIN deposit_movement v ON v.organisation_id = d.organisation_id
                    AND v.deposit_account_id <> d.deposit_account_id
                WHERE d.deposit_account_id = ?
                """,
                """
                UPDATE deposit_balance SET ledger_balance = 1000 WHERE deposit_account_id = ?
                """,
            )
    }
}
