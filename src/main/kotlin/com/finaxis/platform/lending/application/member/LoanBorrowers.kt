package com.finaxis.platform.lending.application.member

import com.finaxis.platform.lending.application.accounts.LoanDues
import com.finaxis.platform.lending.application.repayment.LoanRepaymentReader
import com.finaxis.platform.member.GuarantorCheck
import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import org.springframework.stereotype.Component
import java.util.UUID

/** What a member has open in lending, always within one tenant. */
interface LoanBorrowerStore {
    /** Whether a loan of the member runs. */
    fun hasRunningLoan(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean

    /** Whether something the member asked for is neither paid out nor ended. */
    fun hasOpenApplication(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}

/**
 * What lending says of a member who is leaving (#616, ADR 0069 N15). Nobody leaves with a loan or
 * while one is being decided: it is repaid, from their deposits or shares if need be, and an
 * application is withdrawn. There is nothing left to settle then, so the exit only waits. A payout
 * or a new schedule locks the member, as the exit does, so none slips in between.
 */
@Component
class LoanExitClearance(
    private val borrowers: LoanBorrowerStore,
) : MemberExitClearance {
    override val product: String = "lending"

    override fun blockers(exit: MemberExitFacts): Set<String> =
        setOfNotNull(
            LOAN_RUNNING.takeIf {
                borrowers.hasRunningLoan(exit.organisationId, exit.memberId)
            },
            APPLICATION_OPEN.takeIf {
                borrowers.hasOpenApplication(exit.organisationId, exit.memberId)
            },
        )

    override fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) = Unit

    /** Why an exit waits for lending. */
    companion object {
        /** A loan is not repaid. */
        const val LOAN_RUNNING = "loan_running"

        /** An application is not paid out, refused or withdrawn. */
        const val APPLICATION_OPEN = "loan_application_open"
    }
}

/**
 * Whoever is late on a loan of their own guarantees nobody else's (#616). A loan is judged as it
 * is on the business date, because the daily run may be behind it.
 */
@Component
class LoanGuarantorCheck(
    private val loans: LoanRepaymentReader,
) : GuarantorCheck {
    override fun reasons(
        organisationId: UUID,
        memberId: UUID,
    ): Set<String> =
        setOfNotNull(
            LOAN_IN_ARREARS.takeIf {
                loans.ofMember(organisationId, memberId).any { loan ->
                    LoanDues.on(loan.loan, loan.schedule, loan.today).daysPastDue > 0
                }
            },
        )

    /** Why a member may not guarantee. */
    companion object {
        /** An instalment of a loan of theirs is late. */
        const val LOAN_IN_ARREARS = "LOAN_IN_ARREARS"
    }
}
