package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.member.GUARANTOR_NOT_INDIVIDUAL
import com.finaxis.platform.member.GuarantorCheck
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.GuarantorEligibilityResult
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberStore
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [GuarantorEligibility] over the member's standing, their type and what products hold. */
@Component
class GuarantorEligibilityService(
    private val standings: MemberStandings,
    private val members: MemberStore,
    private val checks: List<GuarantorCheck>,
) : GuarantorEligibility {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    override fun check(
        organisationId: UUID,
        memberId: UUID,
    ): GuarantorEligibilityResult? = result(organisationId, standings.of(organisationId, memberId))

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockForAct(
        organisationId: UUID,
        memberId: UUID,
    ): GuarantorEligibilityResult? =
        result(organisationId, standings.lockForAct(organisationId, memberId))

    private fun result(
        organisationId: UUID,
        standing: MemberStanding?,
    ): GuarantorEligibilityResult? {
        if (standing == null) return null
        val id = standing.memberId
        val type = checkNotNull(members.findSummary(organisationId, id, null)).memberType
        val reasons =
            buildSet {
                standing.restrictions.forEach { add(it.name) }
                if (type != MemberType.INDIVIDUAL) add(GUARANTOR_NOT_INDIVIDUAL)
                checks.forEach { addAll(it.reasons(organisationId, id)) }
            }
        return GuarantorEligibilityResult(id, reasons)
    }
}
