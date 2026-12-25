package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.EmploymentPlan
import com.finaxis.platform.member.application.IdentifierPlan
import com.finaxis.platform.member.application.MemberChangeRecorder
import com.finaxis.platform.member.application.MemberDetails
import com.finaxis.platform.member.application.MemberDraft
import com.finaxis.platform.member.application.MemberDraftRules
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.NewMemberIdentifier
import com.finaxis.platform.member.application.RelatedPartyPlan
import com.finaxis.platform.member.application.SignatoryPlan
import com.finaxis.platform.member.application.refusal
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What applying each stated section would write, checked before anything is written. */
data class ChangePlans(
    val identifiers: IdentifierPlan?,
    val relatedParties: RelatedPartyPlan?,
    val employments: EmploymentPlan?,
    val signatories: SignatoryPlan?,
)

/** The member once a change is written, and the identifier rows it added. */
data class AppliedChange(
    val member: MemberRecord,
    val identifiers: List<Pair<UUID, NewMemberIdentifier>>,
)

/**
 * Writes an approved change's sections onto the locked member, through the appliers a draft
 * uses, in one fixed order: main details, identifiers, related parties, employments,
 * signatories. It checks no permission; the caller holds the member and change row locks and
 * runs the completeness rules on the result.
 */
@Component
class MemberChangeApplier(
    private val members: MemberStore,
    private val rules: MemberDraftRules,
    private val planners: MemberSectionPlanners,
) {
    /** Checks each stated section against what [member] holds, writing nothing. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): ChangePlans =
        ChangePlans(
            identifiers =
                payload.identifiers?.let { section ->
                    planners.identifiers.plan(
                        member,
                        section.after.map {
                            MemberIdentifierInput(it.type, it.value, it.expiresOn)
                        },
                    )
                },
            relatedParties =
                payload.relatedParties?.let { planners.relatedParties.plan(member, it.after) },
            employments =
                payload.employments?.let { section ->
                    planners.employments.plan(
                        member,
                        section.after.map {
                            MemberEmploymentInput(
                                it.employerId,
                                it.payrollNumber,
                                it.fromDate,
                                it.toDate,
                            )
                        },
                    )
                },
            signatories =
                payload.signatories?.let { section ->
                    planners.signatories.plan(
                        member,
                        section.after.signatories.map {
                            MemberSignatoryInput(it.memberId, it.role)
                        },
                        SIGNATORY_PATH,
                    )
                },
        )

    /** Writes [plans] and the main details, recording each in [changeLog]. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        member: MemberRecord,
        payload: MemberChangePayload,
        plans: ChangePlans,
        actorId: UUID,
        changeLog: MemberChangeRecorder,
    ): AppliedChange {
        var current = mainDetails(member, payload, actorId, changeLog)
        val identifiers =
            plans.identifiers?.let { plan ->
                planners.identifiers.apply(current, plan, actorId).also {
                    changeLog.identifiersReplaced(actorId, current, plan.ended, it)
                }
            }
        plans.relatedParties?.let { plan ->
            val added = planners.relatedParties.apply(current, plan, actorId)
            changeLog.relatedPartiesReplaced(actorId, current, plan.ended, added)
        }
        plans.employments?.let { plan ->
            val added =
                planners.employments.apply(
                    current,
                    plan,
                    actorId,
                    MemberAuditActions.CHANGE_APPROVE,
                )
            changeLog.employmentsReplaced(actorId, current, plan.ended, added)
        }
        plans.signatories?.let { plan ->
            val rule =
                payload.signatories?.after?.mandateRule
                    ?: throw ApplicationProblem(ApplicationRequirement.MANDATE_RULE).refusal()
            val applied = planners.signatories.apply(current, rule, plan, actorId)
            changeLog.signatoriesReplaced(
                actorId,
                current,
                applied.member,
                plan.ended,
                applied.added,
            )
            current = applied.member
        }
        return AppliedChange(current, identifiers.orEmpty())
    }

    /** The home branch, identity, addresses and language, written as one. */
    private fun mainDetails(
        member: MemberRecord,
        payload: MemberChangePayload,
        actorId: UUID,
        changeLog: MemberChangeRecorder,
    ): MemberRecord {
        val details = detailsOf(member, payload) ?: return member
        if (details.homeBranchId != member.homeBranchId) {
            rules.requireActiveBranch(member.organisationId, details.homeBranchId)
        }
        val after = members.replace(member, details, actorId)
        changeLog.amended(actorId, member, after)
        return after
    }

    private fun detailsOf(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): MemberDetails? {
        val stated =
            listOf(
                payload.homeBranch,
                payload.identity,
                payload.addresses,
                payload.language,
            ).any { it != null }
        if (!stated) return null
        val identity = payload.identity?.after
        val entityName = member.displayName.takeIf { member.memberType != MemberType.INDIVIDUAL }
        return rules.detailsOf(
            member.organisationId,
            member.memberType,
            MemberDraft(
                homeBranchId = payload.homeBranch?.after ?: member.homeBranchId,
                preferredLanguage = payload.language?.after ?: member.preferredLanguage,
                person = if (identity != null) identity.person else member.person,
                addresses = payload.addresses?.after ?: member.addresses.map { it.address },
                name = if (identity != null) identity.name else entityName,
            ),
            heldLanguage = member.preferredLanguage,
        )
    }
}
