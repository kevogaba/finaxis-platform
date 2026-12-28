package com.finaxis.platform.accounting.domain

/**
 * Every audit action name accounting writes: the single source the audit factory and the
 * free-text scan read (#386).
 *
 * `AccountingAuditCommands` refuses an action that is not in [ALL], and `AccountingAuditScan`
 * derives the action families it reads from [ALL] ([FAMILIES]), so an action added here is scanned
 * by default and an action not added here cannot be written. `AccountingAuditScanCoverageTests`
 * fails when a constant declared here is missing from [ALL].
 *
 * Most are the **high-risk** actions: `HighRiskOperationAuditCoverageTests` requires every HIGH and
 * CRITICAL accounting permission to have a mapped audit action, so adding a high-risk permission
 * without deciding how it is audited fails the build. That test keeps its own copy of the mapping
 * and does not read this object; these constants are what production call sites reference. The
 * routine actions under "Routine actions" below are here for the factory and the scan only: they
 * are not high-risk operations, and that test does not track them.
 */
object AccountingAuditActions {
    /** A general-ledger account was approved, which activates it. */
    const val GL_ACCOUNT_APPROVE = "gl_account.approve"

    /** A general-ledger account was deactivated, stopping further posting to it. */
    const val GL_ACCOUNT_DEACTIVATE = "gl_account.deactivate"

    /** A fiscal year or period was opened for posting. */
    const val FISCAL_PERIOD_OPEN = "fiscal_period.open"

    /** A fiscal year or period was closed. */
    const val FISCAL_PERIOD_CLOSE = "fiscal_period.close"

    /** A closed fiscal period was reopened. */
    const val FISCAL_PERIOD_REOPEN = "fiscal_period.reopen"

    /**
     * A fiscal period was locked, which is permanent.
     *
     * Distinct from [FISCAL_PERIOD_CLOSE], and since `V41` (#364) gated by its own permission: a
     * close can be undone by an audited reopen and a lock cannot, so an auditor has to be able to
     * tell the two apart in `audit_event` without joining the transition log.
     */
    const val FISCAL_PERIOD_LOCK = "fiscal_period.lock"

    /**
     * A person asked for a fiscal period to be closed, for a second person to approve (#379,
     * ADR 0048). The approval writes [FISCAL_PERIOD_CLOSE], naming the request.
     */
    const val FISCAL_PERIOD_CLOSE_REQUEST = "fiscal_period.close_request"

    /** A second person rejected a fiscal-period close request (#379). */
    const val FISCAL_PERIOD_CLOSE_REQUEST_REJECT = "fiscal_period.close_request_reject"

    /** The person who asked for a fiscal period's close withdrew the request (#379). */
    const val FISCAL_PERIOD_CLOSE_REQUEST_WITHDRAW = "fiscal_period.close_request_withdraw"

    /**
     * An administrator cancelled a GL account `DRAFT` whose author can no longer act (#390),
     * freeing its code. `HIGH`: it overrides the author-only rule on a draft.
     */
    const val GL_ACCOUNT_CANCEL_STRANDED = "gl_account.cancel_stranded"

    /**
     * An administrator cancelled a manual-journal `DRAFT` whose maker can no longer act (#390).
     * Distinct from the maker's own cancel, which leaves only its transition-log row.
     */
    const val JOURNAL_CANCEL_STRANDED = "journal.cancel_stranded"

    /** A manual journal was prepared. */
    const val JOURNAL_CREATE_MANUAL = "journal.create_manual"

    /**
     * A draft manual journal's header and lines were replaced by its maker.
     *
     * Audited even though it moves no state, because it is the one manual-journal operation that
     * is neither a transition nor a creation: `submit`, `approve`, `reject` and `cancel` all leave
     * a `manual_journal_transition_log` row, and an amendment left only a bumped `row_version`. It
     * can rewrite every amount, every account and the external reference a later audit event
     * claims, so an investigator reading `journal.create_manual` beside `journal.approve` would
     * otherwise see two entries that never described the same draft.
     */
    const val JOURNAL_AMEND_MANUAL = "journal.amend_manual"

    /** A manual journal was approved, which posts it. */
    const val JOURNAL_APPROVE = "journal.approve"

    /** A manual journal's maker submitting it; named only on a refused attempt's `DENIED` row. */
    const val JOURNAL_SUBMIT = "journal.submit"

    /** A manual journal's maker cancelling it; named only on a refused attempt's `DENIED` row. */
    const val JOURNAL_CANCEL = "journal.cancel"

