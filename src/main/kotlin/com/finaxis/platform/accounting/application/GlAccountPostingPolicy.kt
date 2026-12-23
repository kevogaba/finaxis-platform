package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.InvalidOperationException

/**
 * Whether a GL account may receive a posting.
 *
 * The first thrower of [PostingErrorCodes.ACCOUNT_NOT_POSTABLE], which issue #31 published as part
 * of the public error contract and which nothing had raised.
 *
 * **It enforces eligibility, not receipt.** Issue #37's acceptance criterion reads *"only ACTIVE,
 * postable accounts may receive journal lines"*, and that sentence is about `journal_line`, which
 * issue #40 creates. What can be enforced today is that an account offered to the posting path is
 * refused unless it is `ACTIVE` and `POSTABLE`; the posting engine (#41) is what calls this before
 * it writes a line. Saying so is better than a test asserting a rule no code path can break yet.
 *
 * Lives in the application layer rather than beside [
 * com.finaxis.platform.accounting.domain.ChartHierarchyPolicy] because the code it raises is part
 * of the module's published application contract, and the domain does not depend on the
 * application.
 */
object GlAccountPostingPolicy {
    /** Rejects an account that is not both `ACTIVE` and `POSTABLE`. */
    fun requirePostable(account: GlAccount) {
        if (!account.isPostable) {
            throw notPostable("Account ${account.code} is not an active posting account.")
        }
    }

