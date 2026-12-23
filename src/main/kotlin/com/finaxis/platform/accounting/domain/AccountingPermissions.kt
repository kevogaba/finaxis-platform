package com.finaxis.platform.accounting.domain

/**
 * Accounting permission codes, seeded into the `permission` catalogue by
 * `V5__accounting_permission_catalogue.sql`.
 *
 * This is the repository's first central permission-code constants object. Foundation code refers
 * to codes as inline string literals, which works but offers no protection against a typo or a
 * code that was never seeded. `AccountingPermissionCatalogueTests` asserts this object and the
 * database catalogue agree in both directions, closing that gap for accounting from day one.
 *
 * Runtime authorization evaluates these codes, never role names.
 */
object AccountingPermissions {
    /** View the organisation chart of accounts. */
    const val GL_ACCOUNT_VIEW = "gl_account.view"

    /** Create a general-ledger account draft. */
    const val GL_ACCOUNT_CREATE = "gl_account.create"

    /** Amend a general-ledger account. */
    const val GL_ACCOUNT_UPDATE = "gl_account.update"

    /** Submit a general-ledger account for approval. */
    const val GL_ACCOUNT_SUBMIT = "gl_account.submit"

    /** Approve and activate a general-ledger account. */
    const val GL_ACCOUNT_APPROVE = "gl_account.approve"

    /** Stop posting to a general-ledger account. */
    const val GL_ACCOUNT_DEACTIVATE = "gl_account.deactivate"

    /** View fiscal years and periods. */
    const val FISCAL_PERIOD_VIEW = "fiscal_period.view"

    /** Open a fiscal year or period for posting. */
    const val FISCAL_PERIOD_OPEN = "fiscal_period.open"

    /** Close a fiscal year or period. */
    const val FISCAL_PERIOD_CLOSE = "fiscal_period.close"

    /** Reopen a closed fiscal period. Break-glass: granted deliberately, per tenant. */
    const val FISCAL_PERIOD_REOPEN = "fiscal_period.reopen"

    /**
     * Permanently lock a closed fiscal period (`V41`, #364). Irreversible, so checked through the
     * break-glass path and held by no non-admin default bundle; until `V41` a lock was authorised
     * by [FISCAL_PERIOD_CLOSE].
     */
    const val FISCAL_PERIOD_LOCK = "fiscal_period.lock"

    /** View journal entries and lines. */
    const val JOURNAL_VIEW = "journal.view"

    /** Prepare a manual journal. */
    const val JOURNAL_CREATE_MANUAL = "journal.create_manual"

    /** Submit a manual journal for approval. */
    const val JOURNAL_SUBMIT = "journal.submit"

    /** Approve a manual journal, which posts it. */
    const val JOURNAL_APPROVE = "journal.approve"

    /** Reverse a posted journal with a contra entry. */
    const val JOURNAL_REVERSE = "journal.reverse"

    /** Post into a period earlier than the business date. Break-glass. */
    const val JOURNAL_POST_PRIOR_PERIOD = "journal.post_prior_period"

    /**
     * Post one posting request as a linked journal in each branch it names. Checked in the
     * request's own branch only: a counterpart branch needs no permission of its own (V70, ADR 0061
     * B2). Administrators only.
     */
    const val JOURNAL_POST_INTER_BRANCH = "journal.post_inter_branch"

    /** View posting rules and their versions. */
    const val POSTING_RULE_VIEW = "posting_rule.view"

    /** Create a posting rule. */
    const val POSTING_RULE_CREATE = "posting_rule.create"

    /** Create a new version of a posting rule. */
    const val POSTING_RULE_UPDATE = "posting_rule.update"

    /** Submit a posting-rule version for approval. */
    const val POSTING_RULE_SUBMIT = "posting_rule.submit"

    /** Approve a posting-rule version, which activates it. */
    const val POSTING_RULE_APPROVE = "posting_rule.approve"