    /**
     * A checker refusing a manual journal. Audited beside approval because the same CRITICAL
     * permission exercises both, and an adjustment that was refused is as much a control event as
     * one that was posted.
     */
    const val JOURNAL_REJECT = "journal.reject"

    /** A posted journal was reversed by a contra entry. */
    const val JOURNAL_REVERSE = "journal.reverse"

    /**
     * A reversal was asked for by an actor other than the one who made it, and answered with the
     * existing reversal's receipt (`replayed = true`, #405). Moves nothing; recorded because the
     * engine's fingerprint (ADR 0023) excludes the actor, so the second person would otherwise
     * leave no trace. A retry by the reverser themselves (a lost response) writes nothing.
     */
    const val JOURNAL_REVERSE_REPLAYED = "journal.reverse_replayed"

    /** A posting was made into a period earlier than the business date. */
    const val JOURNAL_POST_PRIOR_PERIOD = "journal.post_prior_period"

    /** A posting rule was created. */
    const val POSTING_RULE_CREATE = "posting_rule.create"

    /** A new version of a posting rule was created. */
    const val POSTING_RULE_CREATE_VERSION = "posting_rule.create_version"

    /** A posting-rule version was approved, which activates it. */
    const val POSTING_RULE_APPROVE = "posting_rule.approve"

    /**
     * Retiring a rule version. Distinct from approval because it can stop a product module
     * posting altogether, which is the change an auditor most wants to find by itself.
     */
    const val POSTING_RULE_RETIRE = "posting_rule.retire"

    /** A draft posting-rule version was withdrawn, by its author or by a recovering checker. */
    const val POSTING_RULE_CANCEL_VERSION = "posting_rule.cancel_version"

    /** A control-account reconciliation break was resolved or overridden. */
    const val RECONCILIATION_RESOLVE = "reconciliation.resolve"

    /**
     * A reconciliation run recorded `MATCHED` although the two balances differed, because the
     * deployment's configured tolerance (`finaxis.accounting.reconciliation-tolerance`) covered the
     * difference.
     *
     * Audited because it is the one way a non-zero difference becomes a passing verdict, and an
     * auditor has to be able to find every such run without scanning the evidence table. Written
     * for a scheduled run (actor type `SYSTEM`) and for a person's run alike.
     */
    const val RECONCILIATION_TOLERANCE_MATCH = "reconciliation.tolerance_match"

    /**
     * An operator rebuilt a slice of `gl_account_daily_balance` by hand.
     *
     * Audited for the same reason [RECONCILIATION_RESOLVE] is: it replaces derived financial rows
     * wholesale on a tenant, on one person's authority. The permission check proves the actor was
     * allowed to; only this records that they did, over what range, and to what effect.
     */
    const val DAILY_BALANCE_REBUILD = "daily_balance.rebuild"

    // ---- Routine actions: not high-risk, registered for the factory and the scan (#386) -------

    /** A general-ledger account was created, as a `DRAFT` (#368). */
    const val GL_ACCOUNT_CREATE = "gl_account.create"

    /** A general-ledger account's fields were amended (#368). */
    const val GL_ACCOUNT_UPDATE = "gl_account.update"

    /** A general-ledger account was submitted for approval. */
    const val GL_ACCOUNT_SUBMIT = "gl_account.submit"

    /**
     * A checker refused a submitted general-ledger account, returning it to `DRAFT`.
     *
     * Not a permission code: rejection is authorised by `gl_account.approve`, because the checker
     * who can approve is exactly who can refuse. It still needs an action of its own: an earlier
     * revision recorded a rejection as `gl_account.update`, and the audit query API filters on an
     * exact action, so a rejection was unsearchable.
     */
    const val GL_ACCOUNT_REJECT = "gl_account.reject"

    /** Records a change of an account's reporting-line classifications (#521). */
    const val GL_ACCOUNT_CLASSIFY = "gl_account.classify"

    /**
     * A fiscal year and all of its periods were created from a layout (#394). Routine: every period
     * starts `FUTURE`, so nothing can post until an audited `fiscal_period.open`.
     */
    const val FISCAL_YEAR_MATERIALISE = "fiscal_year.materialise"

    /** A fiscal year was created with no periods, to be divided one period at a time (#394). */
    const val FISCAL_YEAR_CREATE = "fiscal_year.create"

    /** A period was appended to a fiscal year that was not yet fully divided (#394). */
    const val FISCAL_PERIOD_ADD = "fiscal_period.add"

