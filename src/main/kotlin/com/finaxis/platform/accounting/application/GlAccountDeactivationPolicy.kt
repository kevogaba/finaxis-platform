package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.balances.LedgerPositionQuery
import com.finaxis.platform.accounting.application.balances.TransactionCurrencyPositionQuery
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Whether a general-ledger account may be withdrawn, decided **while the caller holds the account's
 * exclusive row lock** (#368, COA-07, PST-08).
 *
 * `INACTIVE` is terminal, and nothing posts to an inactive account except a reversal (#357), so
 * deactivating an account that still has something attached strands it: a balance nothing can move,
 * a child with no live parent, a draft that can never be approved, a rule that can never resolve.
 * Those are conditions on the books and not on the actor, so they live here and not in
 * [GlAccountLifecycleService], which keeps the lock protocol, the maker-checker rule and the
 * transition; whoever may deactivate sits beside this and does not touch it.
 *
 * ## The questions, in the order they are asked
 *
 * The account's own designation first, then cheap existence probes, the balance last, and the
 * balance is never read once one of them has refused:
 *
 * - the tenant's `FX_ROUNDING` account (`V48`, ADR 0050 decision 6), where a cross-currency manual
 *   journal posts its rounding residue: [PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE]; and its
 *   `FX_REVALUATION` account (`V54`, ADR 0055 decision 4), where a revaluation books its net gain
 *   or loss: [PostingErrorCodes.FX_REVALUATION_ACCOUNT_IN_USE];
 * - named by a leg of an approved posting-rule version: [REFERENCED_BY_ACTIVE_RULE];
 * - a child that is not `INACTIVE`: [PostingErrorCodes.GL_ACCOUNT_HAS_CHILDREN];
 * - a manual-journal draft (`DRAFT` or `PENDING_APPROVAL`) with a line on it:
 *   [PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS];
 * - a balance in any series: [PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION];
 * - for an account outside the functional currency, a balance in its own currency in any branch:
 *   [PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION] too.
 *
 * ## An open position
 *
 * **Any `(branch, currency)` series of the account having a closing signed functional balance
 * other than zero**, over every posting date: per series, never the account's net. Deactivation is
 * irreversible, and an account withdrawn with `+x` at one branch and `-x` at another totals zero
 * while every branch-scoped trial balance still shows a balance on it, which only a journal that
 * moves the balance out can clear: a reversal of the journals that left it, or a manual-journal
 * transfer. A debit and a credit balance both count.
 *
 * A series is what `gl_account_daily_balance` is keyed by: the account, a branch (null is head
 * office) and the **functional** currency (`V14`: never the transaction currency). A tenant has one
 * functional currency, frozen once it posts, so an account has one functional series per branch.
 * A second functional currency in the same branch would be its own series only in the unprojected
 * delta, which groups by the line's functional currency code
 * (`journal_line.functional_currency_code`); the projection stamps the tenant's single functional
 * currency on every row it writes, so it never holds one.
 *
 * **An account outside the functional currency has a second position** (ADR 0050 decision 10): its
 * balance in its own currency, which the projection does not carry. It is open while either
 * position is non-zero, in any branch, read through [TransactionCurrencyPositionQuery] once the
 * functional series are all closed. A functional residue left after the transaction balance
 * reaches zero is unrealised FX, which only revaluation (out of scope) clears; until then such an
 * account stays `ACTIVE`, which is honest.
 *
 * It is read through [LedgerPositionQuery], which enumerates the projected series, takes each one's
 * latest trusted checkpoint, and adds the journal lines recorded after it **grouped by the same
 * key** - so a series projected at `+x` and moved by `-x` since is zero and not two. It costs the
 * days a posting can be backdated by and not the account's whole history, is tenant-scoped by
 * parameter, and the refusal names how many series are open and never an amount or an account name.
 * The date is [ALL_LINES_AS_OF], one no posting is dated after, so the answer does not depend on
 * the tenant's business date or on whether it has one.
 *
 * ## Why this is safe under the lock, and takes none of its own
 *
 * The caller holds the account `FOR UPDATE`, and the posting engine takes it `FOR SHARE` before it
 * writes a line, so a posting is either finished and committed when this reads (and is seen) or
 * waits for the deactivation. The read adds no lock to the posting chain; it only runs inside the
 * one that is already held. A reversal waits the same way, and is the one posting still admitted to
 * an account once it is inactive: that is #357, and nothing here contradicts it - an account whose
 * journals net to zero in every series is withdrawn and one of them may still be reversed onto it
 * afterwards.
 *
 * Draft posting-rule versions are deliberately not a question. Approving one re-reads its accounts
 * under the same shared lock and refuses an inactive one, and a draft version can be cancelled; an
 * approved version is already refused above.
 */
@Component
class GlAccountDeactivationPolicy(
    private val accounts: GlAccountStore,
    private val positions: LedgerPositionQuery,
    private val transactionPositions: TransactionCurrencyPositionQuery,
    private val tenants: AccountingTenantLookup,
) {
    /**
     * Refuses the deactivation of [account] with a named conflict, or returns when nothing is
     * attached to it. Must run under the account's exclusive lock, on the snapshot read under it.
     */
    fun requireDeactivatable(account: GlAccount) {
        val organisationId = account.organisationId
        val accountId = account.id
        requireNotDesignated(account)
        requireNotReferencedByApprovedRule(organisationId, accountId)
        requireNotReferencedByApprovedMappingSet(organisationId, accountId)
        requireNoLiveChildren(organisationId, accountId)
        requireNoOpenDrafts(organisationId, accountId)
        requireNoOpenPosition(organisationId, accountId)
        requireNoOpenTransactionCurrencyPosition(account)
    }

    /**
     * The `FX_ROUNDING` account stays in the chart while the tenant has one (ADR 0050 decision 6),
     * and so do the `FX_REVALUATION` account (ADR 0055 decision 4), which a run books to, and the
     * `FX_REALISED` account (ADR 0058 decision 7), which a settlement books to, and the
     * `INTER_BRANCH` account (ADR 0061 A1), which a posting across branches books to, and the
     * statutory reserve (ADR 0061 D11), which an appropriation books to: withdrawing
     * any would leave a cross-currency manual journal, a revaluation or a cross-branch posting
     * nowhere to post. A replacement is a new account, designated as a draft once this one is
     * cancelled or released.
     */
    private fun requireNotDesignated(account: GlAccount) {
        val designated = account.designation ?: return
        val (code, designation) = IN_USE.getValue(designated)
        throw ConflictException(
            code = code,
            safeDetail =
                "Account ${account.code.value} is this organisation's $designation account " +
                    "and cannot be deactivated.",
        )
    }

    private fun requireNoLiveChildren(
        organisationId: UUID,
        accountId: UUID,
    ) {
        if (accounts.hasLiveChildren(organisationId, accountId)) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_HAS_CHILDREN,
                safeDetail =
                    "The account still has child accounts that are not deactivated; " +
                        "deactivate them first.",
            )
        }
    }

    private fun requireNoOpenDrafts(
        organisationId: UUID,
        accountId: UUID,
    ) {
        if (accounts.hasOpenManualJournalLines(organisationId, accountId)) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS,
                safeDetail =
                    "A manual journal that is still a draft or awaiting approval names this " +
                        "account; post or cancel it first.",
            )
        }
    }

    private fun requireNoOpenPosition(
        organisationId: UUID,
        accountId: UUID,
    ) {
        val open = positions.openSeriesAsOf(organisationId, accountId, ALL_LINES_AS_OF)
        if (open > 0) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION,
                safeDetail =
                    "The account still carries a balance in $open branch and currency " +
                        "position(s); settle each, by reversing the journals that left it, " +
                        "before deactivating the account. A functional balance left on a " +
                        "monetary foreign account whose own-currency balance is zero is cleared " +
                        "by running the period-end revaluation (fx_revaluation.run).",
            )
        }
    }

    /**
     * A foreign-currency account's balance in its own currency (ADR 0050 decision 10), asked only
     * of an account outside the tenant's functional currency: for any other account the two
     * positions are one, already read.
     */
    private fun requireNoOpenTransactionCurrencyPosition(account: GlAccount) {
        val functional = tenants.functionalCurrencyOf(account.organisationId)
        if (functional == null || account.currencyCode == functional) {
            return
        }
        val open =
            transactionPositions.openTransactionCurrencySeries(account.organisationId, account.id)
        if (open > 0) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION,
                safeDetail =
                    "The account still carries a ${account.currencyCode} balance in $open " +
                        "branch position(s); settle each before deactivating the account, then " +
                        "run the period-end revaluation to clear any functional residue.",
            )
        }
    }

    /**
     * Refuses deactivation while the account is named by a leg of an approved (`ACTIVE`,
     * `SUPERSEDED` or `RETIRED`) posting-rule version.
     *
     * Run under the account's exclusive [GlAccountStore.lockForStateChange] lock, the same lock
     * [com.finaxis.platform.accounting.application.ledger.PostingEngine] takes in shared mode
     * before it validates a posting's accounts, and posting-rule approval also takes before it
     * validates a version's accounts. That serialises this check against both: a version cannot be
     * approved to reference this account while it is being deactivated, and this account cannot be
     * deactivated out from under a version that just became `ACTIVE`, because whichever transaction
     * gets there first is the one the other waits for.
     *
     * Without the guard the resolver would keep selecting the version for any posting date its
     * effective window still covers - including a `SUPERSEDED` or `RETIRED` one resolving a
     * backdated posting - and every posting through it would fail at the engine's account
     * eligibility check instead, far from the change that caused it.
     */
    private fun requireNotReferencedByApprovedRule(
        organisationId: UUID,
        accountId: UUID,
    ) {
        if (accounts.hasActivePostingRuleLegs(organisationId, accountId)) {
            throw ConflictException(
                code = REFERENCED_BY_ACTIVE_RULE,
                safeDetail =
                    "The account is used by an in-force posting rule and cannot be deactivated " +
                        "until that rule is retired or amended.",
            )
        }
    }

    /**
     * An account an `APPROVED` mapping set maps a role to stays in the chart while that set is in
     * force (#518, ADR 0061 A6): a posting that names the set would otherwise fail at the engine's
     * eligibility check, far from the change that caused it. Refused the same way the rule check
     * refuses, with a code of its own so an operator knows which to fix.
     */
    private fun requireNotReferencedByApprovedMappingSet(
        organisationId: UUID,
        accountId: UUID,
    ) {
        if (accounts.isMappedByApprovedSet(organisationId, accountId)) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_REFERENCED_BY_MAPPING_SET,
                safeDetail =
                    "The account is mapped by an approved account mapping set and cannot be " +
                        "deactivated until that set is retired.",
            )
        }
    }

    internal companion object {
        /** The refusal code and the name of each designation; a new designation adds its own. */
        val IN_USE: Map<GlAccountDesignation, Pair<String, String>> =
            mapOf(
                GlAccountDesignation.FX_ROUNDING to
                    (PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE to "FX-rounding"),
                GlAccountDesignation.FX_REVALUATION to
                    (PostingErrorCodes.FX_REVALUATION_ACCOUNT_IN_USE to "FX-revaluation"),
                GlAccountDesignation.FX_REALISED to
                    (PostingErrorCodes.FX_REALISED_ACCOUNT_IN_USE to "FX-realised"),
                GlAccountDesignation.RETAINED_EARNINGS to
                    (PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_IN_USE to "retained-earnings"),
                GlAccountDesignation.STATUTORY_RESERVE to
                    (PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_IN_USE to "statutory-reserve"),
                GlAccountDesignation.INTER_BRANCH to
                    (PostingErrorCodes.INTER_BRANCH_ACCOUNT_IN_USE to "inter-branch"),
                GlAccountDesignation.RECEIPTS_CLEARING to
                    (PostingErrorCodes.RECEIPTS_CLEARING_ACCOUNT_IN_USE to "receipts-clearing"),
                GlAccountDesignation.PAYOUTS_CLEARING to
                    (PostingErrorCodes.PAYOUTS_CLEARING_ACCOUNT_IN_USE to "payouts-clearing"),
                GlAccountDesignation.CASH_OVER_SHORT to
                    (PostingErrorCodes.CASH_OVER_SHORT_ACCOUNT_IN_USE to "cash over and short"),
            )

        /** The published code for an account an approved posting-rule version still names. */
        const val REFERENCED_BY_ACTIVE_RULE = "accounting.gl_account_referenced_by_active_rule"

        /**
         * The date the balance is taken as of, one no journal line is dated after: `9999-12-31`,
         * inside PostgreSQL's `date` range, so the answer is the balance of every line the account
         * has whatever the tenant's business date is.
         */
        val ALL_LINES_AS_OF: LocalDate = LocalDate.of(9999, 12, 31)
    }
}
