package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes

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

    /** The trial balance refused a period close. */
    PERIOD_CLOSE_TRIAL_BALANCE,

    /** A persisted journal fails its soundness proof. */
    PERSISTED_UNSOUND_JOURNAL,

    /** The daily-balance projection disagrees with the journal. */
    PROJECTION_DRIFT,
}
