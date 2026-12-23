package com.finaxis.platform.lifecycle.adapter.outbound.jobrunr

import com.finaxis.platform.accounting.AccountingDayRollover
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Serializable JobRunr request to settle accounting's derived balances for a business date the
 * tenant has just left behind.
 *
 * [businessDate] is the date being left, not the new one. Once the tenant's date has moved past it,
 * no journal can ever again be recorded against it, which is what makes the set of journals the
 * build enumerates closed rather than still filling.
 */
data class BuildDailyBalanceJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val businessDate: LocalDate = LocalDate.EPOCH,
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            BuildDailyBalanceJobRequestHandler::class.java
    }

/**
 * Runs the build by calling accounting's own port.
 *
 * **Lifecycle hosts this and accounting does the work.** `AccountingBoundaryRuleTests` forbids
 * `org.jobrunr` anywhere under `com.finaxis.platform.accounting..`, because no background job may
 * sit in the posting critical path, and confines `gl_account_daily_balance` to accounting's own
 * persistence adapters. See `docs/adr/0027-derived-balance-projection-and-its-build-trigger.md`.
 *
 * Deliberately thin, and it needs no step guard: `settleDay` is idempotent by construction - it
 * recomputes each affected series from a date forward rather than accumulating - so a JobRunr retry
 * re-does the work and reaches the same rows.
 */
@Component
class BuildDailyBalanceJobRequestHandler(
    private val dayRollover: AccountingDayRollover,
) : JobRequestHandler<BuildDailyBalanceJobRequest> {
    override fun run(jobRequest: BuildDailyBalanceJobRequest) {
        dayRollover.settleDay(jobRequest.organisationId, jobRequest.businessDate)
    }
}