    /** View control-account reconciliation results. */
    const val RECONCILIATION_VIEW = "reconciliation.view"

    /** Run a control-account reconciliation. */
    const val RECONCILIATION_RUN = "reconciliation.run"

    /** Resolve or override a reconciliation break. */
    const val RECONCILIATION_RESOLVE = "reconciliation.resolve"

    /** View trial balance, GL ledger and financial statements. */
    const val ACCOUNTING_REPORT_VIEW = "accounting_report.view"

    /** Export accounting reports out of the platform. */
    const val ACCOUNTING_REPORT_EXPORT = "accounting_report.export"

    /**
     * Cancel a GL account or manual-journal `DRAFT` whose author can no longer act (`V45`, #390).
     * Break-glass: held by the administrator roles only, checked with no system-actor exemption,
     * and requires both [GL_ACCOUNT_VIEW] and [JOURNAL_VIEW].
     */
    const val ACCOUNTING_DRAFT_CANCEL = "accounting_draft.cancel"

    /** View reference exchange rates and the rate tolerance (`V53`, #444). */
    const val EXCHANGE_RATE_VIEW = "exchange_rate.view"

    /** Propose, or withdraw one's own proposal of, a reference exchange rate. */
    const val EXCHANGE_RATE_PROPOSE = "exchange_rate.propose"

    /** Approve or reject a reference exchange rate another person proposed. */
    const val EXCHANGE_RATE_APPROVE = "exchange_rate.approve"

    /**
     * Propose the tolerance on declared rates. Administrator-only: held by no non-admin default
     * bundle, because loosening the band weakens the rate check (ADR 0054 decision 8).
     */
    const val EXCHANGE_RATE_TOLERANCE_PROPOSE = "exchange_rate_tolerance.propose"

    /** Approve, reject or retire the tolerance on declared rates. Administrator-only. */
    const val EXCHANGE_RATE_TOLERANCE_APPROVE = "exchange_rate_tolerance.approve"

    /**
     * Propose, or withdraw one's own proposal of, the balance a suspense or clearing account may
     * hold before the monitoring alerts (`V56`, #449). Administrator-only: raising a threshold
     * silences an alert.
     */
    const val BALANCE_WATCH_THRESHOLD_PROPOSE = "balance_watch_threshold.propose"

    /** Approve or reject a balance-watch threshold another person proposed. Administrator-only. */
    const val BALANCE_WATCH_THRESHOLD_APPROVE = "balance_watch_threshold.approve"

    /**
     * View the account-role mapping sets a posting rule resolves its roles through (`V69`,
     * #518, ADR 0061). The two mutations below require it and [GL_ACCOUNT_VIEW].
     */
    const val ACCOUNT_MAPPING_VIEW = "account_mapping.view"

    /**
     * Create, edit, submit, withdraw and cancel an account mapping set one proposes (#518). Held
     * by the operator role and the administrators.
     */
    const val ACCOUNT_MAPPING_PROPOSE = "account_mapping.propose"

    /**
     * Approve, return or retire an account mapping set another person proposed (#518). Held by
     * the approver role and the administrators; a person never approves their own set.
     */
    const val ACCOUNT_MAPPING_APPROVE = "account_mapping.approve"

    /** View period-end foreign-currency revaluation runs (`V54`, #445). */
    const val FX_REVALUATION_VIEW = "fx_revaluation.view"

    /**
     * Run the period-end revaluation of foreign monetary balances, which posts its journals to the
     * period being revalued **without** `journal.post_prior_period` (ADR 0055 decision 6). Held by
     * the administrators and the default `ACCOUNTING_APPROVER`; not break-glass, because a run is
     * a determined computation (every input is a ledger balance or an approved rate), not an
     * exception to a control.
     */
    const val FX_REVALUATION_RUN = "fx_revaluation.run"

