package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.member.MemberTenantDirectory
import com.finaxis.platform.payments.PaymentTenantLookup
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What one run did, in counts. */
data class SuspenseDailyRun(
    val escalated: Int,
    val failedTenants: Int,
)

/** Marks the overdue items of one tenant, in a transaction of its own. */
@Service
class SuspenseEscalation(
    private val tenants: PaymentTenantLookup,
    private val items: SuspenseItemStore,
) {
    /** Marks what is past its last day on the tenant's business date, and counts it. */
    @Transactional
    fun escalate(organisationId: UUID): Int =
        tenants.currentBusinessDate(organisationId)?.let { items.escalate(organisationId, it) }
            ?: 0
}

/**
 * The nightly escalation of unidentified money (#577, ADR 0067 M8), for every tenant in operation
 * that has a business date. The mark puts an item on the list management reads; it changes nothing
 * else, and the item stays open. One tenant's failure is logged by class name and leaves the
 * others.
 */
@Service
class SuspenseDaily(
    private val directory: MemberTenantDirectory,
    private val escalation: SuspenseEscalation,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): SuspenseDailyRun {
        var escalated = 0
        var failed = 0
        directory.activeOrganisationIds().forEach { organisationId ->
            runCatching { escalation.escalate(organisationId) }
                .onSuccess { escalated += it }
                .onFailure {
                    failed++
                    logger.warn(
                        "payments.suspense_daily_failed organisation={} failure={}",
                        organisationId,
                        it.javaClass.name,
                    )
                }
        }
        meters.counter(ESCALATED_METRIC).increment(escalated.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info("payments.suspense_daily escalated={} failed_tenants={}", escalated, failed)
        return SuspenseDailyRun(escalated, failed)
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Items marked. */
        const val ESCALATED_METRIC = "finaxis.payments.suspense.escalated"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.payments.suspense.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(SuspenseDaily::class.java)
    }
}
