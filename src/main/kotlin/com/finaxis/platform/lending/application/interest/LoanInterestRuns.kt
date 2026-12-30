package com.finaxis.platform.lending.application.interest

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The loans of one product version in one branch, whose days are worked out together. */
data class LoanInterestScope(
    val organisationId: UUID,
    val productVersionId: UUID,
    val branchId: UUID,
    val currencyCode: String,
)

/** One day of a scope (`loan_accrual_run`); its amounts have six decimals. */
data class LoanInterestRun(
    val id: UUID,
    val scope: LoanInterestScope,
    val accruedOn: LocalDate,
    /** Whether its interest is still being worked out. */
    val running: Boolean,
    /** How far its batches are. */
    val lastLoanId: UUID?,
    val totalAccrued: BigDecimal,
    val carriedIn: BigDecimal,
) {
    override fun toString(): String = "LoanInterestRun(id=$id)"
}

/**
 * The persistence port of `loan_accrual_run` (`V144`), and of which loans a day still has to do.
 * Every write is of a run that its caller locked with [lock], so two jobs for one tenant take
 * turns.
 */
interface LoanInterestRunStore {
    /** The scopes with a loan that runs or with interest that no run has counted. */
    fun scopes(organisationId: UUID): List<LoanInterestScope>

    /** The first day of [scope] that has no finished run, or null when it has no loan. */
    fun nextDay(scope: LoanInterestScope): LocalDate?

    /** The run of [day], started when it does not exist yet. */
    fun start(
        scope: LoanInterestScope,
        day: LocalDate,
    ): LoanInterestRun

    /** The run [run] as it now stands, locked until the transaction ends. */
    fun lock(run: LoanInterestRun): LoanInterestRun

    /** The next [limit] loans of [run] by id that have days left up to the run's own. */
    fun nextToAccrue(
        run: LoanInterestRun,
        limit: Int,
    ): List<UUID>

    /** Adds a batch of [loans], whose last one is [lastLoanId], and its [total] to the run. */
    fun advance(
        run: LoanInterestRun,
        loans: Int,
        lastLoanId: UUID,
        total: BigDecimal,
    )

    /** Ends the run: [carriedOut] was not posted; [journalEntryId] is of what was, if anything. */
    fun finish(
        run: LoanInterestRun,
        carriedOut: BigDecimal,
        journalEntryId: UUID?,
    )
}

/** Which loans have charges or penalties that are not on them yet, always within one tenant. */
interface LoanChargeQueue {
    /** The oldest date up to [day] on which charges of [scope] fell due and are not charged. */
    fun nextChargeDate(
        scope: LoanInterestScope,
        day: LocalDate,
    ): LocalDate?

    /** The next [limit] loans of [scope] by id with charges of [dueOn] that are not charged. */
    fun nextToCharge(
        scope: LoanInterestScope,
        dueOn: LocalDate,
        limit: Int,
    ): List<UUID>

    /** The next [limit] late loans of [scope] by id not looked at for penalties until [day]. */
    fun nextToPenalise(
        scope: LoanInterestScope,
        day: LocalDate,
        limit: Int,
    ): List<UUID>
}
