package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanPositionStore
import java.time.LocalDate
import java.util.UUID

/** `loan_opening_line` (`V148`): the old loans a batch brings in, always within one tenant. */
interface LoanOpeningStore {
    /** Replaces the loans [numbers] name by [lines]; the rest of the batch stays. */
    fun putLines(
        batch: LoanOpeningBatch,
        numbers: List<String>,
        lines: List<NewLoanOpeningLine>,
        actorId: UUID,
    )

    /** A page of the batch's loans, by number. */
    fun page(
        batch: LoanOpeningBatch,
        page: Int,
        size: Int,
    ): LendingPage<StatedLoanOpening>

    /** Up to [limit] of the batch's loans after the id [after], by id. */
    fun next(
        batch: LoanOpeningBatch,
        after: UUID?,
        limit: Int,
    ): List<StatedLoanOpening>

    /** What the batch's loans total by branch and currency. */
    fun totals(batch: LoanOpeningBatch): List<LoanOpeningTotal>

    /** The charges and penalties of the batch's loans by branch and product, zeros included. */
    fun fees(batch: LoanOpeningBatch): List<OpeningFees>

    /** The members the batch's loans are for. */
    fun membersOf(batch: LoanOpeningBatch): Set<UUID>

    /** Whether a loan's dates do not fit [openingDate]. */
    fun contradicts(
        batch: LoanOpeningBatch,
        openingDate: LocalDate,
    ): Boolean
}

/** A stored line with the terms it is held under and the schedule of what is left of it. */
data class LoanToOpen(
    val line: StatedLoanOpening,
    val productVersionId: UUID,
    val schedule: List<LoanInstalment>,
) {
    override fun toString(): String = "LoanToOpen(id=${line.id})"
}

/**
 * The loans an opening batch makes. **Only [LoanOpeningDetail] and the judge of the lines use it**
 * (`LoanLedgerRuleTests`): beside [LoanPositionStore] it
 * is the one thing that moves what is owed on a loan. Each method joins the caller's
 * transaction.
 */
interface LoanOpeningLedger {
    /** Those of [numbers] that a loan of the tenant has which was not cancelled. */
    fun taken(
        organisationId: UUID,
        numbers: Set<String>,
    ): Set<String>

    /** Opens [loans], each under the id of its line, with its schedule and one movement. */
    fun open(
        posting: OpeningDetailPosting,
        loans: List<LoanToOpen>,
    )

    /**
     * Locks the loans that [lines] became; whether each still runs and nothing happened to it
     * since.
     */
    fun untouched(
        posting: OpeningDetailPosting,
        lines: List<StatedLoanOpening>,
    ): Boolean

    /** Undoes the opening of the loans that [lines] became and cancels them. */
    fun reverse(
        posting: OpeningDetailPosting,
        lines: List<StatedLoanOpening>,
    )
}
