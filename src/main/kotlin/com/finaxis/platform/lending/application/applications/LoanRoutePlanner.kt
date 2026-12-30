package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyStore
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.lending.domain.routeOf
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The stages of one round and the version of the policy they come from. */
data class PlannedRoute(
    val approvalPolicyId: UUID,
    val stages: List<PlannedStage>,
)

/** Works out who has to look at an application (ADR 0069 N4). */
@Component
class LoanRoutePlanner(
    private val policies: LoanApprovalPolicyStore,
) {
    /**
     * The product's own stages in its order, then those of the policy version in force [on] that
     * day for a loan of [principal] with [flags].
     */
    fun plan(
        organisationId: UUID,
        terms: LoanTerms,
        on: LocalDate,
        principal: BigDecimal,
        flags: Set<LoanFlag>,
    ): PlannedRoute {
        val named = checkNotNull(policies.find(organisationId, terms.approvalPolicyId))
        val policy =
            policies.inForce(organisationId, named.terms.code, on) ?: conflict(
                LoanApplicationErrors.POLICY_NOT_IN_FORCE,
                "The approval policy of the product has no version in force.",
            )
        return PlannedRoute(
            policy.id,
            terms.appraisal.route.map { PlannedStage(RouteStageType.of(it), null, 1) } +
                policyStages(organisationId, policy.id, principal, flags),
        )
    }

    /** The stages of a policy version with the rows an application's route names. */
    fun policyStagesOf(
        organisationId: UUID,
        policyId: UUID,
    ): Map<PolicyStage, UUID> = policies.stageIds(organisationId, policyId)

    /** The stages of one policy version for a loan of [principal] with [flags]. */
    private fun policyStages(
        organisationId: UUID,
        policyId: UUID,
        principal: BigDecimal,
        flags: Set<LoanFlag>,
    ): List<PlannedStage> {
        val stored = policies.stageIds(organisationId, policyId)
        return routeOf(stored.keys.toList(), principal, flags).map {
            PlannedStage(RouteStageType.of(it.type), stored.getValue(it), it.quorum)
        }
    }
}
