package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.domain.BylawStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** [SocietyPolicy] over the by-law tables; no cache, so a decision is seen at once. */
@Component
class BylawSocietyPolicy(
    private val store: BylawPolicyStore,
    private val limits: BylawLegalLimits,
) : SocietyPolicy {
    // A consumer may catch a missing version; that must not spoil its own transaction.
    @Transactional(readOnly = true, noRollbackFor = [ConflictException::class])
    override fun forTenant(
        organisationId: UUID,
        date: LocalDate,
    ): SocietyPolicySnapshot {
        val version =
            store.inForce(organisationId, date)
                ?: missing("No by-laws are in force on the date.")
        val applied = limits.on(organisationId, date).appliedTo(version.parameters)
        return snapshot(version.copy(parameters = applied))
    }

    @Transactional(readOnly = true, noRollbackFor = [ConflictException::class])
    override fun version(
        organisationId: UUID,
        policyVersionId: UUID,
    ): SocietyPolicySnapshot {
        val version =
            store
                .find(organisationId, policyVersionId)
                ?.takeIf { it.status in DECIDED_AND_APPLIED }
                ?: missing("The by-law version is not one that applied.")
        return snapshot(version)
    }

    private fun snapshot(version: BylawPolicyVersion): SocietyPolicySnapshot {
        val values = version.parameters
        return SocietyPolicySnapshot(
            policyVersionId = version.id,
            versionNumber = version.versionNumber,
            entranceFeeValue =
                (values[BylawParameterKey.ENTRANCE_FEE] as Map<*, *>?)?.let {
                    SocietyMoney(
                        BigDecimal(it["amount"] as String),
                        it["currency"] as String,
                    )
                },
            exitNoticeDaysValue =
                (values[BylawParameterKey.EXIT_NOTICE_DAYS] as Number?)?.toInt(),
            dormancyMonthsValue =
                (values[BylawParameterKey.DORMANCY_MONTHS] as Number?)?.toInt(),
            allowedMemberTypesValue =
                (values[BylawParameterKey.ALLOWED_MEMBER_TYPES] as List<*>?)
                    ?.map { MemberType.valueOf(it as String) }
                    ?.toSet(),
        )
    }

    private fun missing(detail: String): Nothing =
        throw ConflictException(code = SocietyPolicyErrors.VERSION_MISSING, safeDetail = detail)

    private companion object {
        val DECIDED_AND_APPLIED = setOf(BylawStatus.APPROVED, BylawStatus.SUPERSEDED)
    }
}