    /**
     * A checker refused a submitted posting-rule version. A successful rejection writes no audit
     * row (the version's transition log holds it, and it never governed anything); a refused
     * attempt, such as one with no reason, is recorded `DENIED` under this action (#389).
     */
    const val POSTING_RULE_REJECT = "posting_rule.reject"

    /**
     * A trial balance was exported as CSV (ADR 0051, owner decision Q4). `MEDIUM`, as its
     * permission `accounting_report.export` is: it moves nothing, but it puts the whole ledger's
     * balances in a file, so the row names who, which scope and how many rows, never an amount or
     * a cell. Also written, outcome `FAILURE`, for an export refused over its row cap.
     */
    const val ACCOUNTING_REPORT_EXPORT = "accounting_report.export"

    /**
     * A person proposed a reference exchange rate, for a second person to approve (#444, ADR 0054).
     * `MEDIUM`, as `exchange_rate.propose` is: nothing reads the rate until it is approved. One row
     * per rate, naming its currency, type and date and never its value.
     */
    const val EXCHANGE_RATE_PROPOSE = "exchange_rate.propose"

    /**
     * A second person approved a reference exchange rate, which makes it the one in force for its
     * key and supersedes an earlier approved rate for the same key (#444). `HIGH`.
     */
    const val EXCHANGE_RATE_APPROVE = "exchange_rate.approve"

    /** A second person rejected a reference exchange rate (#444); the reason stays on the rate. */
    const val EXCHANGE_RATE_REJECT = "exchange_rate.reject"

    /** The person who proposed a reference exchange rate withdrew it (#444). */
    const val EXCHANGE_RATE_WITHDRAW = "exchange_rate.withdraw"

    /**
     * Someone other than its approver took an approved reference exchange rate out of force.
     * `HIGH`: postings on that date lose their reference, and a close its closing rate. The reason
     * stays on the rate.
     */
    const val EXCHANGE_RATE_REVOKE = "exchange_rate.revoke"

    /**
     * A person proposed the tolerance band on declared rates, or its replacement (#444, ADR 0054).
     * `HIGH`: an approved default turns the posting check on, so the proposal is a control change.
     */
    const val EXCHANGE_RATE_TOLERANCE_PROPOSE = "exchange_rate_tolerance.propose"

    /**
     * A second person approved a tolerance band (#444), which turns the posting check on when it is
     * the tenant default and retires the band it replaces. `HIGH`.
     */
    const val EXCHANGE_RATE_TOLERANCE_APPROVE = "exchange_rate_tolerance.approve"

    /** A second person rejected a tolerance proposal (#444); the reason stays on the row. */
    const val EXCHANGE_RATE_TOLERANCE_REJECT = "exchange_rate_tolerance.reject"

    /** The person who proposed a tolerance withdrew the proposal (#444). */
    const val EXCHANGE_RATE_TOLERANCE_WITHDRAW = "exchange_rate_tolerance.withdraw"

    /**
     * A second person retired an approved tolerance (#444). `HIGH`: retiring the only default turns
     * the posting check off.
     */
    const val EXCHANGE_RATE_TOLERANCE_RETIRE = "exchange_rate_tolerance.retire"

    /** A person proposed a balance-watch threshold (#449). `MEDIUM`; no amount in the audit. */
    const val BALANCE_WATCH_THRESHOLD_PROPOSE = "balance_watch_threshold.propose"

    /** A second person approved a balance-watch threshold (#449), replacing the one in force. */
    const val BALANCE_WATCH_THRESHOLD_APPROVE = "balance_watch_threshold.approve"

    /** A second person rejected a balance-watch threshold (#449); the reason stays on the row. */
    const val BALANCE_WATCH_THRESHOLD_REJECT = "balance_watch_threshold.reject"

    /** The person who proposed a balance-watch threshold withdrew it (#449). */
    const val BALANCE_WATCH_THRESHOLD_WITHDRAW = "balance_watch_threshold.withdraw"

    /**
     * A person ran the period-end revaluation of foreign monetary balances (#445, ADR 0055).
     * `MEDIUM`, as `fx_revaluation.run` is. One row per run, naming the run, its period and
     * counts: the balances, rate and adjustments stay on `fx_revaluation_line`, never here (#366).
     */
    const val FX_REVALUATION_RUN = "fx_revaluation.run"

    /** A person created an account mapping set (#518, ADR 0061). `MEDIUM`; rows hold mappings. */
    const val ACCOUNT_MAPPING_CREATE = "account_mapping.create"

    /** The author amended a draft account mapping set (#518). `MEDIUM`; mappings stay on rows. */
    const val ACCOUNT_MAPPING_AMEND = "account_mapping.amend"

