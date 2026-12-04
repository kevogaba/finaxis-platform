package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.MoneyPolicy
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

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
 * non-zero difference is audited and counted by close-of-business readiness.
 *
 * **The tolerance is read in the run's currency** (#392, ADR 0046). One deployment value serves
 * tenants whose functional currencies have different minor units, so [current] applies it in two
 * steps, both of which can only make it stricter: it is truncated to the currency's minor unit (a
 * tolerance of `0.005` forgives nothing in a two-decimal currency, so it is applied as zero, and
 * named `EXACT`), and it is capped at [MAXIMUM_MINOR_UNITS] minor units, so the one-unit ceiling
 * that suits a two-decimal currency does not forgive a thousand minor units of a three-decimal one
 * (`0.100` is the most a `KWD` run forgives). The deployment ceiling of one whole unit still
 * applies on top, so a zero-decimal currency forgives at most one unit. A per-tenant, approved and
 * versioned tolerance (a maker-checker tenant setting) stays deferred; ADR 0046 says why.
 */
@Component
class ReconciliationTolerancePolicy(
    properties: AccountingProperties,
) {
    private val configured: BigDecimal = properties.reconciliationTolerance

    init {
        // Once per start (one bean): a non-zero tolerance lets a run record a difference as
        // MATCHED with no second person, so an operator should see that it is on (#392). The value
        // is configuration, not a secret, and is named so the log says what is being forgiven.
        if (configured.signum() != 0) {
            log.warn(
                "Reconciliation tolerance is {} (finaxis.accounting.reconciliation-tolerance): " +
                    "a control-account run records a difference up to it, read in the run's " +
                    "currency, as MATCHED. Set it to 0 for exact equality.",
                configured.toPlainString(),
            )
        }
    }

    /** The tolerance the next run in [currencyCode], the tenant's functional currency, applies. */
    fun current(currencyCode: String): ReconciliationTolerance {
        val minorDigits =
            MoneyPolicy.requireCurrency(currencyCode).defaultFractionDigits.coerceAtLeast(0)
        val cap = MAXIMUM_MINOR_UNITS.movePointLeft(minorDigits)
        val applied = configured.setScale(minorDigits, RoundingMode.DOWN).min(cap)
        return ReconciliationTolerance(
            amount = applied.setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING),
            source =
                if (applied.signum() == 0) ToleranceSource.EXACT else ToleranceSource.CONFIGURED,
        )
    }

    /** The minor-unit ceiling. */
    companion object {
        private val log: Logger = LoggerFactory.getLogger(ReconciliationTolerancePolicy::class.java)

        /**
         * The most minor units a run forgives in any currency: one whole unit of a two-decimal
         * currency, a tenth of one of a three-decimal currency.
         */
        val MAXIMUM_MINOR_UNITS: BigDecimal = BigDecimal(100)
    }
}
