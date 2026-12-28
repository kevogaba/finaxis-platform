package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.domain.AccountClass
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * One account's line in a trial balance.
 *
 * Carries **both** the signed balance and the presentation pair, because the two answer different
 * questions and deriving one from the other at the call site is where a sign convention gets lost.
 * [closingSigned] is the ledger's own convention — debits positive, credits negative (`INV-3`)
 * — and is what arithmetic is done in. [closingDebit] and [closingCredit] are that same number
 * split for a report column, at most one of them non-zero.
 *
 * Those are functional. The `accountCurrency` figures are the same four in the account's own
 * currency ([accountCurrencyCode]), always present and equal to the functional ones for a
 * functional-currency account (ADR 0053 decision 8). Totals are functional only.
 *
 * `LongParameterList` is suppressed because a line is one report row whose figures are carried in
 * both currencies; a wrapper would only rename the columns the response and the CSV list flat.
 */
@Suppress("LongParameterList")
data class TrialBalanceLine(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    val openingSigned: BigDecimal,
    val debitMovement: BigDecimal,
    val creditMovement: BigDecimal,
    val closingSigned: BigDecimal,
    val accountCurrencyCode: String,
    val accountCurrencyOpeningSigned: BigDecimal,
    val accountCurrencyDebitMovement: BigDecimal,
    val accountCurrencyCreditMovement: BigDecimal,
    val accountCurrencyClosingSigned: BigDecimal,
) {
    /**
     * The closing balance in the debit column, or zero when it closes on the credit side.
     */
    val closingDebit: BigDecimal
        get() = if (closingSigned.signum() > 0) closingSigned else BigDecimal.ZERO

    /**
     * The closing balance in the credit column, or zero when it closes on the debit side.
     */
    val closingCredit: BigDecimal
        get() = if (closingSigned.signum() < 0) closingSigned.negate() else BigDecimal.ZERO

    /**
     * True when the account brought nothing in **in either currency**, moved nothing and carries
     * nothing out.
     *
     * Such a line contributes to neither total, so printing it is noise — and it does occur: an
     * account whose postings net to zero over its whole life holds projected rows that sum to a
     * zero opening. Dropping it cannot unbalance the report, because a line that adds zero to both
     * columns is the only kind that can safely be dropped.
     *
     * Both openings are asked because a foreign account can hold its own currency at a zero
     * functional balance (bought at one rate, partly sold at another, ADR 0053 decision 8); that
     * line adds zero to the functional totals and is still a fact the report must show. A line
     * that moved did so in both currencies, every line having a positive amount and functional
     * amount, so movement is asked once.
     */
    val isDormant: Boolean
        get() =
            openingSigned.signum() == 0 &&
                accountCurrencyOpeningSigned.signum() == 0 &&
                debitMovement.signum() == 0 &&
                creditMovement.signum() == 0
}

/**
 * A trial balance for one scope, with the totals that prove it balanced.
 *
 * The proof is part of the value rather than the caller's obligation: a trial balance whose columns
 * disagree is not a report with a caveat, it is evidence that something upstream is wrong, and
 * [LedgerReportingService] refuses to return one.
 *
 * [fiscalPeriodId] is set only when the caller named a period rather than dates, so a consumer can
 * tell a statutory period report from an arbitrary window that happens to share its boundaries.
 *
 * [functionalCurrencyCode] is the currency of every non-`accountCurrency` figure and of both
 * totals, which never add two currencies.
 */
data class TrialBalance(
    val organisationId: UUID,
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val lines: List<TrialBalanceLine>,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
) {
    /** True when the two columns agree, which `INV-4` makes true of any sound ledger. */
    val balanced: Boolean
        get() = totalDebit.compareTo(totalCredit) == 0
}

/**
 * One movement on a general-ledger account, with the running balance after it.
 *
 * [debit] and [credit] are functional amounts. [accountCurrencyDebit] and [accountCurrencyCredit]
 * are the line's `amount` in the account's own currency on its side, zero on the other (ADR 0053
 * decision 8); for a functional-currency account they equal [debit] and [credit].
 *
 * [runningBalanceSigned] and [accountCurrencyRunningBalanceSigned] are filled in by the service as
 * it walks the page; the port that reads the rows leaves them at zero, because a running balance
 * is a property of where the row sits in a statement rather than of the journal line itself.
 */
data class LedgerMovement(
    val lineId: UUID,
    val journalEntryId: UUID,
    val entryNumber: Long,
    val entryType: String,
    val postingDate: LocalDate,
    val branchId: UUID?,
    val debit: BigDecimal,
    val credit: BigDecimal,
    val narrative: String?,
    val sourceModule: String,
    val subledgerReference: String?,
    val accountCurrencyDebit: BigDecimal,
    val accountCurrencyCredit: BigDecimal,
    val runningBalanceSigned: BigDecimal = BigDecimal.ZERO,
    val accountCurrencyRunningBalanceSigned: BigDecimal = BigDecimal.ZERO,
)

