package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.MoneyPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Where the tolerance a reconciliation run applied came from, recorded on the run's evidence row
 * as `toleranceSource` (#362, RUL-11).
 */
enum class ToleranceSource {
    /** No tolerance: the two balances had to be equal. The default, and the only default. */
    EXACT,

    /** The deployment's `finaxis.accounting.reconciliation-tolerance`, which is never zero here. */
    CONFIGURED,
}

/** A tolerance and its source: what a run applies and what its evidence row says it applied. */
data class ReconciliationTolerance(
    val amount: BigDecimal,
    val source: ToleranceSource,
) {
    init {
        require(amount.signum() >= 0) { "a reconciliation tolerance cannot be negative" }
        require((source == ToleranceSource.EXACT) == (amount.signum() == 0)) {
            "the source is EXACT exactly when the tolerance is zero"
        }
    }
}

/**
 * The one place a reconciliation tolerance is decided (#362, SEC-01).
 *
 * **A tolerance is policy, never input.** It used to be a field of the run command, validated only
 * as non-negative, so any `reconciliation.run` holder (a `MEDIUM` permission, in the default maker
 * bundle) could record a `MATCHED` row for any difference by passing a big enough number. That row
 * then became the account's latest run and cleared the close-of-business warning, with no second
 * person involved: accepting a break is `reconciliation.resolve`'s job, at `CRITICAL`, by a
 * different actor. The command no longer carries a tolerance, so there is nothing to supply.
 *
 * What a run applies is the deployment's `finaxis.accounting.reconciliation-tolerance`, default
 * zero (exact equality), bounded by `AccountingProperties.MAXIMUM_RECONCILIATION_TOLERANCE`. It
 * changes only through reviewed deployment configuration, and a run that used it to accept a
 * non-zero difference is audited and counted by close-of-business readiness. A per-tenant,
 * approved and versioned tolerance (a maker-checker tenant setting) is the later replacement for
 * this single value; see `docs/architecture/accounting-module-boundary.md`.
 */
@Component
class ReconciliationTolerancePolicy(
    properties: AccountingProperties,
) {
    private val tolerance: ReconciliationTolerance =
        properties.reconciliationTolerance.let { configured ->
            ReconciliationTolerance(
                amount = configured.setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING),
                source =
                    if (configured.signum() == 0) {
                        ToleranceSource.EXACT
                    } else {
                        ToleranceSource.CONFIGURED
                    },
            )
        }

    /** The tolerance the next run applies. */
    fun current(): ReconciliationTolerance = tolerance
}
