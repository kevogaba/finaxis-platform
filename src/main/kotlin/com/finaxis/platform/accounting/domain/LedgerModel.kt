package com.finaxis.platform.accounting.domain

import java.math.BigDecimal
import java.util.UUID

/**
 * The kind of journal a header records, matching `chk_journal_entry_type` exactly.
 *
 * There is deliberately no `CORRECTION`: a correction is a [REVERSAL] followed by a fresh
 * [STANDARD] or [MANUAL] posting, per ADR 0020.
 */
enum class JournalEntryType {
    /** Produced from a product module's posting intent through a posting rule. */
    STANDARD,

    /** Produced from a manual journal approved under `journal.approve`. */
    MANUAL,

    /** The equal-and-opposite entry that corrects another journal. */
    REVERSAL,

    /**
     * A period-end revaluation of foreign monetary balances (`V54`, ADR 0055): a line on a foreign
     * account changes its functional value and leaves its own-currency amount alone, so it is the
     * one journal whose line may carry a zero foreign amount.
     */
    REVALUATION,

    /**
     * The year-end close (`V58`, ADR 0059): one functional-currency journal per branch scope that
     * clears every income and expense balance into the designated retained-earnings account. Only
     * the final period's close writes one, and `journal.reverse` refuses it.
     */
    CLOSING,

    /**
     * An opening balance (`V71`, #520, ADR 0061 D5): the approved batch that carries a tenant's
     * balances into the ledger at go-live, one journal per branch scope, dated before the business
     * date. Only accounting posts it; `journal.reverse` refuses it, and `opening_balance.reverse`
     * reverses the whole batch.
     */
    OPENING,

    /**
     * The appropriation of a closed year's surplus (`V74`, #524, ADR 0061 D11): one head-office
     * journal out of retained earnings. Only accounting posts it; `journal.reverse` refuses it,
     * and the appropriation's own reversal corrects it.
     */
    APPROPRIATION,

    /**
     * What a day that is over earned or cost (`V130`, #592, ADR 0068 N5): interest worked out once
     * the day has ended and dated on it, whatever the business date is by then. A product module
     * posts it through `PostingService.accrue`.
     */
    ACCRUAL,
}

/**
 * The lifecycle of a posting request, matching `chk_posting_request_status` exactly.
 *
 * There is no `REJECTED`: a rejected posting rolls back with the transaction that attempted it,
 * and with it the request row it had claimed. See `docs/database/accounting-erd.md`.
 */
enum class PostingRequestStatus {
    /** Claimed, journal not yet written. Visible only inside the posting transaction. */
    PENDING,

    /** The journal is committed. */
    POSTED,
}

/**
 * One debit or credit the ledger is asked to record, already resolved to a general-ledger account.
 *
 * Product modules never build one of these — they express [com.finaxis.platform.accounting
 * .application.posting.PostingIntent] and accounting resolves it. A leg is what the resolver
 * produces and what accounting's own callers (reversal, manual journals) supply directly.
 *
 * [subledgerReference] is the product-owned position this leg moves, carried on the line for
 * drill-down and control-account reconciliation only; it is descriptive, never a foreign key.
 *
 * [subledgerModule] names the module that **owns** that position, and is set only when the module
 * requesting the posting is not the one that owns it. That happens on a reversal: accounting
 * requests it, but the legs mirror a product module's position, and `journal_line.source_module`
 * names the owner of the position a line moved rather than the requester of the posting. Left null,
 * the line takes the requesting module, which is the same thing whenever a product module posts its
 * own position.
 *
 * [functionalPerUnitRate] and [functionalAmount] are the conversion (ADR 0050 decisions 3 and 4):
 * functional units per one unit of [amount]'s currency, and the amount in the tenant's functional
 * currency. A leg in the functional currency may omit both (it converts at par); a leg in any other
 * currency declares both, and the engine refuses any two of amount, rate and functional amount that
 * disagree. A settled leg - what the engine writes - always carries both.
 *
 * [settlesAtCarrying] (`V57`, ADR 0058) is the caller's or the rule's statement that the leg
 * settles a foreign monetary balance, so the engine restates it at the position's carrying value
 * and derives the realised line; it is false on every leg a caller does not flag, and never on a
 * reversal's mirror. [marketFunctionalAmount] is set only by the engine on such a leg: the amount
 * at the declared market rate, kept beside [functionalAmount], which becomes the carried value.
 */
data class PostingLeg(
    val accountId: UUID,
    val side: PostingSide,
    val amount: MonetaryAmount,
    val narrative: String? = null,
    val subledgerReference: String? = null,
    val subledgerModule: String? = null,
    val functionalPerUnitRate: BigDecimal? = null,
    val functionalAmount: BigDecimal? = null,
    val settlesAtCarrying: Boolean = false,
    val marketFunctionalAmount: BigDecimal? = null,
    /**
     * The branch the leg posts to (`V70`, ADR 0061 D3): null is the request's own branch, and so
     * is the rounding leg, which the origin always carries. Set only on a leg that a fact of
     * another branch derives, so the engine splits the request into one journal per branch on it.
     */
    val branchId: UUID? = null,
    /**
     * True only on the rounding leg of an exchange rule (`V55`, ADR 0057). It sits in the origin
     * but carries no fact of the origin, so it never satisfies ADR 0061 R2's rule that a posting
     * across branches has a leg of its own in the origin (ADR 0061 M9).
     */
    val isRounding: Boolean = false,
) {
    init {
        require(subledgerModule == null || subledgerReference != null) {
            "A subledger module names the owner of a position, so it needs a position to name"
        }
    }
}

/**
 * One financial fact as the allocation rules see it: an amount, and the subsidiary-ledger position
 * that amount moved.
 *
 * The domain counterpart of
 * [com.finaxis.platform.accounting.application.posting.FinancialFact], so
 * [PostingRulePolicy.allocate] can carry [positionReference] onto every leg it derives from this
 * fact without the domain depending on the application layer. Two facts of one posting can name
 * different positions - a principal repayment and the interest accrued on it - which is why the
 * reference belongs on the fact rather than on the posting as a whole.
 *
 * [functionalPerUnitRate] is the fact's declared rate (ADR 0050 decision 4), functional units per
 * one unit of [amount]'s currency, which [PostingRulePolicy.allocate] converts every leg it derives
 * from this fact with. Null when the fact declares none.
 */
data class FactAmount(
    val amount: MonetaryAmount,
    val positionReference: String? = null,
    val functionalPerUnitRate: BigDecimal? = null,
    /**
     * The branch the fact belongs to (`V70`, ADR 0061 D3): null is the posting's own branch. Every
     * leg the fact derives carries it, so a fact of another branch writes its legs there.
     */
    val branchId: UUID? = null,
)
