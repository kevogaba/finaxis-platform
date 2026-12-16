package com.finaxis.platform.accounting.application.revaluation

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component

/**
 * The close readiness check `fx_revaluation_current` (ADR 0055 decision 7), asked by
 * [com.finaxis.platform.accounting.application.FiscalPeriodCloseReadinessPolicy] **under the
 * period's exclusive lock**.
 *
 * It recomputes decision 1 for every monetary foreign account and branch against the snapshot the
 * close reads under that lock, and requires every adjustment to be zero and an approved `CLOSING`
 * rate to exist for every currency with a position. A posting dated into the period after a run
 * moves a balance, makes an adjustment non-zero and blocks the close until a run is repeated; the
 * repeat posts only the new difference. It is not applicable, and passes, for a tenant with no
 * monetary foreign position at the period end.
 */
fun interface FxRevaluationCloseCheck {
    /** Refuses the close unless [period] is revalued; returns how many accounts it confirmed. */
    fun requireCurrent(period: FiscalPeriodSnapshot): Int
}

/** The check, answered from [FxRevaluationPlanner], the computation the run itself uses. */
@Component
class PlannedFxRevaluationCloseCheck(
    private val planner: FxRevaluationPlanner,
    private val tenants: AccountingTenantLookup,
) : FxRevaluationCloseCheck {
    override fun requireCurrent(period: FiscalPeriodSnapshot): Int {
        val organisationId = period.key.organisationId
        val functionalCurrency = tenants.functionalCurrencyOf(organisationId) ?: return 0
        val plan = planner.plan(organisationId, period.endDate, functionalCurrency)
        if (plan.notApplicable) {
            return 0
        }
        if (plan.missingRateCurrencies.isNotEmpty()) {
            throw ConflictException(
                code = PostingErrorCodes.FX_REVALUATION_CLOSING_RATE_MISSING,
                safeDetail =
                    "No approved CLOSING rate dated ${period.endDate} exists for " +
                        "${plan.missingRateCurrencies.joinToString(", ")}; approve one before " +
                        "closing this fiscal period.",
            )
        }
        val stale = plan.adjustments.size
        if (stale > 0) {
            throw ConflictException(
                code = PostingErrorCodes.FX_REVALUATION_NOT_CURRENT,
                safeDetail =
                    "$stale monetary foreign position(s) are not carried at the closing rate " +
                        "of ${period.endDate}; run the revaluation, or repeat it after a " +
                        "posting dated into this period, before closing.",
            )
        }
        return plan.accountCount
    }
}
