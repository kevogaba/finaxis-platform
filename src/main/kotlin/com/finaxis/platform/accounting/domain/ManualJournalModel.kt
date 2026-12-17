package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The manual-journal lifecycle, matching `chk_manual_journal_status` exactly. */
enum class ManualJournalStatus {
    /** Being prepared. The only state in which lines and dates may change. */
    DRAFT,

    /** Submitted and awaiting a checker who is not the maker. */
    PENDING_APPROVAL,

    /** Approved, and therefore posted as an ordinary immutable journal. */
    POSTED,

    /** Withdrawn by its maker before submission or after rejection. Terminal. */
    CANCELLED,
}

/** The named state changes a manual journal can undergo. */
enum class ManualJournalTransition {
    /** Draft to awaiting a checker. The maker's act. */
    SUBMIT,

    /** Awaiting a checker to posted: the checker's act, never the maker's, plus the posting. */
    APPROVE,

    /** Awaiting a checker back to draft, with a reason. */
    REJECT,

    /** Draft to cancelled. Terminal. */
    CANCEL,
}

/** A manual journal as the transition executor sees it. */
class ManualJournalAggregate(
    val journalId: UUID,
    initialStatus: ManualJournalStatus,
) : Transitionable<ManualJournalStatus> {
    override val aggregateId: String = journalId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: ManualJournalStatus = initialStatus
        private set

    override fun transitionTo(state: ManualJournalStatus) {
        this.state = state
    }

    /** Identifies manual-journal rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "MANUAL_JOURNAL"
    }
}

/**
 * The manual-journal state machine.
 *
 * `APPROVE` is the only path to `POSTED`, and approval *is* the posting: the transition and the
 * `journal_entry` it produces commit together or not at all. There is no `POST` transition a client
 * could call, and no way to supply the final journal identity - the engine allocates it.
 */
object ManualJournalLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH:
        TransitionGraph<ManualJournalStatus, ManualJournalTransition, ManualJournalAggregate> =
        TransitionGraph(
            listOf(
                definition(
                    ManualJournalTransition.SUBMIT,
                    ManualJournalStatus.DRAFT,
                    ManualJournalStatus.PENDING_APPROVAL,
                ),
                definition(
                    ManualJournalTransition.APPROVE,
                    ManualJournalStatus.PENDING_APPROVAL,
                    ManualJournalStatus.POSTED,
                ),
                definition(
                    ManualJournalTransition.REJECT,
                    ManualJournalStatus.PENDING_APPROVAL,
                    ManualJournalStatus.DRAFT,
                ),
                definition(
                    ManualJournalTransition.CANCEL,
                    ManualJournalStatus.DRAFT,
                    ManualJournalStatus.CANCELLED,
                ),
            ),
        )

    private fun definition(
        transition: ManualJournalTransition,
        from: ManualJournalStatus,
        to: ManualJournalStatus,
    ) = TransitionDefinition<ManualJournalStatus, ManualJournalTransition, ManualJournalAggregate>(
        transition = transition,
        from = from,
        to = to,
    )
}

/**
 * A manual journal as the domain sees it.
 *
 * [externalReference] is the document outside the ledger this adjustment answers to - a memo
 * number, a bank advice, an auditor's schedule reference. Structured rather than left inside
 * [narrative] so it can be searched and reported on; descriptive only, and accounting never
 * resolves it.
 */
data class ManualJournal(
    val id: UUID,
    val organisationId: UUID,
    val branchId: UUID?,
    val title: String,
    val externalReference: String?,
    val narrative: String,
    val status: ManualJournalStatus,
    val statusReason: String?,
    val transactionDate: LocalDate?,
    val valueDate: LocalDate?,
    val postingDate: LocalDate?,
    val journalEntryId: UUID?,
    val createdBy: UUID?,
    val rowVersion: Long = 0,
)

/**
 * One explicit debit or credit of a manual journal.
 *
 * [functionalPerUnitRate] and [functionalAmount] are the maker's conversion (ADR 0050 decision 8):
 * functional units per one unit of [currencyCode], and the amount in the tenant's functional
 * currency, stored in `manual_journal_line.exchange_rate` and `functional_amount`. Both or neither.
 * A line in the functional currency is stored with `1` and its amount; a line in another currency
 * may stay without them while it is a draft, and must carry both, agreeing with each other, before
 * it is submitted.
 *
 * [settlesAtCarrying] (`V57`, ADR 0058) is the maker's statement that the line settles a foreign
 * monetary balance: the draft balances at the market rate it declares and the engine restates the
 * line at the position's carrying value at approval.
 */
data class ManualJournalLine(
    val lineNumber: Int,
    val accountId: UUID,
    val side: PostingSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val narrative: String?,
    val functionalPerUnitRate: BigDecimal? = null,
    val functionalAmount: BigDecimal? = null,
    val settlesAtCarrying: Boolean = false,
)
