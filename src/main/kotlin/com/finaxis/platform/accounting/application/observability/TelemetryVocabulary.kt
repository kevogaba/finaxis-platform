package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.ledger.RateCheckOutcome
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus

/**
 * The shared tag value of a closed enum: its constant name in lower case (`PERIOD_CLOSED` becomes
 * `period_closed`). Every tag value in accounting telemetry is written through this one function,
 * never through `toString()` of an arbitrary object (ADR 0052, decision 2).
 */
fun Enum<*>.tag(): String = name.lowercase()

/** The kind of posting a caller asked for, as the `entry_type` tag (ADR 0052, decision 1). */
enum class PostingEntryKind {
    /** A financial fact posted through the posting engine. */
    STANDARD,

    /** A manual journal approved into the ledger. */
    MANUAL,

    /** A reversal of an earlier journal. */
    REVERSAL,

    /** A period-end revaluation of foreign monetary balances (`V54`, ADR 0055). */
    REVALUATION,

    /** The year-end close's journal (`V58`, ADR 0059). */
    CLOSING,

    /** An approved opening-balance batch's journal (`V71`, #520, ADR 0061 D5). */
    OPENING,
    APPROPRIATION,

    /** What a day that is over earned or cost (`V130`, #592, ADR 0068 N5). */
    ACCRUAL,
}

/** How one posting call ended, as the `outcome` tag of the posting meters. */
enum class PostingOutcome {
    /** The posting recorded a new journal. */
    POSTED,

    /** The posting recorded nothing: the source reference was already posted (`INV-7`). */
    REPLAYED,

    /** The posting was refused with an accounting error. */
    REJECTED,

    /** The posting failed with something that is not an accounting refusal. */
    ERROR,
}

/**
 * Why a posting was refused, as the `reason` tag. The set is closed: an error code this enum does
 * not name is [OTHER], never a new tag value (ADR 0052, decision 2).
 */
enum class RejectionReason {
    /** The journal's lines do not balance. */
    UNBALANCED,

    /** The covering fiscal period is closed. */
    PERIOD_CLOSED,

    /** No fiscal period covers the posting date. */
    PERIOD_NOT_FOUND,

    /** The covering fiscal period is not yet open. */
    PERIOD_NOT_YET_OPEN,

    /** The posting is dated before the open period and the caller lacks prior-period authority. */
    PRIOR_PERIOD_DENIED,

    /** The business date could not be read. */
    BUSINESS_DATE_UNAVAILABLE,

    /** A line names an account that cannot take postings. */
    ACCOUNT_NOT_POSTABLE,

    /** No posting rule resolves for the facts. */
    RULE_NOT_FOUND,

    /** More than one posting rule resolves for the facts. */
    RULE_AMBIGUOUS,

    /** The source reference was already posted with different content. */
    REQUEST_CONFLICT,

    /** The journal named for a reversal cannot be reversed. */
    REVERSAL_REFUSED,

    /** Any other or unknown error code. */
    OTHER,
    ;

    /** Maps accounting error codes to their reason. Unknown and null codes are [OTHER]. */
    companion object {
        private val BY_CODE: Map<String, RejectionReason> =
            mapOf(
                PostingErrorCodes.UNBALANCED_POSTING to UNBALANCED,
                PostingErrorCodes.PERIOD_CLOSED to PERIOD_CLOSED,
                PostingErrorCodes.PERIOD_NOT_FOUND to PERIOD_NOT_FOUND,
                PostingErrorCodes.PERIOD_NOT_YET_OPEN to PERIOD_NOT_YET_OPEN,
                PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE to BUSINESS_DATE_UNAVAILABLE,
                PostingErrorCodes.ACCOUNT_NOT_POSTABLE to ACCOUNT_NOT_POSTABLE,
                PostingErrorCodes.POSTING_RULE_NOT_FOUND to RULE_NOT_FOUND,
                PostingErrorCodes.POSTING_RULE_AMBIGUOUS to RULE_AMBIGUOUS,
                PostingErrorCodes.POSTING_REQUEST_CONFLICT to REQUEST_CONFLICT,
                PostingErrorCodes.JOURNAL_ALREADY_REVERSED to REVERSAL_REFUSED,
                PostingErrorCodes.REVERSAL_NOT_REVERSIBLE to REVERSAL_REFUSED,
                PostingErrorCodes.JOURNAL_SELF_REVERSAL to REVERSAL_REFUSED,
                PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL to REVERSAL_REFUSED,
                PostingErrorCodes.OPENING_JOURNAL_NOT_REVERSIBLE to REVERSAL_REFUSED,
                PostingErrorCodes.APPROPRIATION_JOURNAL_NOT_REVERSIBLE to REVERSAL_REFUSED,
                PostingErrorCodes.MODULE_JOURNAL_NOT_REVERSIBLE to REVERSAL_REFUSED,
            )

        /** The reason for [code], the stable error code of an accounting refusal. */
        fun of(code: String?): RejectionReason = BY_CODE[code] ?: OTHER
    }
}