    /** Chart-of-accounts lifecycle codes. */
    val CHART_OF_ACCOUNTS: Set<String> =
        setOf(
            GL_ACCOUNT_VIEW,
            GL_ACCOUNT_CREATE,
            GL_ACCOUNT_UPDATE,
            GL_ACCOUNT_SUBMIT,
            GL_ACCOUNT_APPROVE,
            GL_ACCOUNT_DEACTIVATE,
        )

    /** Fiscal-calendar codes, covering both fiscal years and their periods. */
    val FISCAL_PERIOD: Set<String> =
        setOf(
            FISCAL_PERIOD_VIEW,
            FISCAL_PERIOD_OPEN,
            FISCAL_PERIOD_CLOSE,
            FISCAL_PERIOD_REOPEN,
            FISCAL_PERIOD_LOCK,
        )

    /** Journal codes, covering manual preparation, approval, posting and reversal. */
    val JOURNAL: Set<String> =
        setOf(
            JOURNAL_VIEW,
            JOURNAL_CREATE_MANUAL,
            JOURNAL_SUBMIT,
            JOURNAL_APPROVE,
            JOURNAL_REVERSE,
            JOURNAL_POST_PRIOR_PERIOD,
            JOURNAL_POST_INTER_BRANCH,
        )

    /** Posting-rule codes. */
    val POSTING_RULE: Set<String> =
        setOf(
            POSTING_RULE_VIEW,
            POSTING_RULE_CREATE,
            POSTING_RULE_UPDATE,
            POSTING_RULE_SUBMIT,
            POSTING_RULE_APPROVE,
        )

    /** Control-account reconciliation codes. */
    val RECONCILIATION: Set<String> =
        setOf(RECONCILIATION_VIEW, RECONCILIATION_RUN, RECONCILIATION_RESOLVE)

    /** Accounting reporting codes. */
    val REPORTING: Set<String> = setOf(ACCOUNTING_REPORT_VIEW, ACCOUNTING_REPORT_EXPORT)

    /** The administrator's recovery of drafts whose author can no longer act (#390). */
    val DRAFT_RECOVERY: Set<String> = setOf(ACCOUNTING_DRAFT_CANCEL)

    /** Reference exchange rates and their tolerance (#444). */
    val EXCHANGE_RATE: Set<String> =
        setOf(
            EXCHANGE_RATE_VIEW,
            EXCHANGE_RATE_PROPOSE,
            EXCHANGE_RATE_APPROVE,
            EXCHANGE_RATE_TOLERANCE_PROPOSE,
            EXCHANGE_RATE_TOLERANCE_APPROVE,
        )

    /** Period-end foreign-currency revaluation (#445). */
    val FX_REVALUATION: Set<String> = setOf(FX_REVALUATION_VIEW, FX_REVALUATION_RUN)

    /**
     * The balance-watch threshold codes (#449), which no non-admin default bundle may hold. Views
     * need `gl_account.view`, which they require.
     */
    val BALANCE_WATCH_THRESHOLD: Set<String> =
        setOf(BALANCE_WATCH_THRESHOLD_PROPOSE, BALANCE_WATCH_THRESHOLD_APPROVE)

    /** View the opening-balance batches and their lines (`V71`, #520). */
    const val OPENING_BALANCE_VIEW = "opening_balance.view"

    /** Create, amend, submit and withdraw one's own opening-balance batch (`V71`, #520). */
    const val OPENING_BALANCE_PREPARE = "opening_balance.prepare"

    /**
     * Approve or reject an opening-balance batch another person prepared; the approval posts its
     * `OPENING` journals (`V71`, #520, ADR 0061 B4). No amount limit applies to an opening.
     */
    const val OPENING_BALANCE_APPROVE = "opening_balance.approve"

    /**
     * Reverse a posted opening-balance batch before the tenant trades (`V71`, #520). Break-glass:
     * held by the administrators only, and checked through the break-glass path.
     */
    const val OPENING_BALANCE_REVERSE = "opening_balance.reverse"

