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