/**
 * One page of an account's ledger: the account, the balance it starts from, the movements, and the
 * balance it ends at, in the tenant's functional currency ([functionalCurrencyCode]) and in the
 * account's own (ADR 0053).
 *
 * [nextCursor] is null on the last page, so a caller looping until null terminates rather than
 * asking forever. It is **opaque and sealed**: it carries [closingSigned] and
 * [accountCurrencyClosingSigned] (the balances the next page continues from) and the snapshot this
 * page was read in under an HMAC, so a caller walking forward never needs a second as-of read and
 * never supplies a balance of its own.
 *
 * `LongParameterList` is suppressed because a page is one response document, whose every figure
 * is carried in both currencies; splitting it would only move the fields into a wrapper.
 */
@Suppress("LongParameterList")
data class AccountLedgerPage(
    val account: ReportingAccount,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val functionalCurrencyCode: String,
    val openingSigned: BigDecimal,
    val accountCurrencyOpeningSigned: BigDecimal,
    val movements: List<LedgerMovement>,
    val closingSigned: BigDecimal,
    val accountCurrencyClosingSigned: BigDecimal,
    val nextCursor: String?,
)

/**
 * A keyset position in an account's ledger: the last row of the page just returned, **inside** a
 * sealed cursor ([LedgerPageCursors]) as far as a caller is concerned and bare only between the
 * service and its store.
 *
 * `(posting_date, id)` and not an offset, because `OFFSET` is banned by the pagination contract —
 * at page 5,000 of a statement PostgreSQL still reads and discards everything before it. The pair
 * is a total order because `id` is unique, which is what makes the next page's predicate exact on a
 * day carrying many postings.
 */
data class LedgerCursor(
    val postingDate: LocalDate,
    val lineId: UUID,
)

/**
 * Where a ledger walk stands when a page is asked for: the keyset position the previous page
 * stopped at ([after]) and the snapshot that page was read in ([recordedThrough], a
 * `pg_current_snapshot()::text` token). Together they are what the stale-cursor check compares the
 * ledger against, so they travel as one value.
 */
data class LedgerWalkPosition(
    val after: LedgerCursor,
    val recordedThrough: String,
)

/**
 * One node of the chart, with its own movement and the movement of the subtree beneath it.
 *
 * [ownSigned] is what posted directly to this account, and is zero for a `HEADER`, which nothing
 * may post to. [subtreeSigned] includes every descendant within the requested root. Keeping both is
 * what stops a roll-up double-counting: a caller that sums [subtreeSigned] over a parent **and**
 * its children counts the children twice, and naming the two differently is the cheapest way to
 * make that mistake visible.
 */
data class AccountRollupNode(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    val parentAccountId: UUID?,
    val depth: Int,
    val ownSigned: BigDecimal,
    val subtreeSigned: BigDecimal,
)

/** The chart roll-up of one scope and window, in the tenant's functional currency. */
data class AccountRollup(
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val nodes: List<AccountRollupNode>,
)

/**
 * A journal as a drill-down shows it: the header, its lines, the source that produced it, and both
 * halves of its reversal linkage.
 *
 * [reversesJournalEntryId] and [reversedByJournalEntryId] are the linkage issue #49 asks a
 * drill-down to expose. Neither is a filter: a reversed journal and its reversal both stay in every
 * balance, and the pair exists so a reader can see *why* two equal and opposite journals sit next
 * to each other, not so a report can hide one of them.
 */
data class JournalDetail(
    val journalEntryId: UUID,
    val entryNumber: Long,
    val entryType: String,
    val postingDate: LocalDate,
    val businessDate: LocalDate,
    val branchId: UUID?,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
    val reversesJournalEntryId: UUID?,
    val reversedByJournalEntryId: UUID?,
    val sourceModule: String,
    val sourceEntityType: String,
    val sourceEntityId: UUID,
    val sourceReference: String,
    val lines: List<JournalDetailLine>,
)

/**
 * One line of a journal as a drill-down shows it.
 *
 * [debit] and [credit] are functional amounts, as every report's are. [currencyCode], [amount] and
 * [exchangeRate] are the line's own transaction currency, its amount in it and the rate it was
 * posted at (ADR 0050 decision 10): a reader of a journal that moves value between currencies needs
 * all three, and a line in the functional currency shows that currency, its functional amount and
 * `1`.
 */
data class JournalDetailLine(
    val lineId: UUID,
    val lineNumber: Int,
    val accountId: UUID,
    val accountCode: String,
    val branchId: UUID?,
    val debit: BigDecimal,
    val credit: BigDecimal,
    val currencyCode: String,
    val amount: BigDecimal,
    val exchangeRate: BigDecimal,
    val narrative: String?,
    val sourceModule: String,
    val subledgerReference: String?,
)
