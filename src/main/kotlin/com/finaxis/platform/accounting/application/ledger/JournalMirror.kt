package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import java.util.UUID

/**
 * The equal-and-opposite legs of a journal's lines, which a reversal posts (ADR 0050 decision 9):
 * each line keeps its amount, rate and functional amount and swaps its side. Extracted from
 * [JournalReversalService] (#520) so an opening batch's reversal mirrors its lines the same way,
 * with no second copy to drift.
 */
internal object JournalMirror {
    /**
     * The mirrored legs of [lines], all on [branchId]: null for the primary's own lines, which keep
     * the origin's branch (R1), or the counterpart journal's branch.
     */
    fun legs(
        lines: List<JournalLineView>,
        branchId: UUID?,
    ): List<PostingLeg> = lines.map { mirror(it, branchId) }

    private fun mirror(
        line: JournalLineView,
        branchId: UUID?,
    ) = PostingLeg(
        accountId = line.accountId,
        side =
            when (line.side) {
                PostingSide.DEBIT -> PostingSide.CREDIT
                PostingSide.CREDIT -> PostingSide.DEBIT
            },
        amount = MonetaryAmount(line.amount, line.currencyCode),
        narrative = line.narrative,
        subledgerReference = line.subledgerReference,
        subledgerModule = line.sourceModule.takeIf { line.subledgerReference != null },
        functionalPerUnitRate = line.exchangeRate,
        functionalAmount = line.functionalAmount,
        branchId = branchId,
    )
}
