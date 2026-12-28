package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The surplus appropriation's lifecycle, matching `chk_surplus_appropriation_status` (V74). */
enum class AppropriationStatus {
    /** Being prepared by its maker. The only state in which it may change. */
    DRAFT,

    /** Submitted and awaiting a checker who is neither the maker nor the submitter. */
    PENDING_APPROVAL,

    /** Approved: its `APPROPRIATION` journal is posted. */
    POSTED,

    /** Withdrawn by its maker. Terminal. */
    CANCELLED,

    /** Reversed after posting. Terminal. */
    REVERSED,
}

/** The named state changes a surplus appropriation can undergo (ADR 0061 W5). */
enum class AppropriationTransition {
    /** Draft to awaiting a checker. The maker's act. */
    SUBMIT,

    /** Awaiting a checker to posted: the checker's act, and the posting in one transaction. */
    APPROVE,

    /** Awaiting a checker back to draft, with a reason. */
    REJECT,

    /** Draft to cancelled. Terminal. */
    CANCEL,

    /** Posted to reversed. Terminal. */
    REVERSE,
}

/** A surplus appropriation as the transition executor sees it. */
class AppropriationAggregate(
    val appropriationId: UUID,
    initialStatus: AppropriationStatus,
) : Transitionable<AppropriationStatus> {
    override val aggregateId: String = appropriationId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: AppropriationStatus = initialStatus
        private set

    override fun transitionTo(state: AppropriationStatus) {
        this.state = state
    }

    /** Identifies appropriation rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "SURPLUS_APPROPRIATION"
    }
}

/** The appropriation state machine. `APPROVE` is the only path to `POSTED`, and it posts. */
object AppropriationLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH:
        TransitionGraph<AppropriationStatus, AppropriationTransition, AppropriationAggregate> =
        TransitionGraph(
            listOf(
                definition(
                    AppropriationTransition.SUBMIT,
                    AppropriationStatus.DRAFT,
                    AppropriationStatus.PENDING_APPROVAL,
                ),
                definition(
                    AppropriationTransition.APPROVE,
                    AppropriationStatus.PENDING_APPROVAL,
                    AppropriationStatus.POSTED,
                ),
                definition(
                    AppropriationTransition.REJECT,
                    AppropriationStatus.PENDING_APPROVAL,
                    AppropriationStatus.DRAFT,
                ),
                definition(
                    AppropriationTransition.CANCEL,
                    AppropriationStatus.DRAFT,
                    AppropriationStatus.CANCELLED,
                ),
                definition(
                    AppropriationTransition.REVERSE,
                    AppropriationStatus.POSTED,
                    AppropriationStatus.REVERSED,
                ),
            ),
        )

    private fun definition(
        transition: AppropriationTransition,
        from: AppropriationStatus,
        to: AppropriationStatus,
    ) = TransitionDefinition<AppropriationStatus, AppropriationTransition, AppropriationAggregate>(
        transition = transition,
        from = from,
        to = to,
    )
}

/** Where an appropriation's surplus figure comes from. */
enum class SurplusSource {
    /** Read from the year's `CLOSING` journals. */
    LEDGER,

    /** Declared by the maker, for a year the ledger holds no close of (before go-live). */
    DECLARED,
}

/** The kind of a credit line, matching `chk_surplus_appropriation_line_kind`. */
enum class AppropriationLineKind {
    /** The transfer to the statutory reserve, held to the pack's minimum. At most one. */
    STATUTORY_RESERVE,

    /** A transfer to any other reserve. */
    RESERVE_TRANSFER,

    /** What the members' dividend may draw on (#559). At most one. */
    DIVIDEND,

    /** What the interest on members' deposits may draw on (#593). At most one. */
    DEPOSIT_INTEREST,
}

/** One credit line: [amount] of the functional currency out of retained earnings. */
data class AppropriationLine(
    val lineNumber: Int,
    val kind: AppropriationLineKind,
    val accountId: UUID,
    val amount: BigDecimal,
)

/**
 * One year's surplus appropriation (#524, ADR 0061 D11).
 *
 * [netSurplus] is credit positive, so a loss is negative. [minimumPercent] and [packVersionId] are
 * what the statutory minimum was judged by, recorded at approval. [createdBy] is the maker;
 * [submittedBy] the latest submitter; [decidedBy] the checker who approved or rejected it last.
 */
data class SurplusAppropriation(
    val id: UUID,
    val organisationId: UUID,
    val yearEndDate: LocalDate,
    val fiscalYearId: UUID?,
    val agmDate: LocalDate,
    val postingDate: LocalDate,
    val surplusSource: SurplusSource,
    val netSurplus: BigDecimal,
    val functionalCurrencyCode: String,
    val minimumPercent: BigDecimal?,
    val packVersionId: UUID?,
    val narrative: String?,
    val status: AppropriationStatus,
    val statusReason: String?,
    val createdBy: UUID,
    val submittedBy: UUID?,
    val submittedAt: Instant?,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val postingRequestId: UUID?,
    val reversedBy: UUID?,
    val reversedAt: Instant?,
    val reversalPostingRequestId: UUID?,
    val rowVersion: Long,
    val lines: List<AppropriationLine>,
)