    /** The opening-balance codes (#520). */
    val OPENING_BALANCE: Set<String> =
        setOf(
            OPENING_BALANCE_VIEW,
            OPENING_BALANCE_PREPARE,
            OPENING_BALANCE_APPROVE,
            OPENING_BALANCE_REVERSE,
        )

    /** Request or withdraw the adoption of a pack's chart template (`V73`, #523). */
    const val CHART_TEMPLATE_ADOPT = "chart_template.adopt"

    /**
     * Approve or reject another person's chart-template adoption; the approval creates and
     * approves every account of the template (`V73`, #523, ADR 0061 B8).
     */
    const val CHART_TEMPLATE_APPROVE = "chart_template.approve"

    /** The chart-template adoption codes (#523). */
    val CHART_TEMPLATE: Set<String> = setOf(CHART_TEMPLATE_ADOPT, CHART_TEMPLATE_APPROVE)

    /** View the surplus appropriations and their lines (`V74`, #524). */
    const val APPROPRIATION_VIEW = "appropriation.view"

    /** Create, amend, submit and withdraw one's own surplus appropriation (`V74`, #524). */
    const val APPROPRIATION_PREPARE = "appropriation.prepare"

    /**
     * Approve or reject another person's surplus appropriation; the approval posts its
     * `APPROPRIATION` journal (`V74`, #524, ADR 0061 D11). The amount limits apply.
     */
    const val APPROPRIATION_APPROVE = "appropriation.approve"

    /** The surplus appropriation codes (#524). */
    val APPROPRIATION: Set<String> =
        setOf(APPROPRIATION_VIEW, APPROPRIATION_PREPARE, APPROPRIATION_APPROVE)

    /** The account-role mapping set codes (#518). */
    val ACCOUNT_MAPPING: Set<String> =
        setOf(ACCOUNT_MAPPING_VIEW, ACCOUNT_MAPPING_PROPOSE, ACCOUNT_MAPPING_APPROVE)

    /**
     * The tolerance codes, which no non-admin default bundle may hold (#444). Not break-glass:
     * they are ordinary two-person codes, only held by the administrators.
     */
    val EXCHANGE_RATE_TOLERANCE: Set<String> =
        setOf(EXCHANGE_RATE_TOLERANCE_PROPOSE, EXCHANGE_RATE_TOLERANCE_APPROVE)

    /**
     * Codes that must never appear in a NON-ADMIN default role bundle, each checked through the
     * break-glass path (no system-actor exemption, a refusal audited `DENIED`). Reopening a closed
     * period, permanently locking one and posting into a prior one are exceptional operations,
     * granted deliberately per tenant rather than inherited by anyone who happens to hold an
     * accounting role; the lock is here because nothing reverses it (#364), and the cancellation
     * of another author's draft because it is the one act that overrides the author-only rule on a
     * draft (#390), and the reversal of a posted opening balance (#520, `V71`). The administrator
     * roles (`TENANT_ADMIN`, the bootstrap `local-admin`, `PLATFORM_SUPER_ADMIN`) hold every
     * permission of their scope and so hold them; use stays audited and lock-checked where it is
     * enforced.
     */
    val BREAK_GLASS: Set<String> =
        setOf(
            FISCAL_PERIOD_REOPEN,
            FISCAL_PERIOD_LOCK,
            JOURNAL_POST_PRIOR_PERIOD,
            ACCOUNTING_DRAFT_CANCEL,
            OPENING_BALANCE_REVERSE,
        )

    /** Every accounting permission code. */
    val ALL: Set<String> =
        CHART_OF_ACCOUNTS + FISCAL_PERIOD + JOURNAL + POSTING_RULE + RECONCILIATION + REPORTING +
            DRAFT_RECOVERY + EXCHANGE_RATE + FX_REVALUATION + BALANCE_WATCH_THRESHOLD +
            ACCOUNT_MAPPING + OPENING_BALANCE + CHART_TEMPLATE + APPROPRIATION
}
