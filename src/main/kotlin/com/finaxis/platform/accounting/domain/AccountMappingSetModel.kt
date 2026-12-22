package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The account-mapping-set lifecycle, matching `chk_gl_account_mapping_set_status` (`V69`, #518).
 *
 * [APPROVED] is the only state in which a set resolves a posting, and an approved set is never
 * edited: a change is a new set. [RETIRED] and [CANCELLED] are terminal. A [DRAFT] is the only
 * state whose mapping rows may change.
 */
enum class AccountMappingSetStatus {
    /** Being prepared. The only state in which the mapping rows may change. */
    DRAFT,

    /** Submitted and awaiting a checker who is not the maker or the submitter. */
    PENDING_APPROVAL,

    /** Approved; the set a posting may resolve its roles through. */
    APPROVED,

    /** Closed deliberately by an approver. Resolves nothing new. */
    RETIRED,

    /** Withdrawn while still a draft, so it never governed anything. Terminal. */
    CANCELLED,
}

/** The named state changes an account mapping set can undergo. */
enum class AccountMappingSetTransition {
    /** Draft to awaiting a checker. The maker's act. */
    SUBMIT,

    /** Awaiting a checker to approved. The checker's act, and never the maker's. */
    APPROVE,

    /** Awaiting a checker back to draft, with a reason. */
    RETURN,

    /** Draft to cancelled: by its author, or by an approver recovering an orphan (R8). */
    CANCEL,

    /** Approved to retired, with a reason. Never by the approver (R8). */
    RETIRE,
}

/** An account mapping set as the transition executor sees it. */
class AccountMappingSetAggregate(
    val setId: UUID,
    initialStatus: AccountMappingSetStatus,
) : Transitionable<AccountMappingSetStatus> {
    override val aggregateId: String = setId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: AccountMappingSetStatus = initialStatus
        private set

    override fun transitionTo(state: AccountMappingSetStatus) {
        this.state = state
    }

    /** Identifies account-mapping-set rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "ACCOUNT_MAPPING_SET"
    }
}

/**
 * The account-mapping-set state machine: the graph of [AccountMappingSetTransition]s the common
 * executor consumes. No `eventFactories`: nothing outside accounting consumes a mapping change,
 * the same reason the posting-rule graph gives none.
 */
object AccountMappingSetLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH: TransitionGraph<
        AccountMappingSetStatus,
        AccountMappingSetTransition,
        AccountMappingSetAggregate,
    > =
        TransitionGraph(
            listOf(
                definition(
                    AccountMappingSetTransition.SUBMIT,
                    AccountMappingSetStatus.DRAFT,
                    AccountMappingSetStatus.PENDING_APPROVAL,
                ),
                definition(
                    AccountMappingSetTransition.APPROVE,
                    AccountMappingSetStatus.PENDING_APPROVAL,
                    AccountMappingSetStatus.APPROVED,
                ),
                definition(
                    AccountMappingSetTransition.RETURN,
                    AccountMappingSetStatus.PENDING_APPROVAL,
                    AccountMappingSetStatus.DRAFT,
                ),
                definition(
                    AccountMappingSetTransition.CANCEL,
                    AccountMappingSetStatus.DRAFT,
                    AccountMappingSetStatus.CANCELLED,
                ),
                definition(
                    AccountMappingSetTransition.RETIRE,
                    AccountMappingSetStatus.APPROVED,
                    AccountMappingSetStatus.RETIRED,
                ),
            ),
        )

    private fun definition(
        transition: AccountMappingSetTransition,
        from: AccountMappingSetStatus,
        to: AccountMappingSetStatus,
    ) = TransitionDefinition<
        AccountMappingSetStatus,
        AccountMappingSetTransition,
        AccountMappingSetAggregate,
    >(transition = transition, from = from, to = to)
}

/** One role of a set and the GL account it resolves to (`gl_account_mapping`, #518). */
data class AccountMapping(
    val role: AccountRole,
    val glAccountId: UUID,
)

/**
 * A named set of account roles for one tenant (`gl_account_mapping_set`, #518, ADR 0061 D2).
 *
 * [submittedBy] and [decidedBy] are the two people the second-person rules compare against the
 * creator; [retiredBy] is the retirer, who is never the approver (ADR 0061 ruling R8).
 */
data class AccountMappingSet(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val status: AccountMappingSetStatus,
    val statusReason: String?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val retiredBy: UUID?,
    val retiredAt: OffsetDateTime?,
    val createdBy: UUID,
    val rowVersion: Long = 0,
)
