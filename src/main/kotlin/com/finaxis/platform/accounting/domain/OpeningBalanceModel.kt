package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The opening-balance batch lifecycle, matching `chk_opening_balance_batch_status` (V71). */
enum class OpeningBatchStatus {
    /** Being prepared by its maker. The only state in which the lines and the date may change. */
    DRAFT,

    /** Submitted and awaiting a checker who is neither the maker nor the submitter. */
    PENDING_APPROVAL,

    /** Approved: one `OPENING` journal per branch is posted. */
    POSTED,

    /** Withdrawn by its maker, or cancelled by an administrator. Terminal. */
    CANCELLED,

    /** Reversed before the tenant trades, by the break-glass path. Terminal. */
    REVERSED,
}

/** The named state changes an opening-balance batch can undergo (ADR 0061 W3). */
enum class OpeningBatchTransition {
    /** Draft to awaiting a checker. The maker's act. */
    SUBMIT,

    /** Awaiting a checker to posted: the checker's act, and the posting in the same transaction. */
    APPROVE,

    /** Awaiting a checker back to draft, with a reason. */
    REJECT,

    /** Awaiting a checker back to draft, taken back by its maker. */
    WITHDRAW,

    /** Draft to cancelled. Terminal. */
    CANCEL,

    /** Posted to reversed. Terminal. Only the break-glass path makes it. */
    REVERSE,
}

/** An opening-balance batch as the transition executor sees it. */
class OpeningBatchAggregate(
    val batchId: UUID,
    initialStatus: OpeningBatchStatus,
) : Transitionable<OpeningBatchStatus> {
    override val aggregateId: String = batchId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: OpeningBatchStatus = initialStatus
        private set

    override fun transitionTo(state: OpeningBatchStatus) {
        this.state = state
    }

    /** Identifies batch rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "OPENING_BALANCE_BATCH"
    }
}

/**
 * The opening-balance state machine. `APPROVE` is the only path to `POSTED`, and it *is* the
 * posting: the transition, the posting request, the journals and the audit row commit together.
 */
object OpeningBatchLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH: TransitionGraph<OpeningBatchStatus, OpeningBatchTransition, OpeningBatchAggregate> =
        TransitionGraph(
            listOf(
                definition(
                    OpeningBatchTransition.SUBMIT,
                    OpeningBatchStatus.DRAFT,
                    OpeningBatchStatus.PENDING_APPROVAL,
                ),
                definition(
                    OpeningBatchTransition.APPROVE,
                    OpeningBatchStatus.PENDING_APPROVAL,
                    OpeningBatchStatus.POSTED,
                ),
                definition(
                    OpeningBatchTransition.REJECT,
                    OpeningBatchStatus.PENDING_APPROVAL,
                    OpeningBatchStatus.DRAFT,
                ),
                definition(
                    OpeningBatchTransition.WITHDRAW,
                    OpeningBatchStatus.PENDING_APPROVAL,
                    OpeningBatchStatus.DRAFT,
                ),
                definition(
                    OpeningBatchTransition.CANCEL,
                    OpeningBatchStatus.DRAFT,
                    OpeningBatchStatus.CANCELLED,
                ),
                definition(
                    OpeningBatchTransition.REVERSE,
                    OpeningBatchStatus.POSTED,
                    OpeningBatchStatus.REVERSED,
                ),
            ),
        )

    private fun definition(
        transition: OpeningBatchTransition,
        from: OpeningBatchStatus,
        to: OpeningBatchStatus,
    ) = TransitionDefinition<OpeningBatchStatus, OpeningBatchTransition, OpeningBatchAggregate>(
        transition = transition,
        from = from,
        to = to,
    )
}

/**
 * One tenant's opening-balance batch as the domain sees it (ADR 0061 D4). Its totals are not
 * stored: they are the sum of its lines, read by [OpeningLineStore.totals].
 *
 * [createdBy] is the maker; [submittedBy] the latest submitter; [decidedBy] the checker who
 * approved or rejected it last. A posted batch carries [postingRequestId]; a reversed one also
 * [reversedBy], [reversedAt] and [reversalPostingRequestId].
 */
data class OpeningBatch(
    val id: UUID,
    val organisationId: UUID,
    val openingDate: LocalDate,
    val description: String?,
    val functionalCurrencyCode: String,
    val status: OpeningBatchStatus,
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
    val rowVersion: Long = 0,
)

/**
 * One line of an opening batch (ADR 0061 D4, R6): a balance in one account, in one branch or in
 * head office (a null [branchId]), in the account's own [currencyCode]. [functionalPerUnitRate]
 * and [functionalAmount] are written with the line; a client never supplies the functional amount,
 * which [OpeningLinePolicy] derives. [subledgerItemCount] is what the line states about its
 * sub-ledger, when it is a control account, and is matched against the owner's detail (ADR 0061
 * B5).
 */
data class OpeningLine(
    val lineNumber: Int,
    val branchId: UUID?,
    val accountId: UUID,
    val side: PostingSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val functionalPerUnitRate: BigDecimal,
    val functionalAmount: BigDecimal,
    val subledgerItemCount: Int?,
)
