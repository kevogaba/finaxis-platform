package com.finaxis.platform.deposits.application.contribution

import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** What one run did, in counts. */
data class ContributionRun(
    val reminded: Int,
    val failedTenants: Int,
)

/**
 * The nightly reminder of members behind with their monthly deposits (#598, ADR 0068 N4), for
 * every tenant in operation that has a business date. It only sends messages: the listing and the
 * flag on a member's standing are worked out as they are read, so catching up clears both at once.
 * One tenant's failure is logged by class name and leaves the others.
 */
@Service
class ContributionDaily(
    private val directory: MemberTenantDirectory,
    private val tenants: DepositTenantLookup,
    private val reminders: ContributionReminders,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): ContributionRun {
        var reminded = 0
        var failed = 0
        directory.activeOrganisationIds().forEach { organisationId ->
            // Each batch commits by itself and is counted then, so a later failure loses none.
            runCatching { remind(organisationId) { reminded += it } }
                .onFailure {
                    failed++
                    logger.warn(
                        "deposits.contribution_daily_failed organisation={} failure={}",
                        organisationId,
                        it.javaClass.name,
                    )
                }
        }
        meters.counter(REMINDED_METRIC).increment(reminded.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info("deposits.contribution_daily reminders={} failed_tenants={}", reminded, failed)
        return ContributionRun(reminded, failed)
    }

    private fun remind(
        organisationId: UUID,
        committed: (Int) -> Unit,
    ) {
        val today = tenants.currentBusinessDate(organisationId) ?: return
        var after: UUID? = null
        do {
            val batch = reminders.remind(organisationId, today, after)
            committed(batch.requested)
            after = batch.next
        } while (after != null)
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Reminders asked for. */
        const val REMINDED_METRIC = "finaxis.deposits.contributions.reminders"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.deposits.contributions.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(ContributionDaily::class.java)
    }
}
