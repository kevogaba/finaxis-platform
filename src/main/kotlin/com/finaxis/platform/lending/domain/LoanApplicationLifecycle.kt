package com.finaxis.platform.lending.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.util.UUID

/** The states of a loan application (ADR 0069 N4). */
enum class LoanApplicationStatus {
    /** Written down; whoever wrote it may still change it. */
    DRAFT,

    /** Handed in. The first stage opens in the same act, so nobody finds one here. */
    SUBMITTED,

    /** Going through the stages of its route. */
    IN_REVIEW,

    /** The last stage passed. The offer is made in the same act. */
    APPROVED,

    /** Waiting for the applicant to accept. */
    OFFERED,

    /** Accepted, not yet paid out. */
    ACCEPTED,

    /** Paid out. */
    DISBURSED,

    /** Refused. */
    REJECTED,

    /** Taken back. */
    WITHDRAWN,

    /** Offered and not accepted in time. */
    EXPIRED,
}

/** The moves of a loan application; each starts in one state. */
enum class LoanApplicationTransition {
    /** The applicant's form is complete. */
    SUBMIT,

    /** The route is worked out and its first stage opens. */
    OPEN_REVIEW,

    /** A draft is given up. */
    WITHDRAW,

    /** The applicant changes their mind before a decision. */
    WITHDRAW_IN_REVIEW,

    /** A stage sends it back to be put right. */
    RETURN,

    /** A stage refuses it. */
    REJECT,

    /** The last stage passed. */
    APPROVE,

    /** The offer is made, in the act that approves. */
    OFFER,

    /** Nobody accepted the offer in time. */
    EXPIRE,

    /** The applicant does not want what is offered. */
    WITHDRAW_OFFERED,

    /** The applicant accepts the offer. */
    ACCEPT,

    /** The applicant does not want the loan after all, and nothing of it was paid out. */
    WITHDRAW_ACCEPTED,

    /** The first money goes to the member. */
    DISBURSE,

    /** None of the money reached the member, so the loan is theirs to be paid again. */
    PAYOUT_RETURNED,
}

/** A loan application as the transition executor moves it. */
class LoanApplicationAggregate(
    id: UUID,
    initialStatus: LoanApplicationStatus,
) : Transitionable<LoanApplicationStatus> {
    override val aggregateId: String = id.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: LoanApplicationStatus = initialStatus
        private set

    override fun transitionTo(state: LoanApplicationStatus) {
        this.state = state
    }

    /** What the transition log calls an application. */
    companion object {
        const val AGGREGATE_TYPE = "LOAN_APPLICATION"
    }
}

/** The state machine of a loan application. */
object LoanApplicationLifecycle {
    /** Every legal move. */
    val GRAPH: TransitionGraph<
        LoanApplicationStatus,
        LoanApplicationTransition,
        LoanApplicationAggregate,
    > =
        TransitionGraph(
            listOf(
                move(
                    LoanApplicationTransition.SUBMIT,
                    LoanApplicationStatus.DRAFT,
                    LoanApplicationStatus.SUBMITTED,
                ),
                move(
                    LoanApplicationTransition.OPEN_REVIEW,
                    LoanApplicationStatus.SUBMITTED,
                    LoanApplicationStatus.IN_REVIEW,
                ),
                move(
                    LoanApplicationTransition.WITHDRAW,
                    LoanApplicationStatus.DRAFT,
                    LoanApplicationStatus.WITHDRAWN,
                ),
                move(
                    LoanApplicationTransition.WITHDRAW_IN_REVIEW,
                    LoanApplicationStatus.IN_REVIEW,
                    LoanApplicationStatus.WITHDRAWN,
                ),
                move(
                    LoanApplicationTransition.RETURN,
                    LoanApplicationStatus.IN_REVIEW,
                    LoanApplicationStatus.DRAFT,
                ),
                move(
                    LoanApplicationTransition.REJECT,
                    LoanApplicationStatus.IN_REVIEW,
                    LoanApplicationStatus.REJECTED,
                ),
                move(
                    LoanApplicationTransition.APPROVE,
                    LoanApplicationStatus.IN_REVIEW,
                    LoanApplicationStatus.APPROVED,
                ),
                move(
                    LoanApplicationTransition.OFFER,
                    LoanApplicationStatus.APPROVED,
                    LoanApplicationStatus.OFFERED,
                ),
                move(
                    LoanApplicationTransition.EXPIRE,
                    LoanApplicationStatus.OFFERED,
                    LoanApplicationStatus.EXPIRED,
                ),
                move(
                    LoanApplicationTransition.WITHDRAW_OFFERED,
                    LoanApplicationStatus.OFFERED,
                    LoanApplicationStatus.WITHDRAWN,
                ),
                move(
                    LoanApplicationTransition.ACCEPT,
                    LoanApplicationStatus.OFFERED,
                    LoanApplicationStatus.ACCEPTED,
                ),
                move(
                    LoanApplicationTransition.WITHDRAW_ACCEPTED,
                    LoanApplicationStatus.ACCEPTED,
                    LoanApplicationStatus.WITHDRAWN,
                ),
                move(
                    LoanApplicationTransition.DISBURSE,
                    LoanApplicationStatus.ACCEPTED,
                    LoanApplicationStatus.DISBURSED,
                ),
                move(
                    LoanApplicationTransition.PAYOUT_RETURNED,
                    LoanApplicationStatus.DISBURSED,
                    LoanApplicationStatus.ACCEPTED,
                ),
            ),
        )

    private fun move(
        transition: LoanApplicationTransition,
        from: LoanApplicationStatus,
        to: LoanApplicationStatus,
    ) = TransitionDefinition<
        LoanApplicationStatus,
        LoanApplicationTransition,
        LoanApplicationAggregate,
    >(transition = transition, from = from, to = to)
}