/**
 * The engine stages of one posting, as the `stage` key of the stage observation. Each value names
 * one step of the posting path, so a slow stage is visible without a high-cardinality attribute.
 */
enum class PostingStage {
    /** The posting's facts are validated. */
    VALIDATE,

    /** The posting rules that resolve the legs are read. */
    RESOLVE_RULES,

    /** The accounts and the covering period are locked. */
    LOCK_ACCOUNTS,

    /** The legs are settled into functional amounts. */
    SETTLE,

    /** The journal number is allocated from its gapless counter. */
    NUMBER_ALLOCATION,

    /** The journal is written and verified against its lines. */
    WRITE_VERIFY,
}

/**
 * One run of the SERIALIZABLE posting transaction, as the `outcome` tag of the transaction counter.
 * A retry after a serialization failure records a further [ATTEMPT]; only the run that commits
 * records [COMMITTED] (ADR 0052, decision 1).
 */
enum class TransactionOutcome {
    /** The transaction body ran, including every retry. */
    ATTEMPT,

    /** The transaction committed. */
    COMMITTED,

    /** The transaction was refused and rolled back. */
    REFUSED,

    /** Every retry of the transaction was used up. */
    RETRIES_EXHAUSTED,

    /** The transaction failed with something that is not an accounting refusal. */
    ERROR,
}

/**
 * The invariant checks whose failure is an integrity violation, as the `check` tag of the
 * violation counter (ADR 0052, decision 9).
 */
enum class IntegrityCheck {
    /** A journal's header disagrees with its lines. */
    JOURNAL_VERIFICATION,

    /** The trial balance does not balance. */
    TRIAL_BALANCE,

    /** The balance sheet does not balance. */
    BALANCE_SHEET,

    /** The cash flow's opening cash and net change do not give its closing cash. */
    CASH_FLOW,

    /** The changes in equity do not end at assets less liabilities. */
    CHANGES_IN_EQUITY,

    /** The trial balance refused a period close. */
    PERIOD_CLOSE_TRIAL_BALANCE,
}

/**
 * What started a reconciliation run, as the `trigger` tag of the run counter (ADR 0052,
 * decision 14). A person's run through the API is [MANUAL]; the platform's sweep is [SCHEDULED].
 */
enum class RunTrigger {
    /** A person with `reconciliation.run` asked for the proof. */
    MANUAL,

    /** The platform's scheduled proof sweep ran it, attributed to the system actor. */
    SCHEDULED,
}

/**
 * The outcome of one reconciliation run, as the `status` tag of the run counter. It mirrors
 * [ReconciliationStatus] constant for constant, and [of] is an exhaustive `when` without an
 * `else`, so a status added to the domain does not compile until it has an outcome here.
 */
enum class ReconciliationOutcome {
    /** The two sides agreed within the run's tolerance. */
    MATCHED,

    /** The two sides disagreed, and the difference stands. */
    BREAK,

    /** A break a person other than the runner has signed off. */
    RESOLVED,
    ;

    /** Maps a domain [status] to its outcome; the mapping is total by construction. */
    companion object {
        /** The outcome that mirrors [status]. */
        fun of(status: ReconciliationStatus): ReconciliationOutcome =
            when (status) {
                ReconciliationStatus.MATCHED -> MATCHED
                ReconciliationStatus.BREAK -> BREAK
                ReconciliationStatus.RESOLVED -> RESOLVED
            }
    }
}

