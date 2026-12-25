package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberTenantDirectory
import com.finaxis.platform.member.domain.KycReminderStage
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.UUID

/** What one run did, in counts. */
data class KycDailyRun(
    val opened: Int,
    val reminded: Int,
    val failedTenants: Int,
)

/**
 * The daily KYC work (ADR 0062 W4), for every tenant in operation that has a business date: it
 * opens the reviews of members who have none, where the pack states an interval, and asks for the
 * reminders of reviews and of expiring identity numbers and documents. Nothing that standing says
 * depends on it having run. One tenant's failure is logged by class name and leaves the others.
 */
@Service
class KycReviewDaily(
    private val tenants: MemberTenantDirectory,
    private val businessDates: MemberBusinessDateLookup,
    private val schedule: KycReviewSchedule,
    private val reminders: KycReminders,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): KycDailyRun {
        var opened = 0
        var reminded = 0
        var failed = 0
        tenants.activeOrganisationIds().forEach { organisationId ->
            val date =
                attempt(organisationId) { businessDates.currentBusinessDate(organisationId) }
            val today = date.getOrNull()
            if (date.isFailure) failed++
            if (today == null) return@forEach
            // Apart, so that a tenant whose reviews cannot be opened is still reminded. Each
            // batch commits by itself and is counted then, so a later failure loses none.
            val open = attempt(organisationId) { openMissing(organisationId) { opened += it } }
            val remind =
                attempt(organisationId) { remind(organisationId, today) { reminded += it } }
            if (open.isFailure || remind.isFailure) failed++
        }
        meters.counter(OPENED_METRIC).increment(opened.toDouble())
        meters.counter(REMINDED_METRIC).increment(reminded.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info(
            "member.kyc_review_daily opened={} reminders={} failed_tenants={}",
            opened,
            reminded,
            failed,
        )
        return KycDailyRun(opened, reminded, failed)
    }

    private fun openMissing(
        organisationId: UUID,
        committed: (Int) -> Unit,
    ) {
        do {
            val batch = schedule.openMissing(organisationId, SystemActor.ID)
            committed(batch)
        } while (batch == KYC_OPEN_BATCH)
    }

    private fun remind(
        organisationId: UUID,
        today: LocalDate,
        committed: (Int) -> Unit,
    ) {
        KycReminderStage.entries.forEach { stage ->
            do {
                val batch = reminders.remindReviews(organisationId, stage, today)
                committed(batch)
            } while (batch == KYC_REMINDER_BATCH)
        }
        var after: UUID? = null
        do {
            val batch = reminders.remindEvidence(organisationId, today, after)
            committed(batch.requested)
            after = batch.next
        } while (after != null)
    }

    /** What [work] answered, or its failure, logged by class name. */
    private fun <T> attempt(
        organisationId: UUID,
        work: () -> T,
    ): Result<T> =
        runCatching(work)
            .onFailure {
                logger.warn(
                    "member.kyc_review_daily_failed organisation={} failure={}",
                    organisationId,
                    it.javaClass.name,
                )
            }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Reviews opened for members who had none. */
        const val OPENED_METRIC = "finaxis.member.kyc_review.opened"

        /** Reminders asked for. */
        const val REMINDED_METRIC = "finaxis.member.kyc_review.reminders"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.member.kyc_review.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(KycReviewDaily::class.java)
    }
}