    /** The author submitted an account mapping set for approval (#518). `MEDIUM`. */
    const val ACCOUNT_MAPPING_SUBMIT = "account_mapping.submit"

    /** A second person approved an account mapping set (#518). `HIGH`: it changes what posts. */
    const val ACCOUNT_MAPPING_APPROVE = "account_mapping.approve"

    /** A checker returned a pending account mapping set to draft; the reason stays on the row. */
    const val ACCOUNT_MAPPING_RETURN = "account_mapping.return"

    /** A draft account mapping set was withdrawn (#518). `MEDIUM`. */
    const val ACCOUNT_MAPPING_CANCEL = "account_mapping.cancel"

    /** An approved account mapping set was retired (#518). `HIGH`: new postings stop resolving. */
    const val ACCOUNT_MAPPING_RETIRE = "account_mapping.retire"

    /** A surplus appropriation was created in draft (`V74`, #524). `HIGH`. */
    const val APPROPRIATION_CREATE = "appropriation.create"

    /** The maker amended a draft appropriation (#524). `HIGH`. */
    const val APPROPRIATION_AMEND = "appropriation.amend"

    /** The maker submitted an appropriation for approval (#524). `HIGH`. */
    const val APPROPRIATION_SUBMIT = "appropriation.submit"

    /** The maker withdrew a draft appropriation (#524). `HIGH`. */
    const val APPROPRIATION_CANCEL = "appropriation.cancel"

    /** An administrator cancelled a draft appropriation whose maker can no longer act. */
    const val APPROPRIATION_CANCEL_STRANDED = "appropriation.cancel_stranded"

    /** A second person approved an appropriation, and its journal posted (#524). `CRITICAL`. */
    const val APPROPRIATION_APPROVE = "appropriation.approve"

    /** A second person rejected an appropriation back to draft; the reason stays on its row. */
    const val APPROPRIATION_REJECT = "appropriation.reject"

    /** A posted appropriation was reversed (#524). `CRITICAL`. */
    const val APPROPRIATION_REVERSE = "appropriation.reverse"

    /** An opening-balance batch was created in draft (`V71`, #520). `HIGH`. */
    const val OPENING_BALANCE_CREATE = "opening_balance.create"

    /** The maker amended a draft batch's date or description (#520). `HIGH`. */
    const val OPENING_BALANCE_AMEND = "opening_balance.amend"

    /** The maker replaced a draft batch's lines, by JSON or CSV (#520). `HIGH`. */
    const val OPENING_BALANCE_REPLACE_LINES = "opening_balance.replace_lines"

    /** The maker submitted a batch for approval (#520). `HIGH`. */
    const val OPENING_BALANCE_SUBMIT = "opening_balance.submit"

    /** A second person approved a batch, and its `OPENING` journals posted (#520). `CRITICAL`. */
    const val OPENING_BALANCE_APPROVE = "opening_balance.approve"

    /** A second person rejected a batch back to draft; the reason stays on its row (#520). */
    const val OPENING_BALANCE_REJECT = "opening_balance.reject"

    /** The maker took a batch that waited for approval back to draft. `HIGH`. */
    const val OPENING_BALANCE_WITHDRAW = "opening_balance.withdraw"

    /** The maker withdrew a draft batch (#520). `HIGH`. */
    const val OPENING_BALANCE_CANCEL = "opening_balance.cancel"

    /** An administrator cancelled a stranded draft (#520, R3). `HIGH`. */
    const val OPENING_BALANCE_CANCEL_STRANDED = "opening_balance.cancel_stranded"

    /** A posted batch was reversed before trading, through break-glass (#520). `CRITICAL`. */
    const val OPENING_BALANCE_REVERSE = "opening_balance.reverse"

    /** A person requested the adoption of a chart template (#523). */
    const val CHART_TEMPLATE_ADOPT = "chart_template.adopt"

    /** A second person approved it and the whole chart was created (#523). `HIGH`. */
    const val CHART_TEMPLATE_APPROVE = "chart_template.approve"

    /** A second person rejected a request; the reason stays on its row (#523). */
    const val CHART_TEMPLATE_REJECT = "chart_template.reject"

    /** The maker withdrew a request (#523). */
    const val CHART_TEMPLATE_WITHDRAW = "chart_template.withdraw"

