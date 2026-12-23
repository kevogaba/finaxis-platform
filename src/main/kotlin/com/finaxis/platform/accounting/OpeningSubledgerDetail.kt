package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.util.UUID

/**
 * The sub-ledger detail a product module states for one opening-balance batch (#520, ADR 0061
 * B5, D5). The product that owns a control class answers for it: a control-account line of an
 * opening batch opens only when the owner's detail agrees with the line, in the same scope.
 *
 * Accounting asks, once per batch approval and once per submission, *"what does the batch you
 * name hold in your ledger, by account, branch and currency"*. The answer is read from the
 * batch's own rows: the owner's ledger is not yet in trading, so its position is the opening
 * balance it was given. The port is read-only and carries no personal data; accounting never
 * reaches into the owner's persistence, and the owner never reaches into accounting's.
 *
 * This port is the seam a product epic implements. No production implementation exists yet, so
 * a batch with a control line is refused until one does (ADR 0061 B5); the registry says so
 * per class.
 */
interface OpeningSubledgerDetail {
    /** The control class this provider owns; exactly one provider may claim each class. */
    val kind: ControlSubledgerKind

    /**
     * The owner's totals for [batchId] in [organisationId], one per account, branch and currency
     * the owner holds for the batch. An empty list is a valid answer: the owner holds nothing.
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
}

/**
 * One account, branch and currency's total in an owner's answer for an opening batch (see
 * [OpeningSubledgerDetail.totals]). A null [branchId] is head office, as a batch line's is.
 */
data class OpeningDetailTotal(
    val glAccountId: UUID,
    val branchId: UUID?,
    val currencyCode: String,
    val signedAmount: BigDecimal,
    val signedFunctionalAmount: BigDecimal,
    val itemCount: Long,
)
