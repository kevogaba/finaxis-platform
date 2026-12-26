package com.finaxis.platform.member.application.dormancy

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** How many members one page of the dormancy job takes. */
const val DORMANCY_BATCH = 500

/** What one run did, in counts. */
data class DormancyDailyRun(
    val marked: Int,
    val failedMembers: Int,
    val failedTenants: Int,
)

/**
 * The daily dormancy work (ADR 0062), for every tenant in operation that has a business date. Each
 * member is made dormant in a transaction of its own, so one failure loses no other. Failures are
 * logged by class name.
 */
@Service
class MemberDormancyDaily(
    private val tenants: MemberTenantDirectory,
    private val businessDates: MemberBusinessDateLookup,
    private val clock: MemberDormancyClock,
    private val marker: MemberDormancyMarker,
    private val store: MemberDormancyStore,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): DormancyDailyRun {
        var marked = 0
        var failedMembers = 0
        var failedTenants = 0
        tenants.activeOrganisationIds().forEach { organisationId ->
            runCatching {
                val today = businessDates.currentBusinessDate(organisationId)
                val rule = today?.let { clock.rule(organisationId, it) } ?: return@forEach
                var after: UUID? = null
                do {
                    val page = store.activeMembers(organisationId, after, DORMANCY_BATCH)
                    clock.due(rule, page).forEach { memberId ->
                        // The member row holds personal data, read under the tenant's data key.
                        runCatching {
                            TenantDataScope.within(organisationId) { marker.mark(rule, memberId) }
                        }.onSuccess { if (it) marked++ }
                            .onFailure {
                                failedMembers++
                                failed(organisationId, it)
                            }
                    }
                    after = page.lastOrNull()?.memberId
                } while (page.size == DORMANCY_BATCH)
            }.onFailure {
                failedTenants++
                failed(organisationId, it)
            }
        }
        meters.counter(MARKED_METRIC).increment(marked.toDouble())
        meters.counter(FAILED_MEMBERS_METRIC).increment(failedMembers.toDouble())
        meters.counter(FAILED_TENANTS_METRIC).increment(failedTenants.toDouble())
        logger.info(
            "member.dormancy_daily marked={} failed_members={} failed_tenants={}",
            marked,
            failedMembers,
            failedTenants,
        )
        return DormancyDailyRun(marked, failedMembers, failedTenants)
    }

    private fun failed(
        organisationId: UUID,
        failure: Throwable,
    ) {
        logger.warn(
            "member.dormancy_daily_failed organisation={} failure={}",
            organisationId,
            failure.javaClass.name,
        )
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Members made dormant. */
        const val MARKED_METRIC = "finaxis.member.dormancy.marked"

        /** Members whose marking failed. */
        const val FAILED_MEMBERS_METRIC = "finaxis.member.dormancy.failed_members"

        /** Tenants whose run failed. */
        const val FAILED_TENANTS_METRIC = "finaxis.member.dormancy.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(MemberDormancyDaily::class.java)
    }
}
