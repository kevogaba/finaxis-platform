package com.finaxis.platform.shares.application.buildup

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.AdmittedMember
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.shares.domain.ShareBuildup
import com.finaxis.platform.shares.domain.ShareBuildupArrears
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A member and what they are behind with. */
data class MemberBuildupArrears(
    val memberId: UUID,
    val memberNumber: String,
    val branchId: UUID,
    val admittedOn: LocalDate,
    val arrears: ShareBuildupArrears,
)

/**
 * Who is behind with their compulsory shares (ADR 0064 S8, S15). It is worked out as it is asked,
 * from the by-laws, the pack and the terms in force and from the balances, so a payment clears it
 * at once. A tenant that has not set the rule up has nobody behind: without a compulsory product
 * in force there is nothing to pay into, and a milestone that neither the pack nor the by-laws
 * state is not due.
 */
@Component
class ShareBuildupRules(
    private val bylaws: SocietyPolicy,
    private val regulations: RegulatoryPolicy,
    private val store: ShareBuildupStore,
) {
    /** The rule of [organisationId] on [date], or null when its members owe nothing. */
    fun on(
        organisationId: UUID,
        date: LocalDate,
    ): ShareBuildup? {
        val product = store.compulsoryMinimum(organisationId, date) ?: return null
        val inForce = stated { bylaws.forTenant(organisationId, date) }
        val pack = stated { regulations.forTenant(organisationId, date) }
        val minimum =
            maxOf(
                product.amount,
                stated { inForce?.minimumShareCapital?.amount } ?: product.amount,
            )
        if (minimum.signum() == 0) return null
        return ShareBuildup(
            minimum = minimum,
            currencyCode = product.currencyCode,
            initialPercent = stated { pack?.shares?.shareBuildupInitialPercent() },
            months = months(inForce, stated { pack?.bylaws?.shareBuildupMonths() }),
        )
    }

    /** Those of [members] who are behind [rule] on [today], in the same order. */
    fun behind(
        organisationId: UUID,
        members: List<AdmittedMember>,
        rule: ShareBuildup,
        today: LocalDate,
    ): List<MemberBuildupArrears> {
        if (members.isEmpty()) return emptyList()
        val paid = store.paidBy(organisationId, members.map { it.memberId }.toSet())
        return members.mapNotNull { member ->
            val shares = paid[member.memberId]
            rule
                .arrears(
                    member.admittedOn,
                    shares?.firstPaidOn,
                    shares?.paid ?: BigDecimal.ZERO,
                    today,
                )?.let {
                    MemberBuildupArrears(
                        member.memberId,
                        member.memberNumber,
                        member.homeBranchId,
                        member.admittedOn,
                        it,
                    )
                }
        }
    }

    /** The society's own months within the law's [most]; the law's when the by-laws state none. */
    private fun months(
        inForce: SocietyPolicySnapshot?,
        most: Long?,
    ): Long? = listOfNotNull(stated { inForce?.shareBuildupMonths?.toLong() }, most).minOrNull()

    /** What [read] answers, or null when the by-laws or the pack do not state it. */
    private fun <T> stated(read: () -> T?): T? =
        try {
            read()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    private companion object {
        val ABSENT =
            setOf(
                SocietyPolicyErrors.VERSION_MISSING,
                SocietyPolicyErrors.PARAMETER_MISSING,
                RegulatoryPolicyErrors.BINDING_MISSING,
                RegulatoryPolicyErrors.PARAMETER_MISSING,
            )
    }
}