/**
 * One count of a proof sweep, as the `kind` tag of the findings gauge (ADR 0052, decisions 5 and
 * 14). One
 * constant per count of [ProofSweepRun], whose tag value is the constant's name in lower case
 * (`JOURNAL_ORGANISATIONS_UNSOUND` becomes `journal_organisations_unsound`). A reflective test
 * fails when [ProofSweepRun] gains a count that has no constant here.
 */
enum class SweepFindingKind(
    /** The count of a run that this kind names. */
    private val select: (ProofSweepRun) -> Int,
) {
    /** Control accounts the sweep considered. */
    CONTROL_ACCOUNTS(ProofSweepRun::controlAccounts),

    /** Control accounts reconciled and equal. */
    MATCHED(ProofSweepRun::matched),

    /** Control accounts matched only because the configured tolerance covered the difference. */
    TOLERANCE_MATCHED(ProofSweepRun::toleranceMatched),

    /** Control accounts reconciled and unequal: a new break. */
    BREAKS(ProofSweepRun::breaks),

    /** Control accounts whose projection failed a proof, so no reconciliation was recorded. */
    PROJECTION_UNSOUND(ProofSweepRun::projectionUnsound),

    /** Control accounts whose sub-ledger class has no provider yet. */
    NO_PROVIDER(ProofSweepRun::noProvider),

    /** Control accounts whose tenant is not eligible (inactive, or no business date). */
    NOT_ELIGIBLE(ProofSweepRun::notEligible),

    /** Control accounts whose proof threw. */
    FAILED(ProofSweepRun::failed),

    /** Projection rows that disagreed with the journal. */
    DRIFT_ROWS(ProofSweepRun::driftRows),

    /** Projection rows that did not continue their series. */
    OPENING_CHAIN_BREAKS(ProofSweepRun::openingChainBreaks),

    /** Control accounts whose tenant has never built its projection. */
    PROJECTION_NOT_BUILT(ProofSweepRun::projectionNotBuilt),

    /** Tenants whose journals the sweep proved. */
    JOURNAL_ORGANISATIONS(ProofSweepRun::journalOrganisations),

    /** Tenants whose journals in the window all agree with their lines. */
    JOURNAL_ORGANISATIONS_SOUND(ProofSweepRun::journalOrganisationsSound),

    /** Tenants with at least one journal that disagrees with its lines. */
    JOURNAL_ORGANISATIONS_UNSOUND(ProofSweepRun::journalOrganisationsUnsound),

    /** Tenants with no business date, so no window to prove. */
    JOURNAL_ORGANISATIONS_NOT_ELIGIBLE(ProofSweepRun::journalOrganisationsNotEligible),

    /** Tenants whose journal proof threw. */
    JOURNAL_PROOFS_FAILED(ProofSweepRun::journalProofsFailed),

    /** Journals whose lines disagree with their header. */
    UNSOUND_JOURNALS(ProofSweepRun::unsoundJournals),

    /** Foreign-currency accounts the sweep considered (#443, ADR 0053 decision 6). */
    FOREIGN_ACCOUNTS(ProofSweepRun::foreignAccounts),

    /** Foreign-currency accounts whose projection passed both proofs. */
    FOREIGN_PROJECTION_SOUND(ProofSweepRun::foreignProjectionSound),

    /** Foreign-currency accounts whose projection failed a proof. */
    FOREIGN_PROJECTION_UNSOUND(ProofSweepRun::foreignProjectionUnsound),

    /** Foreign-currency accounts whose tenant is not eligible (inactive, or no business date). */
    FOREIGN_NOT_ELIGIBLE(ProofSweepRun::foreignNotEligible),

    /** Foreign-currency accounts whose proof threw. */
    FOREIGN_PROOFS_FAILED(ProofSweepRun::foreignProofsFailed),

    /** Foreign-currency projection rows that disagreed with the journal. */
    FOREIGN_DRIFT_ROWS(ProofSweepRun::foreignDriftRows),

    /** Foreign-currency projection rows that did not continue their series. */
    FOREIGN_OPENING_CHAIN_BREAKS(ProofSweepRun::foreignOpeningChainBreaks),

    /** Foreign-currency accounts whose tenant has never built its projection. */
    FOREIGN_PROJECTION_NOT_BUILT(ProofSweepRun::foreignProjectionNotBuilt),

    /** Tenants whose journal counter disagrees with their highest entry number (#450). */
    NUMBERING_COUNTER_UNSOUND(ProofSweepRun::numberingCounterUnsound),

    /** Tenants with a gap in their newest entry numbers (#450). */
    NUMBERING_GAP_ORGANISATIONS(ProofSweepRun::numberingGapOrganisations),

    /** Gaps found in the newest entry numbers (#450). */
    NUMBERING_GAPS(ProofSweepRun::numberingGaps),

    /** Tenants with a posting outside the window of the rule version it cites (#450). */
    POSTING_RULE_WINDOW_ORGANISATIONS(ProofSweepRun::postingRuleWindowOrganisations),

    /** Postings outside the window of the rule version they cite, or citing an unapproved one. */
    POSTING_RULE_WINDOW_VIOLATIONS(ProofSweepRun::postingRuleWindowViolations),

    /** Tenants with a journal whose realised-FX line disagrees with its restated lines (#489). */
    REALISED_FX_ORGANISATIONS(ProofSweepRun::realisedFxOrganisations),

    /** Journals whose realised-FX line disagrees with their restated lines (#489). */
    REALISED_FX_VIOLATIONS(ProofSweepRun::realisedFxViolations),

    /** Newest closed fiscal years the zero-balance proof read, one per tenant at most (#370). */
    YEAR_CLOSE_YEARS(ProofSweepRun::yearCloseYears),

    /** Tenants whose newest closed fiscal year still holds a profit-and-loss balance (#370). */
    YEAR_CLOSE_ORGANISATIONS(ProofSweepRun::yearCloseOrganisations),

    /** Branch-scope and account balances a closed fiscal year still holds (#370). */
    YEAR_CLOSE_VIOLATIONS(ProofSweepRun::yearCloseViolations),

    /** Tenants whose `INTER_BRANCH` account does not net to zero over a request (#519). */
    INTER_BRANCH_ORGANISATIONS(ProofSweepRun::interBranchOrganisations),

    /** Postings across branches whose `INTER_BRANCH` lines do not net to zero (#519). */
    INTER_BRANCH_VIOLATIONS(ProofSweepRun::interBranchViolations),

    /** Tenants with a record another module's own proof found to contradict the ledger (#573). */
    MODULE_LEDGER_ORGANISATIONS(ProofSweepRun::moduleLedgerOrganisations),

    /** The records behind [MODULE_LEDGER_ORGANISATIONS]. */
    MODULE_LEDGER_VIOLATIONS(ProofSweepRun::moduleLedgerViolations),

    /** Tenants the projection-freshness step measured: every tenant with a business date (#451). */
    PROJECTION_ORGANISATIONS(ProofSweepRun::projectionOrganisations),

    /** Tenants with a settled journal the build has not projected for over the lag bound. */
    PROJECTION_LAGGING_ORGANISATIONS(ProofSweepRun::projectionLaggingOrganisations),

    /** The largest projection lag, in days, over every measured tenant. */
    PROJECTION_MAX_LAG_DAYS(ProofSweepRun::projectionMaxLagDays),

    /** `1` when the projection-freshness read threw. */
    PROJECTION_FRESHNESS_FAILED(ProofSweepRun::projectionFreshnessFailed),

    /** Tagged suspense and clearing accounts of tenants with an approved threshold, measured. */
    BALANCE_WATCH_ACCOUNTS(ProofSweepRun::balanceWatchAccounts),

    /** Suspense accounts holding more than their tenant's approved threshold (#449). */
    SUSPENSE_OVER_THRESHOLD(ProofSweepRun::suspenseOverThreshold),

    /** Clearing accounts holding more than their tenant's approved threshold (#449). */
    CLEARING_OVER_THRESHOLD(ProofSweepRun::clearingOverThreshold),

    /** Tagged accounts whose balance could not be read. */
    BALANCE_WATCH_FAILED(ProofSweepRun::balanceWatchFailed),

    /** Control accounts whose sub-ledger's positions disagree with its movements (#557). */
    SUBLEDGER_POSITIONS_UNSOUND(ProofSweepRun::subledgerPositionsUnsound),

    /** Sub-ledger positions that disagree with their own movements (#557). */
    SUBLEDGER_POSITION_VIOLATIONS(ProofSweepRun::subledgerPositionViolations),
    ;

    /** The count of [run] that this kind names. */
    fun countIn(run: ProofSweepRun): Int = select(run)
}

