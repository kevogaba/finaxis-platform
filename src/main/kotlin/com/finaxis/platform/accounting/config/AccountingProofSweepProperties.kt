package com.finaxis.platform.accounting.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * The scheduled proof sweep: whether it runs, how far back it proves, and how much one run takes
 * on (#362). The schedule itself is `finaxis.accounting.proof-sweep.schedule`, read by the
 * recurring job's annotation.
 *
 * On by default, unlike the retention job and the scheduled advance: it deletes nothing and moves
 * no date, it records evidence and audits, and a detective control that is off until somebody
 * remembers to switch it on is the gap this exists to close (RUL-12).
 */
@ConfigurationProperties(prefix = "finaxis.accounting.proof-sweep")
data class AccountingProofSweepProperties(
    /** `false` switches the sweep off: a run reads nothing and records nothing. */
    val enabled: Boolean = true,
    /**
     * The days, ending on the tenant's business date, the drift proof and the opening-chain proof
     * cover, so one run's work is bounded however long the tenant has been posting. A backdated
     * posting reaches as far back as the oldest open period, so the window is a re-scan of the
     * recent past, not of history.
     */
    val windowDays: Int = DEFAULT_WINDOW_DAYS,
    /**
     * The most control accounts one run proves. When more exist, each UTC day's run takes the next
     * window of this many, in creation (`id`) order, so every account is reached within
     * `ceil(total / limit)` days and none is starved by the ones ahead of it.
     */
    val maxControlAccountsPerRun: Int = DEFAULT_MAX_CONTROL_ACCOUNTS,
    /**
     * The most tenants whose journals one run proves against their lines (#361). When more have a
     * fiscal calendar, each UTC day's run takes the next window of this many, in `organisation_id`
     * order, as the control accounts rotate.
     */
    val maxOrganisationsPerRun: Int = DEFAULT_MAX_ORGANISATIONS,
    /**
     * The most foreign-currency accounts (not control accounts: an account outside its tenant's
     * functional currency) whose projection one run proves (ADR 0053 decision 6). When more exist,
     * each UTC day's run takes the next window of this many, in creation (`id`) order, as the
     * control accounts rotate.
     */
    val maxForeignAccountsPerRun: Int = DEFAULT_MAX_FOREIGN_ACCOUNTS,
    /**
     * How many of a tenant's newest entry numbers the gap proof reads (#450): the window
     * `[highest - n + 1, highest]`, so a run's work is bounded however long the tenant has been
     * posting. Measured in `accounting-proof-sweep.md`.
     */
    val numberingWindowEntries: Int = DEFAULT_NUMBERING_WINDOW_ENTRIES,
    /**
     * How many days the earliest unprojected, already-settled journal may trail a tenant's current
     * business date before the tenant counts as behind (#451). `1` (the default) tolerates the day
     * a build is still running for and counts a tenant two or more days behind; `0` counts any
     * settled day not yet projected.
     */
    val projectionLagDays: Int = DEFAULT_PROJECTION_LAG_DAYS,
    /**
     * The most tagged suspense and clearing accounts (`gl_account.balance_watch`) whose balance
     * one run reads against the tenant's approved threshold (#449). When more exist, each UTC
     * day's run takes the next window of this many, in tenant and account order, as the control
     * accounts rotate. Each read is a checkpoint plus a bounded journal delta.
     */
    val maxWatchedAccountsPerRun: Int = DEFAULT_MAX_WATCHED_ACCOUNTS,
) {
    init {
        require(windowDays in 1..MAXIMUM_WINDOW_DAYS) {
            "finaxis.accounting.proof-sweep.window-days must be between 1 and $MAXIMUM_WINDOW_DAYS"
        }
        require(maxControlAccountsPerRun > 0) {
            "finaxis.accounting.proof-sweep.max-control-accounts-per-run must be positive."
        }
        require(maxOrganisationsPerRun > 0) {
            "finaxis.accounting.proof-sweep.max-organisations-per-run must be positive."
        }
        require(maxForeignAccountsPerRun > 0) {
            "finaxis.accounting.proof-sweep.max-foreign-accounts-per-run must be positive."
        }
        require(maxWatchedAccountsPerRun > 0) {
            "finaxis.accounting.proof-sweep.max-watched-accounts-per-run must be positive."
        }
        require(projectionLagDays in 0..MAXIMUM_WINDOW_DAYS) {
            "finaxis.accounting.proof-sweep.projection-lag-days must be between 0 and " +
                "$MAXIMUM_WINDOW_DAYS"
        }
        require(numberingWindowEntries in 1..MAXIMUM_NUMBERING_WINDOW_ENTRIES) {
            "finaxis.accounting.proof-sweep.numbering-window-entries must be between 1 and " +
                "$MAXIMUM_NUMBERING_WINDOW_ENTRIES"
        }
    }

    /** The shipped defaults and the ceiling. */
    companion object {
        /** A month: long enough to cover a period-end correction, short enough to stay cheap. */
        const val DEFAULT_WINDOW_DAYS: Int = 31

        /** The most any proof window may span, here and for an operator's own proof. */
        const val MAXIMUM_WINDOW_DAYS: Int = AccountingProperties.MAXIMUM_PROOF_WINDOW_DAYS

        /** A thousand control accounts: minutes of work at tens of milliseconds each. */
        const val DEFAULT_MAX_CONTROL_ACCOUNTS: Int = 1000

        /** A thousand tenants: one bounded, index-range proof each over `window-days`. */
        const val DEFAULT_MAX_ORGANISATIONS: Int = 1000

        /** A thousand foreign-currency accounts: the two projection proofs each, no evidence. */
        const val DEFAULT_MAX_FOREIGN_ACCOUNTS: Int = 1000

        /** A thousand tagged accounts: one bounded balance read each. */
        const val DEFAULT_MAX_WATCHED_ACCOUNTS: Int = 1000

        /** One day: a build that has not run yet for the day just left is not yet behind. */
        const val DEFAULT_PROJECTION_LAG_DAYS: Int = 1

        /** A hundred thousand numbers: about 5 ms to 50 ms per tenant, measured (#450). */
        const val DEFAULT_NUMBERING_WINDOW_ENTRIES: Int = 100_000

        /** A million numbers: about half a second a tenant, the most a window may span. */
        const val MAXIMUM_NUMBERING_WINDOW_ENTRIES: Int = 1_000_000
    }
}
