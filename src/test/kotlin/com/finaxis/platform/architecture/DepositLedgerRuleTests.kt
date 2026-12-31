package com.finaxis.platform.architecture

import com.finaxis.platform.deposits.adapter.inbound.web.SavingsWithdrawalController
import com.finaxis.platform.deposits.adapter.inbound.web.WithdrawalNoticeController
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.DepositPositionStore
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.account.DepositWithdrawalService
import com.finaxis.platform.deposits.application.account.EarlyTermEnding
import com.finaxis.platform.deposits.application.account.PayableToSavings
import com.finaxis.platform.deposits.application.account.WithdrawalPayments
import com.finaxis.platform.deposits.application.charge.ChargeLedgerPosting
import com.finaxis.platform.deposits.application.charge.DepositChargeStore
import com.finaxis.platform.deposits.application.charge.DepositChargeTask
import com.finaxis.platform.deposits.application.charge.MonthCharges
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestBatches
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestPayments
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestPosting
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestReturns
import com.finaxis.platform.deposits.application.declaration.InterestPaymentService
import com.finaxis.platform.deposits.application.declaration.InterestPaymentStore
import com.finaxis.platform.deposits.application.declaration.InterestReversalService
import com.finaxis.platform.deposits.application.instruction.StandingInstructionExecution
import com.finaxis.platform.deposits.application.instruction.StandingInstructionTask
import com.finaxis.platform.deposits.application.interest.EarnedInterestStore
import com.finaxis.platform.deposits.application.interest.InterestAccruals
import com.finaxis.platform.deposits.application.interest.InterestLedgerPosting
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.leaving.DepositRefunds
import com.finaxis.platform.deposits.application.leaving.LeaverAccounts
import com.finaxis.platform.deposits.application.leaving.LeaverInterest
import com.finaxis.platform.deposits.application.leaving.OffsetPayment
import com.finaxis.platform.deposits.application.leaving.RefundReturns
import com.finaxis.platform.deposits.application.opening.BosaOpeningDetail
import com.finaxis.platform.deposits.application.opening.DepositOpeningDetail
import com.finaxis.platform.deposits.application.opening.DepositOpeningJudge
import com.finaxis.platform.deposits.application.opening.DepositOpeningService
import com.finaxis.platform.deposits.application.opening.DepositOpeningStore
import com.finaxis.platform.deposits.application.opening.SavingsInterestOpeningDetail
import com.finaxis.platform.deposits.application.opening.SavingsOpeningDetail
import com.finaxis.platform.deposits.application.term.FinalInterest
import com.finaxis.platform.deposits.application.term.TermEndings
import com.finaxis.platform.deposits.application.term.TermMaturities
import com.finaxis.platform.deposits.application.term.TermSettlement
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseApproval
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedReturns
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A deposit balance has one writer (ADR 0068 D5): only [DepositMovementService], and
 * [DepositRemovals] for what a second person decided, moves an account or posts for one, so that no
 * other act of the module can change a balance without its journal. An opening batch moves balances
 * under accounting's own journals (N14), and the interest of a whole product and branch is added in
 * one act (N5).
 */
class DepositLedgerRuleTests {
    @Test
    fun `only the movement service uses what moves a balance`() {
        val movements =
            setOf(DepositMovementService::class.java.name, DepositRemovals::class.java.name)

        // The movement service runs the posting of a dividend or a loan, as it moves the account.
        assertEquals(
            movements + PayableToSavings::class.java.name,
            usersOf(DepositLedgerPosting::class.java),
        )
        assertEquals(movements, usersOf(DepositPositionStore::class.java))
    }

    @Test
    fun `only the opening services use what opens the accounts of a batch`() {
        val opening =
            setOf(
                DepositOpeningService::class.java.name,
                DepositOpeningJudge::class.java.name,
                DepositOpeningDetail::class.java.name,
                BosaOpeningDetail::class.java.name,
                SavingsOpeningDetail::class.java.name,
                SavingsInterestOpeningDetail::class.java.name,
            )

        assertEquals(opening, usersOf(DepositOpeningStore::class.java))
    }

    @Test
    fun `only the interest services use what accounts earn and what posts it`() {
        val interest =
            setOf(InterestAccruals::class.java.name, InterestPayments::class.java.name)

        assertEquals(interest, usersOf(EarnedInterestStore::class.java))
        assertEquals(interest, usersOf(InterestLedgerPosting::class.java))
    }

