package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.member.MemberTenantDirectory
import com.finaxis.platform.payments.PaymentTenantLookup
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What one run did, in counts. */
data class ReconciliationDailyRun(
    val escalated: Int,
    val failures: Int,
)

/** The part of the run that is one transaction for each tenant. */
@Service
class ReconciliationReview(
    private val tenants: PaymentTenantLookup,
    private val exceptions: ReconciliationStore,
    private val comparison: StatementComparison,
    private val keeping: ReconciliationKeeping,
) {
    /** The statements of the tenant that still have lines to match. */
    @Transactional(readOnly = true)
    fun unmatched(organisationId: UUID): List<UUID> = comparison.unmatchedImports(organisationId)

    /**
     * Settles what was overtaken, opens what no statement shows, and marks what is past its last
     * day on the tenant's business date; returns how many it marked.
     */
    @Transactional
    fun review(organisationId: UUID): Int {
        val today = tenants.currentBusinessDate(organisationId) ?: return 0
        keeping.review(organisationId, today)
        return exceptions.escalate(organisationId, today)
    }
}

/**
 * The nightly look at every tenant's statements and exceptions (#579, ADR 0067 M13): lines that
 * waited are matched again, transfers that did not arrive become exceptions, and those that waited
 * too long are brought to management. One failure is logged by class name and leaves the rest.
 */
@Service
class ReconciliationDaily(
    private val directory: MemberTenantDirectory,
    private val matching: StatementMatching,
    private val review: ReconciliationReview,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): ReconciliationDailyRun {
        var failures = 0

        fun <T> guarded(
            organisationId: UUID,
            step: () -> T,
        ): T? =
            runCatching(step)
                .onFailure {
                    failures++
                    logger.warn(
                        "payments.reconciliation_daily_failed organisation={} failure={}",
                        organisationId,
                        it.javaClass.name,
                    )
                }.getOrNull()

        val escalated =
            directory.activeOrganisationIds().sumOf { organisationId ->
                guarded(organisationId) { review.unmatched(organisationId) }
                    .orEmpty()
                    .forEach { importId ->
                        guarded(organisationId) {
                            TenantDataScope.within(organisationId) {
                                matching.run(organisationId, importId)
                            }
                        }
                    }
                guarded(organisationId) { review.review(organisationId) } ?: 0
            }
        meters.counter(ESCALATED_METRIC).increment(escalated.toDouble())
        meters.counter(FAILED_METRIC).increment(failures.toDouble())
        logger.info("payments.reconciliation_daily escalated={} failures={}", escalated, failures)
        return ReconciliationDailyRun(escalated, failures)
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Exceptions brought to management. */
        const val ESCALATED_METRIC = "finaxis.payments.reconciliation.escalated"

        /** Statements and tenants whose step failed. */
        const val FAILED_METRIC = "finaxis.payments.reconciliation.failures"

        private val logger: Logger = LoggerFactory.getLogger(ReconciliationDaily::class.java)
    }
}
