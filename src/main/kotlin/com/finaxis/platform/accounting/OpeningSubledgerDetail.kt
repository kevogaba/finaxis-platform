package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The sub-ledger detail a product module states for one opening-balance batch (#520, ADR 0061
 * B5, D5; the callbacks are #557's, ADR 0064 S7). The product that owns a control class answers for
 * it: a control-account line of an opening batch opens only when the owner's detail agrees with
 * the line, in the same scope.
 *
 * Accounting asks, once per batch approval and once per submission, *"what does the batch you
 * name hold in your ledger, by branch and currency"*. The answer is read from the batch's own
 * rows: the owner's ledger is not yet in trading, so its position is the opening balance it was
 * given. Once the batch has posted, or been reversed, accounting tells the owner so, in the same
 * transaction, and the owner's ledger moves with the general one or not at all. The port carries
 * no personal data; accounting never reaches into the owner's persistence, and the owner never
 * reaches into accounting's.
 *
 * `shares` implements it for `SHARE_CAPITAL`, `payments` for `TELLER_CASH`, `deposits` for
 * `MEMBER_DEPOSITS` and `SAVINGS_DEPOSITS`, and `lending` for `LOAN_PRINCIPAL` and
 * `ACCRUED_INTEREST_RECEIVABLE`. A batch with a control line of a class no module answers for is
 * refused (ADR 0061 B5); the registry says so per class.
 */
interface OpeningSubledgerDetail {
    /** The control class this provider owns; exactly one provider may claim each class. */
    val kind: ControlSubledgerKind

    /**
     * Whether [posted] counts on what the other owners open from the same batch, as a loan does on
     * the deposits that secure it. It then runs after theirs, and [reversed] before theirs.
     */
    val opensLast: Boolean get() = false

    /**
     * The owner's totals for [batchId] in [organisationId], one per branch and currency the owner
     * holds for the batch. An empty list is a valid answer: the owner holds nothing.
     *
     * Amounts are **signed debit-positive** (a debit line of 1,000 is `1000`, a credit line of
     * 1,000 is `-1000`), the general ledger's convention, in the batch's account currency
     * ([signedAmount]) and in the functional currency ([signedFunctionalAmount]).
     * [OpeningDetailCheck] compares the batch's lines in this convention. [itemCount] is the
     * number of sub-ledger items behind the total, which a line may state and must then match.
     */
    fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal>

    /**
     * Refuses detail that no longer fits [openingDate], which the maker may have changed since the
     * detail was stated. Asked at submission and at approval; an owner whose detail holds no date
     * need not answer.
     */
    fun requireDatedBy(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ) = Unit

    /**
     * The batch has posted: the owner opens its positions from the detail it holds for it. It runs
     * in the batch's own transaction, on every provider, whether or not it holds detail for the
     * batch. A failure refuses the approval.
     */
    fun posted(posting: OpeningDetailPosting)

    /**
     * The batch was reversed before trading began: the owner takes back what [posted] opened. It
     * runs in the reversal's own transaction, on every provider. A failure refuses the reversal.
     */
    fun reversed(posting: OpeningDetailPosting)
}

/**
 * One branch and currency's total in an owner's answer for an opening batch (see
 * [OpeningSubledgerDetail.totals]). A null [branchId] is head office, as a batch line's is.
 *
 * There is no account here, for the reason [SubledgerProofQuery] gives: a tenant has at most one
 * control account per class and currency, and naming accounts is accounting's (`INV-11`).
 */
data class OpeningDetailTotal(
    val branchId: UUID?,
    val currencyCode: String,
    val signedAmount: BigDecimal,
    val signedFunctionalAmount: BigDecimal,
    val itemCount: Long,
)

/**
 * What a posted, or reversed, opening batch wrote: who approved or reversed it, the date it is
 * posted on and the journal of each branch. A null branch is head office.
 */
data class OpeningDetailPosting(
    val organisationId: UUID,
    val batchId: UUID,
    val openingDate: LocalDate,
    val actorId: UUID,
    val journalByBranch: Map<UUID?, UUID>,
)
