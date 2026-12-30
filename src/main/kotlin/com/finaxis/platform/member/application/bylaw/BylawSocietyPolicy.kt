package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.DatedSocietyMoney
import com.finaxis.platform.member.application.policy.SocietyLoanRules
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.policy.SocietyPolicyValues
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

    @Transactional(readOnly = true)
    override fun minimumMonthlyDeposits(
        organisationId: UUID,
        until: LocalDate,
    ): List<DatedSocietyMoney> =
        store.appliedUntil(organisationId, until).map {
            DatedSocietyMoney(
                from = it.effectiveFrom,
                money = money(it.parameters[BylawParameterKey.MINIMUM_MONTHLY_DEPOSIT]),
            )
        }

    private fun snapshot(version: BylawPolicyVersion): SocietyPolicySnapshot {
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
                    dividendBasis = stated[BylawParameterKey.DIVIDEND_BASIS] as String?,
                    dividendEligibility = stated[BylawParameterKey.DIVIDEND_ELIGIBILITY] as String?,
                    shareBuildupMonths =
                        (stated[BylawParameterKey.SHARE_BUILDUP_MONTHS] as Number?)?.toInt(),
                    dividendDeductsShareArrears =
                        stated[BylawParameterKey.DIVIDEND_DEDUCTS_SHARE_ARREARS] == true,
                    dividendDefaultPayoutRoute =
                        stated[BylawParameterKey.DIVIDEND_DEFAULT_PAYOUT_ROUTE] as String?,
                    paymentAllocationPriority =
                        (stated[BylawParameterKey.PAYMENT_ALLOCATION_PRIORITY] as List<*>?)
                            ?.map { ObligationType.valueOf(it as String) },
                    excessMoneyRoute = stated[BylawParameterKey.EXCESS_MONEY_ROUTE] as String?,
                    chequeBounceFee = money(stated[BylawParameterKey.CHEQUE_BOUNCE_FEE]),
                    depositInterestSource =
                        stated[BylawParameterKey.DEPOSIT_INTEREST_SOURCE] as String?,
                    depositInterestBasis =
                        stated[BylawParameterKey.DEPOSIT_INTEREST_BASIS] as String?,
                    depositInterestDefaultRoute =
                        stated[BylawParameterKey.DEPOSIT_INTEREST_DEFAULT_ROUTE] as String?,
                    withdrawalNoticeAbove =
                        money(stated[BylawParameterKey.WITHDRAWAL_NOTICE_ABOVE]),
                    withdrawalNoticeDays =
                        (stated[BylawParameterKey.WITHDRAWAL_NOTICE_DAYS] as Number?)?.toInt(),
                    loanRules = loanRules(stated),
                ),
        )
    }

    private fun loanRules(stated: Map<BylawParameterKey, Any>) =
        SocietyLoanRules(
            depositMultiple =
                (stated[BylawParameterKey.LOAN_DEPOSIT_MULTIPLE] as String?)?.toBigDecimal(),
            minimumNetPayPercent =
                (stated[BylawParameterKey.LOAN_MINIMUM_NET_PAY_PERCENT] as String?)
                    ?.toBigDecimal(),
            minimumMembershipMonths =
                (stated[BylawParameterKey.LOAN_MINIMUM_MEMBERSHIP_MONTHS] as Number?)?.toInt(),
            minimumShareCapital = money(stated[BylawParameterKey.LOAN_MINIMUM_SHARE_CAPITAL]),
        )

    private fun money(value: Any?): SocietyMoney? =
        (value as Map<*, *>?)?.let {
            SocietyMoney(BigDecimal(it["amount"] as String), it["currency"] as String)
        }

    private fun missing(detail: String): Nothing =
        throw ConflictException(code = SocietyPolicyErrors.VERSION_MISSING, safeDetail = detail)

    private companion object {
        val DECIDED_AND_APPLIED = setOf(BylawStatus.APPROVED, BylawStatus.SUPERSEDED)
    }
}