    /**
     * Rejects a line on the tenant's `FX_REVALUATION` account in a journal that is not one a
     * revaluation account may carry (`V54`, ADR 0055 decision 4): a `REVALUATION`, the `REVERSAL`
     * of one, or a year-end `CLOSING`, which clears the account like any
     * income or expense. `manual_posting_allowed = false` stops a person's manual journal, but a
     * posting rule and the engine's ordinary settlement check only that the account is postable,
     * so the restriction is its own check, asked at posting and at posting-rule submission (the
     * rule's entry type is [JournalEntryType.STANDARD]). A reversal is admitted whatever it
     * reverses: it mirrors lines that were admitted when they were posted.
     */
    fun requireAdmitsEntryType(
        account: GlAccount,
        entryType: JournalEntryType,
    ) {
        requireInterBranchAdmits(account, entryType)
        requireReservesAdmit(account, entryType)
        if (account.designation == GlAccountDesignation.FX_REVALUATION &&
            entryType !in REVALUATION_ACCOUNT_ENTRY_TYPES
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED,
                safeDetail =
                    "Account ${account.code} is the FX-revaluation account: only a revaluation " +
                        "journal, its reversal, a year-end close or an opening may post to it.",
            )
        }
        // The engine's derived realised line is appended after this check runs, so a leg that
        // names the account reached here from a caller or a rule: refused for every entry type but
        // the reversal that mirrors a derived line (ADR 0058 decision 7).
        if (account.designation == GlAccountDesignation.FX_REALISED &&
            entryType !in REALISED_ACCOUNT_ENTRY_TYPES
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FX_REALISED_ACCOUNT_RESTRICTED,
                safeDetail =
                    "Account ${account.code} is the FX-realised account: only the engine's " +
                        "derived settlement line, its reversal, a year-end close or an opening " +
                        "may post to it.",
            )
        }
    }

    /**
     * Rejects a line on retained earnings or on the statutory reserve from anything but the acts
     * that may move them (#524, ADR 0061 A7): a manual journal or a posting rule could otherwise
     * take the surplus out before the statutory minimum is applied. A reversal is admitted, since
     * it mirrors lines that were admitted when they were posted.
     */
    private fun requireReservesAdmit(
        account: GlAccount,
        entryType: JournalEntryType,
    ) {
        if (account.designation == GlAccountDesignation.RETAINED_EARNINGS &&
            entryType !in RETAINED_EARNINGS_ENTRY_TYPES
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_RESTRICTED,
                safeDetail =
                    "Account ${account.code} is the retained-earnings account: only a year-end " +
                        "close, a surplus appropriation, an opening or a reversal may post to it.",
            )
        }
        if (account.designation == GlAccountDesignation.STATUTORY_RESERVE &&
            entryType !in STATUTORY_RESERVE_ENTRY_TYPES
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_RESTRICTED,
                safeDetail =
                    "Account ${account.code} is the statutory reserve: only a surplus " +
                        "appropriation, an opening or a reversal may post to it.",
            )
        }
    }

    /**
     * Rejects a line on the tenant's `INTER_BRANCH` account in a journal that is not a reversal
     * (`V70`, ADR 0061 A1). The engine's balancing line is appended after this check, as the
     * realised line is, so a caller or a rule that names the account is refused for every entry
     * type but the reversal that mirrors a balancing line.
     */
    private fun requireInterBranchAdmits(
        account: GlAccount,
        entryType: JournalEntryType,
    ) {
        if (account.designation == GlAccountDesignation.INTER_BRANCH &&
            entryType != JournalEntryType.REVERSAL
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.INTER_BRANCH_ACCOUNT_RESTRICTED,
                safeDetail =
                    "Account ${account.code} is the inter-branch account: only the engine's " +
                        "balancing line, or the reversal of one, may post to it.",
            )
        }
    }

    /**
     * Rejects an account a **reversal** leg may not name: one that is not `POSTABLE`, or is neither
     * `ACTIVE` nor `INACTIVE`.
     *
     * The one relaxation of [requirePostable], and a reversal's alone (#357). A reversal mirrors
     * lines that already exist, so every account it names already received a posting; `V7` states
     * that an account legitimately becomes `INACTIVE` after it has lines, and nothing about
     * deactivation asks whether a journal on it might still need correcting. Requiring `ACTIVE`
     * here made deactivation a one-way door for every error booked to the account: the only legal
     * correction (ADR 0020) was refused for good. An inactive account still refuses every new
     * posting - standard, manual or rule-resolved - through [requirePostable]; the reversal only
     * takes back what was already there. `DRAFT` and `PENDING_APPROVAL` can never hold a line, and
     * `POSTABLE` is still required because a header account never could either.
     */
    fun requireReversible(account: GlAccount) {
        val statusAdmits =
            account.status == GlAccountStatus.ACTIVE || account.status == GlAccountStatus.INACTIVE
        if (!statusAdmits || account.usage != AccountUsage.POSTABLE) {
            throw notPostable("Account ${account.code} cannot receive a reversal line.")
        }
    }

    /**
     * Rejects a manual journal against an account that has not opted into manual posting.
     *
     * `manual_posting_allowed` defaults to false in the schema, so an account fed by a posting
     * rule or a subsidiary ledger refuses hand-written entries until someone deliberately opens it.
     */
    fun requireManualPostingAllowed(account: GlAccount) {
        requirePostable(account)
        if (account.isControlAccount) {
            throw notPostable(
                "Account ${account.code} is a control account; a manual entry would break its " +
                    "sub-ledger reconciliation.",
            )
        }
        if (!account.manualPostingAllowed) {
            throw notPostable("Account ${account.code} does not accept manual journal entries.")
        }
    }

    /** The journals that may carry a line on the statutory reserve (#524). */
    private val STATUTORY_RESERVE_ENTRY_TYPES =
        setOf(
            JournalEntryType.APPROPRIATION,
            JournalEntryType.OPENING,
            JournalEntryType.REVERSAL,
        )

    /** The journals that may carry a line on retained earnings: the reserve's, and the close. */
    private val RETAINED_EARNINGS_ENTRY_TYPES =
        STATUTORY_RESERVE_ENTRY_TYPES + JournalEntryType.CLOSING

    /** The entry types the FX-realised account admits (ADR 0058, #520 R5). */
    private val REALISED_ACCOUNT_ENTRY_TYPES =
        setOf(JournalEntryType.REVERSAL, JournalEntryType.CLOSING, JournalEntryType.OPENING)

    /** The journals that may carry a line on the `FX_REVALUATION` account (`CLOSING`: #370). */
    private val REVALUATION_ACCOUNT_ENTRY_TYPES =
        setOf(
            JournalEntryType.REVALUATION,
            JournalEntryType.REVERSAL,
            JournalEntryType.CLOSING,
            JournalEntryType.OPENING,
        )

    private fun notPostable(detail: String) =
        InvalidOperationException(
            code = PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            safeDetail = detail,
        )
}
