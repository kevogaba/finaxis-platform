package com.finaxis.platform.shares.application.buildup

import com.finaxis.platform.member.MemberTenantDirectory
import com.finaxis.platform.shares.ShareTenantLookup
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** What one run did, in counts. */
data class ShareBuildupRun(
    val reminded: Int,
    val failedTenants: Int,
)

/**
 * The nightly reminder of members behind with their shares (#560, ADR 0064 S8), for every tenant
 * in operation that has a business date. It only sends messages: the listing and the flag on a
 * member's standing are worked out as they are read and need no run. One tenant's failure is logged
 * by class name and leaves the others.
 */
@Service
class ShareBuildupDaily(
    private val directory: MemberTenantDirectory,
    private val tenants: ShareTenantLookup,
    private val reminders: ShareBuildupReminders,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): ShareBuildupRun {
        var reminded = 0
        var failed = 0
        directory.activeOrganisationIds().forEach { organisationId ->
            // Each batch commits by itself and is counted then, so a later failure loses none.
            runCatching { remind(organisationId) { reminded += it } }
                .onFailure {
                    failed++
                    logger.warn(
                        "shares.buildup_daily_failed organisation={} failure={}",
                        organisationId,
                        it.javaClass.name,
                    )
                }
        }
        meters.counter(REMINDED_METRIC).increment(reminded.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info("shares.buildup_daily reminders={} failed_tenants={}", reminded, failed)
        return ShareBuildupRun(reminded, failed)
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
        const val REMINDED_METRIC = "finaxis.shares.buildup.reminders"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.shares.buildup.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(ShareBuildupDaily::class.java)
    }
}
