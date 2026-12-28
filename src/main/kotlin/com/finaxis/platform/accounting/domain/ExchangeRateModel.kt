package com.finaxis.platform.accounting.domain

/**
 * Which series a reference exchange rate belongs to (#444, ADR 0054 decision 1). `V53`'s
 * `chk_exchange_rate_type` holds the same two.
 */
enum class ExchangeRateType {
    /** The rate the posting check reads for a declared rate (ADR 0054 decision 4). */
    DAILY,

    /** The period-end rate period-end revaluation reads (ADR 0055). */
    CLOSING,
}

/**
 * Where a reference exchange rate stands (#444, ADR 0054 decision 2). `PENDING` until a person
 * other than the proposer approves or rejects it, or the proposer withdraws it. An approved rate is
 * never edited: a correction for the same key moves it to `SUPERSEDED`. `V53`'s
 * `chk_exchange_rate_status` holds the same five.
 */
enum class ExchangeRateStatus {
    /** Awaiting a decision; at most one per key (`uq_exchange_rate_pending`). */
    PENDING,

    /** Approved by a second person; the one rate in force for its key. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Taken back by its proposer. */
    WITHDRAWN,

    /** Approved once, then replaced by an approved correction for the same key. */
    SUPERSEDED,

    /** Approved once, then taken out of force by someone other than its approver. */
    REVOKED,
}

/**
 * Where a tolerance proposal stands (#444, ADR 0054 decision 3): the rate lifecycle with `RETIRED`,
 * an approved band the tenant has stopped using, in the place of `SUPERSEDED`.
 */
enum class ExchangeRateToleranceStatus {
    /** Awaiting a decision; at most one per scope (the tenant default or one currency). */
    PENDING,

    /** Approved by a second person; the band in force for its scope. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Taken back by its proposer. */
    WITHDRAWN,

    /** An approved band retired, or replaced by an approved successor, by a second person. */
    RETIRED,
}
