package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositClearing
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.account.WithdrawalStore
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.member.MemberMandate
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.WithdrawalNoticeRule
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What a withdrawal of an account would meet on [asOf]. It promises nothing: the withdrawal judges
 * everything again, with the account held.
 */
data class WithdrawalOutlook(
    val account: DepositAccount,
    val asOf: LocalDate,
    /** What stays in the account; null when the product has no terms in force. */
    val minimumBalance: BigDecimal?,
    /** The most that can be taken now, and zero while [refusals] name a reason. */
    val maximum: BigDecimal,
    /** What the product charges for each withdrawal, out of what is left, or null for nothing. */
    val charge: BigDecimal?,
    /** How many the product allows each month, or null for any number. */
    val monthlyLimit: Int?,
    /** How many of them stand in the month of [asOf]. */
    val madeThisMonth: Int,
    /** The by-laws' rule of a large one, or null when they have none. */
    val notice: WithdrawalNoticeRule?,
    /** Who signs for a joint, group or company member; null for an individual. */
    val mandate: MemberMandate?,
    /** The codes that any withdrawal would be refused with now. */
    val refusals: List<String>,
) {
    override fun toString(): String = "WithdrawalOutlook(account=${account.id}, asOf=$asOf)"
}

/** Tells what a withdrawal would meet, before one is made. Nothing is locked or stored. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
@Suppress("LongParameterList") // One collaborator for each thing a withdrawal depends on.
class WithdrawalOutlookService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val standings: MemberStandings,
    private val tenants: DepositTenantLookup,
    private val versions: DepositProductVersionStore,
    private val withdrawals: WithdrawalStore,
    private val clearing: DepositClearing,
    private val society: SocietyPolicy,
) {
    /** The outlook of [accountId], an account of [policy]'s family. */
    @GatedRead
    fun of(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
    ): WithdrawalOutlook {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(policy.accountView)
        }
        val scope = FamilyScope(actor.organisationId, policy.family)
        val account =
            reader.account(scope, accountId, visibility.restriction) ?: throw unseen(visibility)
        val today =
            tenants.currentBusinessDate(actor.organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        val version = versions.inForce(scope, account.depositProductId, today)
        val standing = standings.of(actor.organisationId, account.memberId)
        val made = withdrawals.countInMonthOf(account, today)
        val refusals =
            listOfNotNull(refusalOfMember(standing)) + refusalsOf(account, version, made, today)
        val minimum = version?.terms?.minimumBalance
        return WithdrawalOutlook(
            account = account,
            asOf = today,
            minimumBalance = minimum,
            maximum =
                if (refusals.isEmpty() && minimum != null) {
                    (account.available - minimum).max(BigDecimal.ZERO)
                } else {
                    BigDecimal.ZERO
                },
            charge = version?.terms?.charges?.withdrawal,
            monthlyLimit = version?.terms?.withdrawalLimitCount,
            madeThisMonth = made,
            notice = society.forTenant(actor.organisationId, today).withdrawalNotice,
            mandate = standing?.mandate,
            refusals = refusals,
        )
    }

    private fun refusalOfMember(standing: MemberStanding?): String? =
        DepositAccountErrors.MEMBER_RESTRICTED.takeUnless {
            standing != null &&
                LockedDepositor.mayTakeOut(standing.status, standing.restrictions)
        }

    /** What the account and its product refuse, whatever the amount. */
    private fun refusalsOf(
        account: DepositAccount,
        version: DepositProductVersion?,
        made: Int,
        today: LocalDate,
    ): List<String> =
        buildList {
            val policy = FamilyPolicy.of(account.family)
            val event = policy.withdrawalEvent
            if (event == null) add(DepositAccountErrors.WITHDRAWAL_NOT_ALLOWED)
            if (account.status != DepositAccountStatus.OPEN) {
                add(DepositAccountErrors.ACCOUNT_NOT_OPEN)
            }
            if (account.termRunning) add(DepositAccountErrors.TERM_RUNNING)
            if (version == null) {
                add(DepositAccountErrors.PRODUCT_NOT_IN_FORCE)
                return@buildList
            }
            if (!policy.paysOut(account.productType, version.terms, today)) {
                add(DepositAccountErrors.NOT_WITHDRAWABLE_NOW)
            }
            if (version.terms.withdrawalLimitCount?.let { made >= it } == true) {
                add(DepositAccountErrors.WITHDRAWAL_LIMIT_REACHED)
            }
            if (event != null && !clearing.givesToPayouts(version, event, today)) {
                add(DepositAccountErrors.NOT_CLEARED_BY_PAYOUTS)
            }
        }
}
