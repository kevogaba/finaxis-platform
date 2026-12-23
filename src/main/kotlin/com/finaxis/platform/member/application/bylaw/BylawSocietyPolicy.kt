package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.policy.SocietyPolicyValues
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** [SocietyPolicy] over the by-law tables; no cache, so a decision is seen at once. */
@Component
class BylawSocietyPolicy(
    private val store: BylawPolicyStore,
) : SocietyPolicy {
    @Transactional(readOnly = true)
    override fun forTenant(
        organisationId: UUID,
        date: LocalDate,
    ): SocietyPolicySnapshot {
        val version =
            store.inForce(organisationId, date)
                ?: throw ConflictException(
                    code = SocietyPolicyErrors.VERSION_MISSING,
                    safeDetail = "No by-laws are in force on the date.",
                )
        val stated = version.parameters
        return SocietyPolicySnapshot(
            policyVersionId = version.id,
            versionNumber = version.versionNumber,
            values =
                SocietyPolicyValues(
                    entranceFee = money(stated[BylawParameterKey.ENTRANCE_FEE]),
                    exitNoticeDays =
                        (stated[BylawParameterKey.EXIT_NOTICE_DAYS] as Number?)?.toInt(),
                    dormancyMonths =
                        (stated[BylawParameterKey.DORMANCY_MONTHS] as Number?)?.toInt(),
                    allowedMemberTypes =
                        (stated[BylawParameterKey.ALLOWED_MEMBER_TYPES] as List<*>?)
                            ?.map { MemberType.valueOf(it as String) }
                            ?.toSet(),
                    minimumShareCapital = money(stated[BylawParameterKey.MINIMUM_SHARE_CAPITAL]),
                ),
        )
    }

    private fun money(value: Any?): SocietyMoney? =
        (value as Map<*, *>?)?.let {
            SocietyMoney(BigDecimal(it["amount"] as String), it["currency"] as String)
        }
}
