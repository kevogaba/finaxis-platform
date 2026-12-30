package com.finaxis.platform.accounting.application.posting

/**
 * The single public accounting entry point for every balance-affecting business transaction.
 *
 * Product modules express posting intent and financial facts here; they never insert, update or
 * delete journals, journal lines, or any accounting table, and they never choose a general-ledger
 * account. That restriction is enforced by `AccountingBoundaryRuleTests`, not left to review.
 *
 * BIAN: Financial Accounting (adapted). Implementations run inside the caller's Spring transaction,
 * so the source-domain mutation, the product subsidiary-ledger effect and the general-ledger
 * journal commit or roll back together - see
 * `docs/adr/0018-financial-transaction-atomicity-invariant.md`. The implementation is delivered by
 * issue #41; this module defines only the contract.
 */
interface PostingService {
    /**
     * Records the supplied posting intent as one posting request, one balanced journal entry and
     * its journal lines. Persists nothing when the intent is unbalanced, the fiscal period is
     * closed, an account is not postable, or the caller is not authorized.
     */
    fun post(command: PostFinancialFactsCommand): PostingReceipt

    /**
     * Records what a day that is over earned or cost, such as interest, as an `ACCRUAL` journal
     * dated on that day (`V130`, #592, ADR 0068 N5). It is [post] in every other respect. The
     * date must be stated, and no permission to post into the past is asked for: the caller works
     * the amount out from approved terms, in a job nobody is signed in to. The day's fiscal period
     * must still be open, which a [com.finaxis.platform.accounting.PeriodCloseCheck] sees to.
     */
    fun accrue(command: PostFinancialFactsCommand): PostingReceipt

    /**
     * Reverses a posted journal entry by writing a compensating entry, in a `SERIALIZABLE`
     * transaction this call opens. Posted financial history is never updated or deleted; reversal
     * is the only legal correction path, per
     * `docs/adr/0020-immutable-ledger-and-reversal-only-correction.md`.
     *
     * The accountant's entry: there is no business mutation to commit with, so it owns its
     * transaction and refuses to run inside one. A product module reversing its own posting uses
     * [reverseInTransaction] instead.
     */
    fun reverse(command: ReversePostingCommand): PostingReceipt

    /**
     * The same reversal, joining the caller's transaction - the reversal's counterpart of [post].
     *
     * For a product module whose own position must move with the reversal (`INV-12`): it runs
     * inside the `PostingTransactions.execute` block that also holds the product's mutation, so the
     * two commit or roll back together, and a serialization failure re-runs both (#357).
     * `MANDATORY`, like [post]: called with no transaction open it is refused rather than wrapped
     * in a transaction of its own. Every control of [reverse] applies unchanged - permission,
     * reason, separation of duties, branch, date order. A retried reversal returns the original
     * receipt with `replayed = true` rather than failing with `journal_already_reversed` (#398),
     * so a product gates its own position change on `!replayed` or its durable reference exactly
     * as it does for a posting (#357).
     */
    fun reverseInTransaction(command: ReversePostingCommand): PostingReceipt
}