    /** Every accounting audit action: the set the factory admits and the scan's source. */
    val ALL: Set<String> =
        setOf(
            GL_ACCOUNT_APPROVE,
            GL_ACCOUNT_DEACTIVATE,
            GL_ACCOUNT_CANCEL_STRANDED,
            JOURNAL_CANCEL_STRANDED,
            FISCAL_PERIOD_OPEN,
            FISCAL_PERIOD_CLOSE,
            FISCAL_PERIOD_REOPEN,
            FISCAL_PERIOD_LOCK,
            FISCAL_PERIOD_CLOSE_REQUEST,
            FISCAL_PERIOD_CLOSE_REQUEST_REJECT,
            FISCAL_PERIOD_CLOSE_REQUEST_WITHDRAW,
            JOURNAL_CREATE_MANUAL,
            JOURNAL_AMEND_MANUAL,
            JOURNAL_SUBMIT,
            JOURNAL_APPROVE,
            JOURNAL_CANCEL,
            JOURNAL_REJECT,
            JOURNAL_REVERSE,
            JOURNAL_REVERSE_REPLAYED,
            JOURNAL_POST_PRIOR_PERIOD,
            POSTING_RULE_CREATE,
            POSTING_RULE_CREATE_VERSION,
            POSTING_RULE_APPROVE,
            POSTING_RULE_RETIRE,
            POSTING_RULE_CANCEL_VERSION,
            RECONCILIATION_RESOLVE,
            RECONCILIATION_TOLERANCE_MATCH,
            DAILY_BALANCE_REBUILD,
            GL_ACCOUNT_CREATE,
            GL_ACCOUNT_UPDATE,
            GL_ACCOUNT_SUBMIT,
            GL_ACCOUNT_REJECT,
            GL_ACCOUNT_CLASSIFY,
            POSTING_RULE_REJECT,
            FISCAL_YEAR_MATERIALISE,
            FISCAL_YEAR_CREATE,
            FISCAL_PERIOD_ADD,
            ACCOUNTING_REPORT_EXPORT,
            EXCHANGE_RATE_PROPOSE,
            EXCHANGE_RATE_APPROVE,
            EXCHANGE_RATE_REJECT,
            EXCHANGE_RATE_WITHDRAW,
            EXCHANGE_RATE_REVOKE,
            EXCHANGE_RATE_TOLERANCE_PROPOSE,
            EXCHANGE_RATE_TOLERANCE_APPROVE,
            EXCHANGE_RATE_TOLERANCE_REJECT,
            EXCHANGE_RATE_TOLERANCE_WITHDRAW,
            EXCHANGE_RATE_TOLERANCE_RETIRE,
            FX_REVALUATION_RUN,
            BALANCE_WATCH_THRESHOLD_PROPOSE,
            BALANCE_WATCH_THRESHOLD_APPROVE,
            BALANCE_WATCH_THRESHOLD_REJECT,
            BALANCE_WATCH_THRESHOLD_WITHDRAW,
            ACCOUNT_MAPPING_CREATE,
            ACCOUNT_MAPPING_AMEND,
            ACCOUNT_MAPPING_SUBMIT,
            ACCOUNT_MAPPING_APPROVE,
            ACCOUNT_MAPPING_RETURN,
            ACCOUNT_MAPPING_CANCEL,
            ACCOUNT_MAPPING_RETIRE,
            APPROPRIATION_CREATE,
            APPROPRIATION_AMEND,
            APPROPRIATION_SUBMIT,
            APPROPRIATION_CANCEL,
            APPROPRIATION_CANCEL_STRANDED,
            APPROPRIATION_APPROVE,
            APPROPRIATION_REJECT,
            APPROPRIATION_REVERSE,
            OPENING_BALANCE_CREATE,
            OPENING_BALANCE_AMEND,
            OPENING_BALANCE_REPLACE_LINES,
            OPENING_BALANCE_SUBMIT,
            OPENING_BALANCE_APPROVE,
            OPENING_BALANCE_REJECT,
            OPENING_BALANCE_WITHDRAW,
            OPENING_BALANCE_CANCEL,
            OPENING_BALANCE_CANCEL_STRANDED,
            OPENING_BALANCE_REVERSE,
            CHART_TEMPLATE_ADOPT,
            CHART_TEMPLATE_APPROVE,
            CHART_TEMPLATE_REJECT,
            CHART_TEMPLATE_WITHDRAW,
        )

    /**
     * The action families of [ALL], each as its prefix with the dot (`journal.`): what a reader of
     * `audit_event` filters on to find every accounting row, derived so it cannot fall behind.
     */
    val FAMILIES: Set<String> = ALL.map { it.substringBefore('.') + "." }.toSet()
}