    @Test
    fun `only the declaration's own steps post, pay and take back declared interest`() {
        assertEquals(
            setOf(
                DeclaredInterestBatches::class.java.name,
                DeclaredInterestPayments::class.java.name,
                DeclaredInterestReturns::class.java.name,
                InterestReversalService::class.java.name,
                LeaverInterest::class.java.name,
            ),
            usersOf(DeclaredInterestPosting::class.java),
        )
        assertEquals(
            setOf(
                InterestPaymentService::class.java.name,
                DeclaredInterestPayments::class.java.name,
                DeclaredInterestReturns::class.java.name,
            ),
            usersOf(InterestPaymentStore::class.java),
        )
    }

    @Test
    fun `no route withdraws non-withdrawable deposits`() {
        val controllers =
            setOf(
                SavingsWithdrawalController::class.java,
                WithdrawalNoticeController::class.java,
            )

        assertEquals(
            controllers.map { it.name }.toSet(),
            usersOf(DepositWithdrawalService::class.java),
        )
        controllers.forEach { controller ->
            val uses =
                ProductionClasses.all.get(controller).directDependenciesFromSelf.map {
                    it.targetClass.name
                }
            assertTrue(SavingsPolicy::class.java.name in uses)
            assertFalse(BosaPolicy::class.java.name in uses, "${controller.simpleName} pays BOSA")
        }
        assertEquals(null, BosaPolicy.withdrawalEvent)
        assertEquals(
            setOf(
                DepositWithdrawalService::class.java.name,
                TermSettlement::class.java.name,
                StandingInstructionExecution::class.java.name,
            ),
            usersOf(WithdrawalPayments::class.java),
        )
    }

    /** Neither checks a permission: the end of a day, or an approved request, asks for them. */
    @Test
    fun `only the end of a day settles a term, and only an approved request ends one early`() {
        assertEquals(
            setOf(TermMaturities::class.java.name),
            usersOf(TermSettlement::class.java),
        )
        assertEquals(setOf(FinalInterest::class.java.name), usersOf(TermEndings::class.java))
        assertEquals(
            setOf(UnclaimedCaseApproval::class.java.name, LeaverAccounts::class.java.name),
            usersOf(FinalInterest::class.java),
        )
        assertEquals(
            setOf("$ACCOUNTS.DepositRequestActs"),
            usersOf(EarlyTermEnding::class.java),
        )
    }

    /** What a second person decided on moves only from their approval. */
    @Test
    fun `only an unclaimed case, a leaving member and an offset move a decided balance`() {
        assertEquals(
            setOf(
                UnclaimedCaseApproval::class.java.name,
                UnclaimedReturns::class.java.name,
                LeaverInterest::class.java.name,
                DepositRefunds::class.java.name,
                RefundReturns::class.java.name,
                OffsetPayment::class.java.name,
            ),
            usersOf(DepositRemovals::class.java),
        )
    }

    /** Neither checks a permission: a month that is over, or a due date, asks for them. */
    @Test
    fun `only the end of a day takes the monthly charges and carries out instructions`() {
        val charges = setOf(MonthCharges::class.java.name)

        assertEquals(charges, usersOf(DepositChargeStore::class.java))
        assertEquals(charges, usersOf(ChargeLedgerPosting::class.java))
        assertEquals(
            setOf(DepositChargeTask::class.java.name),
            usersOf(MonthCharges::class.java),
        )
        assertEquals(
            setOf(StandingInstructionTask::class.java.name),
            usersOf(StandingInstructionExecution::class.java),
        )
    }

    /** The classes that depend on [guarded], but for itself and what is declared beside it. */
    private fun usersOf(guarded: Class<*>): Set<String> =
        ProductionClasses.all
            .get(guarded)
            .directDependenciesToSelf
            .map { it.originClass.outermost() }
            .filterNot { it.isEquivalentTo(guarded) || it.isAssignableTo(guarded) }
            .map { it.name }
            .filterNot { it == "$ACCOUNTS.DepositJournalReversals" }
            .toSet()

    private fun JavaClass.outermost(): JavaClass =
        generateSequence(this) { it.enclosingClass.orElse(null) }.last()

    private companion object {
        const val ACCOUNTS = "com.finaxis.platform.deposits.application.account"
    }
}
