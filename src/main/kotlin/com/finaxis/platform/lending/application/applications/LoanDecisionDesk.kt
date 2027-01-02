package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.RouteStageType
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * Where a person may decide, for a list of what waits for them. It follows
 * [LoanDecisionAuthority], which still judges the decision itself; a person's own limit is looked
 * at there alone, because what a loan is approved for may be less than what was asked.
 */
@Component
class LoanDecisionDesk(
    private val guard: LendingPermissionGuard,
    private val interests: LoanInterests,
) {
    /** What [actor] may decide on [today], or null when no stage is theirs. */
    fun reachOf(
        actor: LendingActor,
        today: LocalDate,
    ): DecisionReach? {
        val held =
            RouteStageType.entries
                .map { it.permission }
                .distinct()
                .associateWith { visibility(actor, it) }
        val stages =
            RouteStageType.entries
                .mapNotNull { type -> held[type.permission]?.let { type to it.restriction } }
                .toMap()
        if (stages.isEmpty()) return null
        val closed = interests.membersOf(actor.actorId, actor.organisationId, today)
        return DecisionReach(
            actor.actorId,
            stages,
            closed,
            interests.creditsOf(actor.organisationId, closed),
        )
    }

    private fun visibility(
        actor: LendingActor,
        permission: String,
    ): LendingBranchVisibility? =
        try {
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        } catch (_: MissingPermissionException) {
            null
        }
}