/**
 * The fiscal-period transitions whose duration and outcome are metered, as the `transition` tag
 * (ADR 0052, decision 14). This enum is the telemetry's own, distinct from the domain's
 * `FiscalPeriodTransition`, which has no approval: an approved close request runs the domain's
 * `CLOSE` but is metered as [APPROVE_CLOSE], and [CLOSE] is the direct close only.
 */
enum class FiscalPeriodTransition {
    /** A provisioned period opened for posting. */
    OPEN,

    /** A period closed directly, without a close request. */
    CLOSE,

    /** A pending close request approved, which closes its period. */
    APPROVE_CLOSE,

    /** A closed period reopened. */
    REOPEN,

    /** A closed period locked permanently. */
    LOCK,
}

/**
 * How one fiscal-period transition ended, as the `outcome` tag of the transition meters. A
 * transition refused by an accounting control (a permission, a reason, a readiness check, a state
 * the graph does not allow) is [REFUSED]; any other failure is [ERROR] (ADR 0052, decision 14).
 */
enum class PeriodTransitionOutcome {
    /** The transition committed its state change. */
    SUCCEEDED,

    /** The transition was refused by an accounting control. */
    REFUSED,

    /** The transition failed with something that is not an accounting refusal. */
    ERROR,
}

/**
 * What a daily-balance projection build did, as the `kind` tag of the build meters: [SETTLE_DAY]
 * is the business-date rollover's build of one day, [REBUILD] the operator's repair of one account
 * (ADR 0052, decision 14).
 */
