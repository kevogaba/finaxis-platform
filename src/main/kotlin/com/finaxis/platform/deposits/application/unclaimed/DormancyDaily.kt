package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.UnclaimedDestination
import com.finaxis.platform.member.MemberTenantDirectory
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.application.policy.statedOrNull
import com.finaxis.platform.regulatory.application.policy.unclaimedSavings
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.UUID

/** What one run did, in counts. */
data class DormancyRun(
    val dormant: Int,
    val cases: Int,
    val failedTenants: Int,
)

/**
 * The nightly look for savings accounts nobody uses (#599, ADR 0068 N10), for every tenant in
 * operation that has a business date. An account turns dormant after the months its product states,
 * never more than the regulatory pack allows; money is unclaimed only where the pack says after
 * how long, so a tenant whose pack states nothing never has a case. One tenant's failure is logged
 * by class name and leaves the others.
 */
@Service
class DormancyDaily(
    private val directory: MemberTenantDirectory,
    private val tenants: DepositTenantLookup,
    private val versions: DepositProductVersionStore,
    private val regulations: RegulatoryPolicy,
    private val sweep: DormancySweep,
    private val meters: MeterRegistry,
) {
    /** Runs once over every tenant. */
    fun run(): DormancyRun {
        var dormant = 0
        var cases = 0
        var failed = 0
        directory.activeOrganisationIds().forEach { organisationId ->
            // Each batch commits by itself and is counted then, so a later failure loses none.
            runCatching {
                val today = tenants.currentBusinessDate(organisationId) ?: return@runCatching
                val policy = policyOf(organisationId, today)
                markDormant(organisationId, today, policy) { dormant += it }
                policy?.let { openCases(organisationId, today, it) { found -> cases += found } }
            }.onFailure {
                failed++
                logger.warn(
                    "deposits.dormancy_daily_failed organisation={} failure={}",
                    organisationId,
                    it.javaClass.name,
                )
            }
        }
        meters.counter(DORMANT_METRIC).increment(dormant.toDouble())
        meters.counter(CASES_METRIC).increment(cases.toDouble())
        meters.counter(FAILED_METRIC).increment(failed.toDouble())
        logger.info(
            "deposits.dormancy_daily dormant={} cases={} failed_tenants={}",
            dormant,
            cases,
            failed,
        )
        return DormancyRun(dormant, cases, failed)
    }

    private fun policyOf(
        organisationId: UUID,
        today: LocalDate,
    ): PolicySnapshot? =
        try {
            regulations.forTenant(organisationId, today)
        } catch (refusal: ConflictException) {
            if (refusal.code != RegulatoryPolicyErrors.BINDING_MISSING) throw refusal
            null
        }

    private fun markDormant(
        organisationId: UUID,
        today: LocalDate,
        policy: PolicySnapshot?,
        committed: (Int) -> Unit,
    ) {
        val most = policy?.let { statedOrNull { it.deposits.savingsDormancyMonths() } }
        versions
            .allInForce(organisationId, today)
            .map { it.version }
            .filter { it.family == FamilyPolicy.unclaimed.family }
            .forEach { version ->
                val months =
                    listOfNotNull(version.terms.dormancyMonths?.toLong(), most).minOrNull()
                        ?: return@forEach
                val scan = UnusedScan(organisationId, today, months, version.depositProductId)
                inBatches(committed) { sweep.markDormant(scan, it) }
            }
    }

    private fun openCases(
        organisationId: UUID,
        today: LocalDate,
        policy: PolicySnapshot,
        committed: (Int) -> Unit,
    ) {
        val law = policy.deposits.unclaimedSavings() ?: return
        val rule =
            UnclaimedRule(
                packVersionId = policy.packVersionId,
                destination = UnclaimedDestination.valueOf(law.destination),
                noticeDays = law.noticeDays.toInt(),
                needsGeneralMeeting = law.needsGeneralMeeting,
            )
        val scan = UnusedScan(organisationId, today, law.afterMonths)
        inBatches(committed) { sweep.openCases(scan, rule, renewing = false, after = it) }
        val renewing = law.afterMonthsRenewingTerm ?: return
        inBatches(committed) {
            sweep.openCases(scan.copy(months = renewing), rule, renewing = true, after = it)
        }
    }

    private fun inBatches(
        committed: (Int) -> Unit,
        next: (UUID?) -> SweptBatch,
    ) {
        var after: UUID? = null
        do {
            val batch = next(after)
            committed(batch.accounts)
            after = batch.next
        } while (after != null)
    }

    /** The meters of the run; counts only, no tenant label. */
    companion object {
        /** Accounts that turned dormant. */
        const val DORMANT_METRIC = "finaxis.deposits.dormancy.accounts"

        /** Cases of unclaimed savings opened. */
        const val CASES_METRIC = "finaxis.deposits.dormancy.unclaimed_cases"

        /** Tenants whose run failed. */
        const val FAILED_METRIC = "finaxis.deposits.dormancy.failed_tenants"

        private val logger: Logger = LoggerFactory.getLogger(DormancyDaily::class.java)
    }
}
