package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.application.ledger.DeclaredRateCheck
import com.finaxis.platform.accounting.application.ledger.DeclaredRatePolicy
import com.finaxis.platform.accounting.application.ledger.LegConversionPolicy
import com.finaxis.platform.accounting.application.ledger.PostingLegsPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.common.application.InvalidOperationException
import java.util.UUID

/** How far a manual journal's lines must be converted at a given step (ADR 0050 decision 8). */
internal enum class LineCompleteness {
    /** Being written: a foreign line may still lack its rate and functional amount. */
    DRAFT,

    /** Submitted or approved: every line carries its conversion. */
    COMPLETE,
}

/**
 * The currency half of a manual journal's line checks (ADR 0050 decisions 2, 4, 6 and 8), with
 * no store: [ManualJournalService] resolves the accounts and the functional currency and hands
 * them here, so the same lines convert the same way at creation, amendment, submission and
 * approval.
 */
internal object ManualJournalLineConversion {
    /**
     * Each line in its account's currency (from [accountsById]), its declared conversion checked
     * and filled, then - once [completeness] is [LineCompleteness.COMPLETE] - the FX-rounding line
     * bounded, and the functional balance checked whenever every line carries a functional amount.
     * Returns the lines converted: a line in [functionalCurrency] with the rate `1` and its amount,
     * a foreign line with its declarations at storage scale, and a draft's foreign line that
     * declares neither left as it is.
     *
     * [rateCheck], given at submission only, checks each foreign line's declared rate against the
     * approved reference, as the engine does at approval (ADR 0054 decision 6): a maker meets the
     * refusal before a checker is asked. Approval itself passes none, because the engine's own
     * check of the same lines, inside its `SERIALIZABLE` transaction, is the one that counts.
     */
    @Suppress("LongParameterList") // The collaborators of one conversion; a bag would hide them.
    fun convertLines(
        lines: List<ManualJournalLine>,
        accountsById: Map<UUID, GlAccount>,
        functionalCurrency: String,
        completeness: LineCompleteness,
        rateCheck: DeclaredRateCheck? = null,
        hasRealisedAccount: Boolean = true,
    ): List<ManualJournalLine> {
        requireSettlementLines(lines, accountsById, functionalCurrency, hasRealisedAccount)
        lines.forEach { line ->
            PostingLegsPolicy.requireAccountCurrency(
                accountsById.getValue(line.accountId),
                line.currencyCode,
            )
        }
        val converted = lines.map { convert(it, functionalCurrency, completeness) }
        if (rateCheck != null) {
            converted
                .filter { it.currencyCode != functionalCurrency }
                .forEach {
                    DeclaredRatePolicy.requireWithinReference(
                        rateCheck,
                        it.currencyCode,
                        requireNotNull(it.functionalPerUnitRate) { "a converted line has a rate" },
                    )
                }
        }
        if (completeness == LineCompleteness.COMPLETE) {
            LegConversionPolicy.requireFxRoundingLine(
                converted.map(::toLeg),
                functionalCurrency,
                accountsById::get,
            )
        }
        if (converted.all { it.functionalAmount != null }) {
            ManualJournalPolicy.requireBalanced(converted)
        }
        return converted
    }

    /**
     * The settlement flag's own rules (ADR 0058 decisions 2 and 7), asked wherever the lines are
     * checked so a maker meets a refusal before a checker is asked: a flagged line names a foreign
     * monetary account, at most one flagged line per account, and the tenant holds a live
     * `FX_REALISED` account. Whether it reduces the position, and by how much, depends on the
     * ledger at posting and is the engine's.
     */
    private fun requireSettlementLines(
        lines: List<ManualJournalLine>,
        accountsById: Map<UUID, GlAccount>,
        functionalCurrency: String,
        hasRealisedAccount: Boolean,
    ) {
        val flagged = lines.filter { it.settlesAtCarrying }
        if (flagged.isEmpty()) {
            return
        }
        if (flagged.any {
                val account = accountsById.getValue(it.accountId)
                !account.isMonetary || account.currencyCode == functionalCurrency
            }
        ) {
            refuse(
                PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
                "A settlement line names a foreign monetary account.",
            )
        }
        if (flagged.map { it.accountId }.distinct().size != flagged.size) {
            refuse(
                PostingErrorCodes.SETTLEMENT_LINES_NOT_COMBINED,
                "A journal carries one settlement line per account; sum them.",
            )
        }
        if (!hasRealisedAccount) {
            refuse(
                PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING,
                "A settlement line needs the organisation's FX-realised account.",
            )
        }
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    /**
     * The line as a leg, carrying whatever conversion it declares: what the engine posts at
     * approval, and what [LegConversionPolicy] checks at submission.
     */
    fun toLeg(line: ManualJournalLine): PostingLeg =
        PostingLeg(
            accountId = line.accountId,
            side = line.side,
            amount = MonetaryAmount(line.amount, line.currencyCode),
            narrative = line.narrative,
            functionalPerUnitRate = line.functionalPerUnitRate,
            functionalAmount = line.functionalAmount,
            settlesAtCarrying = line.settlesAtCarrying,
        )

    /**
     * Checks and fills one line's conversion (ADR 0050 decisions 4 and 8). A foreign line that
     * declares neither its rate nor its functional amount is left as it is while it is a draft;
     * anything else goes through the engine's own check of a caller's declaration.
     */
    private fun convert(
        line: ManualJournalLine,
        functionalCurrency: String,
        completeness: LineCompleteness,
    ): ManualJournalLine {
        val pending =
            completeness == LineCompleteness.DRAFT &&
                line.currencyCode != functionalCurrency &&
                line.functionalPerUnitRate == null &&
                line.functionalAmount == null
        if (pending) {
            return line
        }
        val leg = LegConversionPolicy.convertDeclared(toLeg(line), functionalCurrency)
        return line.copy(
            functionalPerUnitRate = leg.functionalPerUnitRate,
            functionalAmount = leg.functionalAmount,
        )
    }
}
