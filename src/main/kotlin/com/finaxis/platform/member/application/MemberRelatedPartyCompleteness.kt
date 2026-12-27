package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.PartyShare
import com.finaxis.platform.member.domain.RelatedPartyViolation
import com.finaxis.platform.member.domain.submissionViolations
import org.springframework.stereotype.Component

/**
 * What submission asks of a member's related parties (ADR 0062 W2): an individual names a next of
 * kin, and nominees, when any, total exactly 100.00. Submission and the readiness read ask the
 * same function, so they cannot disagree.
 */
@Component
class MemberRelatedPartyCompleteness(
    private val parties: MemberRelatedPartyStore,
) {
    /** Every rule the related parties of [member] break. */
    fun problems(member: MemberRecord): List<ApplicationProblem> =
        relatedPartyProblems(
            member.memberType,
            parties.currentShares(member.organisationId, member.id),
        )
}

/** Every rule [shares] would break as the related parties of a member of [memberType]. */
internal fun relatedPartyProblems(
    memberType: MemberType,
    shares: List<PartyShare>,
): List<ApplicationProblem> =
    submissionViolations(memberType, shares).map {
        ApplicationProblem(
            when (it) {
                RelatedPartyViolation.NEXT_OF_KIN_REQUIRED -> ApplicationRequirement.NEXT_OF_KIN
                else -> ApplicationRequirement.ALLOCATION_COMPLETE
            },
        )
    }
