package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.balances.LedgerPositionQuery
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
 *   journal posts its rounding residue: [PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE];
 * - named by a leg of an approved posting-rule version: [REFERENCED_BY_ACTIVE_RULE];
 * - a child that is not `INACTIVE`: [PostingErrorCodes.GL_ACCOUNT_HAS_CHILDREN];
 * - a manual-journal draft (`DRAFT` or `PENDING_APPROVAL`) with a line on it:
 *   [PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS];
 * - a balance in any series: [PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION].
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
 * functional currency, frozen once it posts, and the engine refuses a line outside it (#122 is
 * deferred), so today an account has one series per branch. A second functional currency in the
 * same branch would be its own series only in the unprojected delta, which groups by the line's
 * functional currency code (`journal_line.functional_currency_code`); the projection stamps the
 * tenant's single functional currency on every row it writes, so it never holds one. What no
 * bounded read can see is an offset *within* one functional series between lines of different
 * transaction currencies, which the projection does not carry and the engine cannot post.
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
        requireNoLiveChildren(organisationId, accountId)
        requireNoOpenDrafts(organisationId, accountId)
        requireNoOpenPosition(organisationId, accountId)
    }

    /**
     * The `FX_ROUNDING` account stays in the chart while the tenant has one (ADR 0050 decision 6):
     * withdrawing it would leave a cross-currency manual journal nowhere to post its residue. A
     * replacement is a new account, designated as a draft once this one is cancelled or released.
     */
    private fun requireNotDesignated(account: GlAccount) {
        if (account.designation == GlAccountDesignation.FX_ROUNDING) {
            throw ConflictException(
                code = PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE,
                safeDetail =
                    "Account ${account.code.value} is this organisation's FX-rounding account " +
                        "and cannot be deactivated.",
            )
        }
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
                        "before deactivating the account.",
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

    internal companion object {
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
