package com.finaxis.platform.accounting.config

import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.persistence.requireLockTimeoutBound
import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigDecimal
import java.time.Duration

/**
 * Operational bounds for accounting paths that wait on a lock, and the one policy value a
 * reconciliation applies.
 *
 * Configurable rather than a constant because the right bound depends on how long a deployment's
 * posting transactions actually run, which is a property of its products and its load, not of this
 * code.
 *
 * [reconciliationTolerance] is the exception to "operational": it is a control. It is how far a
 * control account's general-ledger balance may differ from its sub-ledger's aggregate and still be
 * recorded as `MATCHED`, so it is set by a deployment, through its reviewed configuration, and is
 * never an input of a request (#362, SEC-01). It is bounded in code by
 * [MAXIMUM_RECONCILIATION_TOLERANCE], so a mistyped value cannot launder a real break.
 *
 * [reportExportMaxRows] bounds the trial-balance CSV export (ADR 0051): a trial balance with more
 * rows is refused whole with `accounting.report_export_too_large`, never truncated.
 *
 * [closeRequiresNoReconciliationBreak] is a control too (#363): when true, a fiscal period cannot
 * be closed while any control account's latest reconciliation run is a `BREAK`. Off by default,
 * because close-of-business readiness (ADR 0038) treats a break as a finding to resolve and not as
 * a condition on closing the books, and a deployment that wants the stricter rule says so.
 */
@ConfigurationProperties(prefix = "finaxis.accounting")
data class AccountingProperties(
    val fiscalPeriodCloseLockTimeout: Duration = DEFAULT_CLOSE_LOCK_TIMEOUT,
    val functionalCurrencyLockTimeout: Duration = DEFAULT_CURRENCY_LOCK_TIMEOUT,
    val dailyBalanceTrailingDays: Int = DEFAULT_DAILY_BALANCE_TRAILING_DAYS,
    val reconciliationTolerance: BigDecimal = BigDecimal.ZERO,
    val closeRequiresNoReconciliationBreak: Boolean = false,
    val reportExportMaxRows: Int = DEFAULT_REPORT_EXPORT_MAX_ROWS,
) {
    init {
        require(
            reconciliationTolerance.signum() >= 0 &&
                reconciliationTolerance <= MAXIMUM_RECONCILIATION_TOLERANCE,
        ) {
            "finaxis.accounting.reconciliation-tolerance must be between 0 and " +
                "$MAXIMUM_RECONCILIATION_TOLERANCE"
        }
        require(
            reconciliationTolerance.stripTrailingZeros().scale() <= MoneyPolicy.STORAGE_SCALE,
        ) {
            "finaxis.accounting.reconciliation-tolerance may have at most " +
                "${MoneyPolicy.STORAGE_SCALE} fractional digits"
        }
        require(dailyBalanceTrailingDays in 0..MAXIMUM_DAILY_BALANCE_TRAILING_DAYS) {
            "finaxis.accounting.daily-balance-trailing-days must be between 0 and " +
                "$MAXIMUM_DAILY_BALANCE_TRAILING_DAYS"
        }
        require(reportExportMaxRows in 1..MAXIMUM_REPORT_EXPORT_MAX_ROWS) {
            "finaxis.accounting.report-export-max-rows must be between 1 and " +
                "$MAXIMUM_REPORT_EXPORT_MAX_ROWS"
        }
        // Validated at startup so a misconfigured deployment fails before the first time something
        // waits on a lock, rather than discovering it has no bound at all. The rule and the reason
        // live in `requireLockTimeoutBound`.
        requireLockTimeoutBound(
            fiscalPeriodCloseLockTimeout,
            "finaxis.accounting.fiscal-period-close-lock-timeout",
        )
        requireLockTimeoutBound(
            functionalCurrencyLockTimeout,
            "finaxis.accounting.functional-currency-lock-timeout",
        )
    }

    /** The shipped default, overridden per deployment. */
    companion object {
        /**
         * Long enough for an ordinary posting transaction to finish and release its shared lock,
         * short enough that a close blocked behind a stuck one fails rather than hangs.
         */
        val DEFAULT_CLOSE_LOCK_TIMEOUT: Duration = Duration.ofSeconds(10)

        /**
         * The bound on a base-currency change's exclusive wait.
         *
         * This one is not merely about the waiter. PostgreSQL makes a lock request wait when it
         * conflicts with the *pending* queue as well as with what is granted, so while this
         * exclusive request is queued behind an in-flight posting, every **new** posting for the
         * tenant queues behind it in turn. An unbounded wait here is therefore an unbounded stall
         * of the tenant's whole posting path, not just of the administrator.
         */
        val DEFAULT_CURRENCY_LOCK_TIMEOUT: Duration = Duration.ofSeconds(10)

        /**
         * How many business dates before the one being settled the daily-balance build re-scans.
         *
         * One is enough, and the reason is which postings can straddle a business-date advance.
         * `advance` takes the `business_date` row exclusively and a current-dated posting holds it
         * shared, so no current-dated posting can commit after the advance carrying the old date. A
         * **backdated** posting takes no lock on that row at all - deliberately, so that
         * close-of-business
         * cannot deadlock corrections - so one that read business date `B` before the advance may
         * commit after the build for `B` has run. Re-scanning `B - 1` on the next build catches it.
         *
         * Raising it costs only the series that actually moved in the extra days, because the
         * recompute is idempotent; lowering it to zero removes the safety net and is why zero is
         * permitted but not the default.
         */
        const val DEFAULT_DAILY_BALANCE_TRAILING_DAYS: Int = 1

        /**
         * A ceiling, so a misconfiguration cannot turn every rollover into a re-scan of a year.
         *
         * The window exists to cover a commit straddling one advance, which is bounded by a
         * transaction's own lifetime, so anything beyond a working week is a repair rather than a
         * routine build - and a repair has its own entry point that names its date range.
         */
        const val MAXIMUM_DAILY_BALANCE_TRAILING_DAYS: Int = 7

        /** The most rows one trial-balance export may hold unless a deployment says otherwise. */
        const val DEFAULT_REPORT_EXPORT_MAX_ROWS: Int = 10_000

        /** A ceiling: the export is built in memory, so no setting may make it unbounded. */
        const val MAXIMUM_REPORT_EXPORT_MAX_ROWS: Int = 100_000

        /**
         * The most days a projection proof may span: a financial year and a day, the bound every
         * other accounting window uses.
         *
         * The drift proof aggregates the journal over its range for one account, and
         * `reconciliation.view` is a read permission, so without a bound a viewer could ask for an
         * account's whole history in one statement (BAL-06).
         */
        const val MAXIMUM_PROOF_WINDOW_DAYS: Int = 366

        /**
         * The most a reconciliation may ever forgive, in functional-currency units: one.
         *
         * A hard ceiling in code and not a setting, so that no configuration - a mistyped
         * environment variable included - can turn a material break into `MATCHED`. It is sized for
         * what a tolerance is for, a rounding or timing difference of a unit or less, and is
         * deliberately not a per-tenant number: a per-tenant tolerance is a maker-checker tenant
         * setting that is not built yet (#362 follow-up), and until it is the only tolerance is
         * this deployment-wide one, default zero (exact equality). A run then applies it in its own
         * currency, truncated to the minor unit and capped at 100 minor units
         * (`ReconciliationTolerancePolicy`, #392), so this ceiling binds a two-decimal or
         * zero-decimal currency and the minor-unit cap a three-decimal one.
         */
        val MAXIMUM_RECONCILIATION_TOLERANCE: BigDecimal = BigDecimal.ONE
    }
}
