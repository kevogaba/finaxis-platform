package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.term.DepositTermService
import com.finaxis.platform.deposits.application.term.PlaceTermCommand
import com.finaxis.platform.deposits.application.term.TermMaturity
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.TermInstruction
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.UNCLAIMED_ASSET_CASE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the approval of an unclaimed case does with a fixed deposit that goes on renewing itself,
 * and that it leaves everything or nothing (#599, ADR 0068 N10).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class UnclaimedCaseApprovalIntegrationTests(
    private val dsl: DSLContext,
    private val daily: DormancyDaily,
    private val cases: UnclaimedCaseService,
    private val approvals: UnclaimedCaseApproval,
    private val terms: DepositTermService,
    private val interest: DepositInterestTask,
    private val transactionManager: PlatformTransactionManager,
    context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    private inner class Setting {
        val society = fixture.society(interestTax = "15", unclaimed = RULE)
        val member = fixture.member(society, "M-0001")
        val maker =
            fixture.officer(
                society.id,
                DepositPermissions.UNCLAIMED_ASSET_MANAGE,
                DepositPermissions.SAVINGS_MAINTAIN,
            )
        val checker = fixture.officer(society.id, DepositPermissions.UNCLAIMED_ASSET_APPROVE)

        fun left(date: LocalDate) {
            fixture.moveTo(society, date.plusDays(1))
            interest.dayLeft(society.id, date)
        }

        fun funded(product: UUID = society.savings): UUID =
            fixture.openSavings(society, member, product).also {
                fixture.credit(society, member, CreditTarget.Account(it), "100000")
            }

        fun place(account: UUID) =
            fixture.posting(society, person = maker) {
                terms.place(
                    DepositActor(maker, society.id),
                    SavingsPolicy,
                    account,
                    PlaceTermCommand(1, TermMaturity(TermInstruction.ROLL_ALL)),
                )
            }

        fun instruct(account: UUID) =
            fixture.asOfficer(society, maker, society.branch) {
                terms.instruct(
                    DepositActor(maker, society.id),
                    SavingsPolicy,
                    account,
                    TermMaturity(TermInstruction.ROLL_ALL),
                )
            }

        fun fixed(): UUID =
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.FIXED, "FIX") {
                it.copy(
                    interestPayment = InterestPayment.AT_MATURITY,
                    dormancyMonths = null,
                    earlyInterestPercent = BigDecimal("50"),
                    termMonthsMin = 1,
                    termMonthsMax = 12,
                )
            }

        /** The case of [account], told today and proposed once the day of notice is over. */
        fun proposed(account: UUID): UUID {
            daily.run()
            val case = caseOf(account).id!!
            val today = today(society)
            acting(maker) { cases.notify(it, case, today, null) }
            left(today)
            left(today.plusDays(1))
            acting(maker) { cases.propose(it, case) }
            return case
        }

        fun approve(case: UUID): UnclaimedCase =
            fixture.posting(society, person = checker) {
                approvals.approve(DepositActor(checker, society.id), case)
            }

        private fun <T> acting(
            person: UUID,
            act: (DepositActor) -> T,
        ): T =
            fixture.asOfficer(society, person, society.branch) {
                act(DepositActor(person, society.id))
            }
    }

    @Test
    fun `a deposit that renews itself for years is unclaimed too, and ends without loss`() {
        val at = Setting()
        val account = at.funded(at.fixed())
        at.place(account)
        val monthEnd = LocalDate.of(2093, 6, 30)
        at.left(monthEnd)
        val held = balance(account)
        daily.run()
        assertEquals(0, casesOf(at.society), "it renewed itself only once")
        renewedSince2083(account)

        val case = at.proposed(account)
        assertEquals("RENEWING_TERM", caseOf(account).assetClass)
        assertEquals(LocalDate.of(2093, 7, 1), caseOf(account).presumedOn)
        val settled = at.approve(case)

        assertEquals("0", balance(account).plain())
        val earned = settled.settlement!!.amount - held
        // Two days at 3% on the renewed amount, less 15%: nothing is given up.
        assertEquals("14", earned.plain())
        assertEquals(0, dsl.fetchCount(DEPOSIT_TERM, running(account)))
    }

    @Test
    fun `a member who says what becomes of a term was here`() {
        val at = Setting()
        val account = at.funded(at.fixed())
        at.place(account)
        at.left(LocalDate.of(2093, 6, 30))
        renewedSince2083(account)

        at.instruct(account)
        daily.run()

        assertEquals(0, casesOf(at.society))
        assertEquals(today(at.society), lastSeen(account))
    }

    @Test
    fun `money paid in on the day the case opened is the member's return`() {
        val at = Setting()
        val account = at.funded()
        at.left(at.society.today)
        val opened = today(at.society)
        fixture.silentSince(account, opened.minusMonths(60))
        daily.run()
        assertEquals(opened, caseOf(account).presumedOn)
        fixture.credit(at.society, at.member, CreditTarget.Account(account), "500")
        assertEquals(opened, lastSeen(account))
        val case = at.proposed(account)

        val refused = assertFailsWith<ApplicationException> { at.approve(case) }

        assertEquals("deposits.unclaimed_member_returned", refused.code)
        assertEquals("100500", balance(account).plain())
    }

    @Test
    fun `an approval leaves everything or nothing`() {
        val at = Setting()
        val account = at.funded()
        at.left(at.society.today)
        fixture.silentSince(account, LocalDate.of(2088, 6, 1))
        val case = at.proposed(account)
        val atomicity = atomicity(at.society)

        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            fixture.asOfficer(at.society, at.checker, at.society.branch) {
                approvals.approve(DepositActor(at.checker, at.society.id), case)
            }
            error("the ledger refuses")
        }
        at.approve(case)

        assertEquals("REMITTED", caseOf(account).status)
        val again = assertFailsWith<ApplicationException> { at.approve(case) }
        assertEquals("deposits.unclaimed_state_invalid", again.code)
    }

    /** As if the one term that ended had ended in 2083, and the member had not been seen since. */
    private fun renewedSince2083(account: UUID) {
        database.ownerDsl
            .update(DEPOSIT_TERM)
            .set(DEPOSIT_TERM.PLACED_ON, LocalDate.of(2083, 6, 1))
            .set(DEPOSIT_TERM.MATURES_ON, LocalDate.of(2083, 7, 1))
            .set(DEPOSIT_TERM.ENDED_ON, LocalDate.of(2083, 7, 1))
            .where(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(account))
            .and(DEPOSIT_TERM.STATUS.eq("ROLLED"))
            .execute()
        fixture.silentSince(account, LocalDate.of(2083, 6, 1))
    }

    private fun lastSeen(account: UUID): LocalDate? =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .lastMemberActivityOn

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("unclaimed_asset_case settled") {
                    val settled =
                        UNCLAIMED_ASSET_CASE.ORGANISATION_ID
                            .eq(society.id)
                            .and(UNCLAIMED_ASSET_CASE.MOVEMENT_ID.isNotNull)
                    it.fetchCount(UNCLAIMED_ASSET_CASE, settled).toLong()
                },
                AtomicityProbe("deposit_movement") {
                    val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                },
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun today(society: Society): LocalDate =
        dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.id))
            .fetchSingle()
            .value1()!!

    private fun caseOf(account: UUID) =
        dsl.fetchSingle(UNCLAIMED_ASSET_CASE, UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID.eq(account))

    private fun casesOf(society: Society) =
        dsl.fetchCount(UNCLAIMED_ASSET_CASE, UNCLAIMED_ASSET_CASE.ORGANISATION_ID.eq(society.id))

    private fun running(account: UUID) =
        DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(account).and(DEPOSIT_TERM.STATUS.eq("RUNNING"))

    private fun balance(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        val RULE =
            mapOf(
                "unclaimed_after_months" to "60",
                "unclaimed_after_months_renewing_term" to "120",
                "unclaimed_destination" to "\"AUTHORITY\"",
                "unclaimed_notice_days" to "1",
                "unclaimed_needs_general_meeting" to "false",
            )
    }
}