enum class ProjectionBuildKind {
    /** The business-date rollover settled the projection for one business date. */
    SETTLE_DAY,

    /** An operator rebuilt the projection of one account from a date forward. */
    REBUILD,
}

/**
 * How one projection build ended, as the `outcome` tag of the build meters (ADR 0052, decision 14).
 * A build either committed its rows or rolled them back.
 *
 * [REFUSED] is produced only by [ProjectionBuildKind.REBUILD]: an operator's request refused by an
 * accounting control (such as a blank rebuild reason) before any row was touched, and it is not a
 * build failure. [ProjectionBuildKind.SETTLE_DAY] has no caller to blame, since a background job
 * drives it, so any exception it throws, including an accounting refusal such as a missing
 * functional currency, is [FAILED]. A `settle_day` build never records `refused`.
 */
enum class ProjectionBuildOutcome {
    /** The build committed, including a build with nothing to do. */
    SUCCEEDED,

    /** An operator's rebuild was refused by an accounting control before any row was touched. */
    REFUSED,

    /** The build failed and rolled back, including any exception a rollover settle throws. */
    FAILED,
}

/**
 * How one foreign leg's declared rate fared against the approved reference, as the `outcome` tag of
 * the rate-check counter (ADR 0054 decision 7). It mirrors [RateCheckOutcome] constant for
 * constant, and [of] is an exhaustive `when` without an `else`. There is no tag for a currency, a
 * rate or an account.
 */
enum class ExchangeRateCheckOutcome {
    /** The declared rate was inside the band. */
    WITHIN,

    /** The declared rate was outside the band, and the posting was refused. */
    OUTSIDE,

    /** No approved reference was in range, and the posting was refused. */
    MISSING,

    /** The tenant has no approved default tolerance, so nothing was checked. */
    NOT_ENFORCED,
    ;

    /** Maps the policy's outcome to its meter value; the mapping is total by construction. */
    companion object {
        /** The meter value that mirrors [outcome]. */
        fun of(outcome: RateCheckOutcome): ExchangeRateCheckOutcome =
            when (outcome) {
                RateCheckOutcome.WITHIN -> WITHIN
                RateCheckOutcome.OUTSIDE -> OUTSIDE
                RateCheckOutcome.MISSING -> MISSING
                RateCheckOutcome.NOT_ENFORCED -> NOT_ENFORCED
            }
    }
}

/**
 * What a period-end revaluation run did, as the `outcome` tag of the run counter (ADR 0055). There
 * is no tag for a currency, an account, a rate or an amount.
 */
enum class FxRevaluationOutcome {
    /** The run posted at least one adjusting journal. */
    ADJUSTED,

    /** Every position already stood at the closing rate, so the run posted nothing. */
    CURRENT,
}
