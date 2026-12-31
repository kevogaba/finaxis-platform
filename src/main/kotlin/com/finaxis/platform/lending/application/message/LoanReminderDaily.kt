package com.finaxis.platform.lending.application.message

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** What one run did, in counts. */
data class LoanReminderRun(
    val reminded: Int,
    val failedTenants: Int,
)

/**
 * The nightly messages about instalments due soon and loans that are late (#617), for every tenant
 * in operation that has a business date. One tenant's failure is logged by class name and leaves
 * the others.
 */
@Service
class LoanReminderDaily(
    private val directory: MemberTenantDirectory,
    private val tenants: LendingTenantLookup,
    private val reminders: LoanReminders,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): LoanReminderRun {
        var reminded = 0
        var failed = 0
        directory.activeOrganisationIds().forEach { organisationId ->
            // Each batch commits by itself and is counted then, so a later failure loses none.
            runCatching { remind(organisationId) { reminded += it } }
                .onFailure {
                    failed++
                    logger.warn(
                        "lending.reminders_failed organisation={} failure={}",
                        organisationId,
                        it.javaClass.name,
                    )
                }
        }
        meters.counter(REMINDED_METRIC).increment(reminded.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info("lending.reminders reminders={} failed_tenants={}", reminded, failed)
        return LoanReminderRun(reminded, failed)
    }

    private fun remind(
        organisationId: UUID,
        committed: (Int) -> Unit,
    ) {
        val today = tenants.currentBusinessDate(organisationId) ?: return
        LoanReminderKind.entries.forEach { kind ->
            var after: UUID? = null
            do {
                val batch = reminders.remind(organisationId, kind, today, after)
                committed(batch.requested)
                after = batch.next
            } while (after != null)
        }
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Reminders asked for. */
        const val REMINDED_METRIC = "finaxis.lending.reminders"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.lending.reminders.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(LoanReminderDaily::class.java)
    }
}
