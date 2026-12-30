package com.finaxis.platform.accounting.application.posting

import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingSide
import java.math.BigDecimal
import java.util.UUID

/**
 * A request to record the accounting effect of one business transaction.
 *
 * [dates] carries the caller-supplied dates, each defaulting to the tenant business date when
 * omitted, so an ordinary same-day posting supplies none of them. Only the posting date selects a
 * fiscal period, and a posting date earlier than the business date is a backdated posting that
 * requires `journal.post_prior_period` - see `docs/architecture/accounting-dates-and-periods.md`.
 *
 * The business date is deliberately **not** a field here. It is read from the tenant's controlled
 * `business_date` table inside the posting transaction and can never be asserted by a caller; an
 * earlier revision of this command accepted one, which `PostingDatePolicy` would then have
 * silently ignored.
 *
 * [context] is likewise not a trust boundary: the implementation must reconcile it against
 * `AccountingContextLookup` and reject a mismatch, or a caller could name another tenant.
 *
 * [correctsPostingRequestId] names the posting this one replaces after its journal was reversed,
 * so a correction - reversal then re-post - keeps its lineage on the mutable request rather than
 * on the immutable journal (ADR 0020). Null for an ordinary posting.
 */
data class PostFinancialFactsCommand(
    val context: AccountingContext,
    val source: AccountingSourceReference,
    val intent: PostingIntent,
    val dates: PostingDateRequest = PostingDateRequest(),
    val narrative: String? = null,
    val correctsPostingRequestId: UUID? = null,
)

/**
 * A request to reverse a posted journal entry with a compensating entry.
 *
 * The reversal's durable identity is derived from the journal it reverses - there can only ever be
 * one - so the caller supplies no source reference. [dates] follows the same defaults as a posting:
 * every omitted date is the tenant business date, and a posting date earlier than it is a backdated
 * reversal that needs `journal.post_prior_period`. [reason] is mandatory and is recorded on the
 * reversal journal, the request and the audit event. [sourceModule] is set by a product module
 * that reverses a posting of its own; it is null when a person reverses a journal, which a module
 * that owns its reversals does not allow
 * ([com.finaxis.platform.accounting.JournalReversalOwner]).
 */
data class ReversePostingCommand(
    val context: AccountingContext,
    val originalJournalEntryId: UUID,
    val reason: String,
    val dates: PostingDateRequest = PostingDateRequest(),
    val sourceModule: String? = null,
)

/**
 * What the caller is asserting: semantic financial facts, never general-ledger accounts.
 *
 * Deliberately offers no way to supply explicit double-entry legs. An earlier revision did — a
 * `Legs` variant carrying `glAccountCode` — which contradicted `INV-11` and this module's own
 * `PostingService` contract, both of which say product modules never choose GL accounts. A public
 * escape hatch makes the invariant advisory: any module consuming `accounting::posting` could name
 * accounts directly and bypass posting-rule resolution entirely. Nothing consumed it, so it is
 * removed rather than deprecated.
 *
 * Manual journals are the legitimate case for naming accounts, and they are an
 * accounting-owned operation performed by an accountant rather than a product module expressing
 * intent. Issue #48 gives them their own entry point, gated by `journal.create_manual`; it does
 * not belong on the interface product modules consume.
 */
sealed interface PostingIntent {
    /**
     * Semantic financial facts resolved against a posting rule owned by accounting.
     *
     * [productClass] is an optional selector dimension - `SAVINGS:REGULAR`, say - that lets a
     * tenant configure one rule per product class for the same event. It names a *class*, never an
     * account: which accounts move is still the rule's decision.
     */
    data class Facts(
        val eventCode: String,
        val facts: List<FinancialFact>,
        val productClass: String? = null,
        /**
         * The account mapping set the posting resolves its rule's roles through (#518, ADR 0061
         * D2). Null for a rule with fixed legs only; a rule with role legs needs one.
         */
        val mappingSetId: UUID? = null,
    ) : PostingIntent
}

/**
 * One economically meaningful amount produced by a business event, named by [code].
 *
 * [positionReference] is the product-owned subsidiary-ledger position the amount moved - a savings
 * account number, a loan schedule id - and is carried onto every general-ledger line the posting
 * rule derives from this fact. It is what fills `journal_line.subledger_reference` and therefore
 * `idx_journal_line_subledger`, the index the `Q6` control-account drill-down reads: without it a
 * break in a control account can be seen but not traced to the positions that caused it. It is
 * **descriptive, never a foreign key** (`INV-16`): accounting stores it and compares it, and never
 * resolves it. Null when the event moves no single position, **unless a leg of the rule lands on a
 * control account**: a fact feeding one must carry the reference of the position it moved, and
 * without it the posting is refused with
 * [PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED]. At most 200 characters, and never blank.
 *
 * It belongs on the fact rather than on the command because one posting's facts can move different
 * positions - a repayment's principal and the interest accrued against it - and a reference on the
 * command could only be copied onto all of them or none.
 *
 * [amount] is never negative. It may be zero: a caller that always states every fact of its event
 * says so of the parts this posting leaves alone, and the rule writes no line for them (#609).
 *
 * [functionalPerUnitRate] is the rate the product module declares for a fact outside the tenant's
 * functional currency (ADR 0050 decisions 3, 4 and 12): functional units per one unit of the
 * fact's currency, so `1 USD = 129.5 KES` in a KES tenant is `129.5`. Required when the fact's
 * currency is not the functional one, otherwise absent or exactly `1`; positive, with at most ten
 * integer and ten fractional digits, and refused rather than rounded otherwise. The posting rule
 * converts every leg it derives from the fact with it, and the rate is part of the request's
 * fingerprint, so a retry that declares another rate is a conflict and not a replay.
 */
data class FinancialFact(
    val code: String,
    val amount: MonetaryAmount,
    val positionReference: String? = null,
    val functionalPerUnitRate: BigDecimal? = null,
    /**
     * The branch the fact belongs to, for a posting that spans branches (`V70`, ADR 0061 D3): null
     * is the posting's own branch, the request's `context.branchId`, which is also what an explicit
     * origin is normalised to before the fact is hashed.
     */
    val branchId: UUID? = null,
)
