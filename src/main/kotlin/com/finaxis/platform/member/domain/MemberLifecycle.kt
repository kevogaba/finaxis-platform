package com.finaxis.platform.member.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.util.UUID

/** The states of a member, from application to exit (ADR 0062 W1). */
enum class MemberStatus {
    /** Captured, editable by its author. */
    DRAFT,

    /** Sent for verification; identifiers are live. */
    SUBMITTED,

    /** Awaiting the checker. */
    UNDER_REVIEW,

    /** Accepted, not yet admitted. */
    APPROVED,

    /** A member in good standing. */
    ACTIVE,

    /** Inactive for the dormancy period. */
    DORMANT,

    /** Suspended. */
    SUSPENDED,

    /** Leaving; clearance under way. */
    EXITING,

    /** Left. Terminal. */
    EXITED,

    /** Refused. Terminal. */
    REJECTED,

    /** Given up by the applicant. Terminal. */
    WITHDRAWN,
}

/**
 * The named changes of W1. A transition name has one source state, so a change with several
 * sources or targets has one name for each.
 */
enum class MemberTransition {
    /** Capture is complete; the application is sent for checking. */
    SUBMIT,

    /** The applicant gives up before submitting. */
    WITHDRAW,

    /** Verification passed. */
    VERIFY,

    /** Verification failed or the application is sent back. */
    RETURN_UNVERIFIED,

    /** The checker sends the application back. */
    RETURN,

    /** The checker refuses it. */
    REJECT,

    /** The checker accepts it; admission is a separate act. */
    APPROVE,

    /** Admission: the number is allocated and the fee posts with it. */
    ADMIT,

    /** The applicant gives up before admission. */
    WITHDRAW_APPROVED,

    /** The dormancy job. */
    MARK_DORMANT,

    /** A dormant member becomes active again. */
    REACTIVATE,

    /** Suspension. */
    SUSPEND,

    /** The suspension is lifted. */
    LIFT_SUSPENSION,

    /** An active member asks to leave. */
    REQUEST_EXIT,

    /** A dormant member asks to leave. */
    REQUEST_EXIT_DORMANT,

    /** A suspended member asks to leave. */
    REQUEST_EXIT_SUSPENDED,

    /** An exit request is withdrawn; the member was active. */
    WITHDRAW_EXIT_TO_ACTIVE,

    /** Withdrawn; the member was dormant. */
    WITHDRAW_EXIT_TO_DORMANT,

    /** Withdrawn; the member was suspended. */
    WITHDRAW_EXIT_TO_SUSPENDED,

    /** Every product has cleared and a checker completes. */
    COMPLETE_EXIT,

    /** A legacy import brings in an active member; only the import's applier takes it (#549). */
    IMPORT_ACTIVE,

    /** As [IMPORT_ACTIVE], a dormant member. */
    IMPORT_DORMANT,

    /** As [IMPORT_ACTIVE], a member who has left. */
    IMPORT_EXITED,
}

/** A member as the transition executor sees it; the tenant travels in the command. */
class MemberAggregate(
    val memberId: UUID,
    initialStatus: MemberStatus,
) : Transitionable<MemberStatus> {
    override val aggregateId: String = memberId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: MemberStatus = initialStatus
        private set

    override fun transitionTo(state: MemberStatus) {
        this.state = state
    }

    /** Identifies member rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "MEMBER"
    }
}

/**
 * The member state machine (ADR 0062 W1, with the owner's O2 changes). Guards, the maker-checker
 * rule and events arrive with the services that drive each transition.
 */
object MemberLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH: TransitionGraph<MemberStatus, MemberTransition, MemberAggregate> =
        TransitionGraph(
            listOf(
                definition(
                    MemberTransition.SUBMIT,
                    MemberStatus.DRAFT,
                    MemberStatus.SUBMITTED,
                ),
                definition(
                    MemberTransition.WITHDRAW,
                    MemberStatus.DRAFT,
                    MemberStatus.WITHDRAWN,
                ),
                definition(
                    MemberTransition.VERIFY,
                    MemberStatus.SUBMITTED,
                    MemberStatus.UNDER_REVIEW,
                ),
                definition(
                    MemberTransition.RETURN_UNVERIFIED,
                    MemberStatus.SUBMITTED,
                    MemberStatus.DRAFT,
                ),
                definition(
                    MemberTransition.RETURN,
                    MemberStatus.UNDER_REVIEW,
                    MemberStatus.DRAFT,
                ),
                definition(
                    MemberTransition.REJECT,
                    MemberStatus.UNDER_REVIEW,
                    MemberStatus.REJECTED,
                ),
                definition(
                    MemberTransition.APPROVE,
                    MemberStatus.UNDER_REVIEW,
                    MemberStatus.APPROVED,
                ),
                definition(
                    MemberTransition.ADMIT,
                    MemberStatus.APPROVED,
                    MemberStatus.ACTIVE,
                ),
                definition(
                    MemberTransition.WITHDRAW_APPROVED,
                    MemberStatus.APPROVED,
                    MemberStatus.WITHDRAWN,
                ),
                definition(
                    MemberTransition.MARK_DORMANT,
                    MemberStatus.ACTIVE,
                    MemberStatus.DORMANT,
                ),
                definition(
                    MemberTransition.REACTIVATE,
                    MemberStatus.DORMANT,
                    MemberStatus.ACTIVE,
                ),
                definition(
                    MemberTransition.SUSPEND,
                    MemberStatus.ACTIVE,
                    MemberStatus.SUSPENDED,
                ),
                definition(
                    MemberTransition.LIFT_SUSPENSION,
                    MemberStatus.SUSPENDED,
                    MemberStatus.ACTIVE,
                ),
                definition(
                    MemberTransition.REQUEST_EXIT,
                    MemberStatus.ACTIVE,
                    MemberStatus.EXITING,
                ),
                definition(
                    MemberTransition.REQUEST_EXIT_DORMANT,
                    MemberStatus.DORMANT,
                    MemberStatus.EXITING,
                ),
                definition(
                    MemberTransition.REQUEST_EXIT_SUSPENDED,
                    MemberStatus.SUSPENDED,
                    MemberStatus.EXITING,
                ),
                definition(
                    MemberTransition.WITHDRAW_EXIT_TO_ACTIVE,
                    MemberStatus.EXITING,
                    MemberStatus.ACTIVE,
                ),
                definition(
                    MemberTransition.WITHDRAW_EXIT_TO_DORMANT,
                    MemberStatus.EXITING,
                    MemberStatus.DORMANT,
                ),
                definition(
                    MemberTransition.WITHDRAW_EXIT_TO_SUSPENDED,
                    MemberStatus.EXITING,
                    MemberStatus.SUSPENDED,
                ),
                definition(
                    MemberTransition.COMPLETE_EXIT,
                    MemberStatus.EXITING,
                    MemberStatus.EXITED,
                ),
                definition(
                    MemberTransition.IMPORT_ACTIVE,
                    MemberStatus.DRAFT,
                    MemberStatus.ACTIVE,
                ),
                definition(
                    MemberTransition.IMPORT_DORMANT,
                    MemberStatus.DRAFT,
                    MemberStatus.DORMANT,
                ),
                definition(
                    MemberTransition.IMPORT_EXITED,
                    MemberStatus.DRAFT,
                    MemberStatus.EXITED,
                ),
            ),
        )

    private fun definition(
        transition: MemberTransition,
        from: MemberStatus,
        to: MemberStatus,
    ) = TransitionDefinition<MemberStatus, MemberTransition, MemberAggregate>(
        transition = transition,
        from = from,
        to = to,
    )
}
