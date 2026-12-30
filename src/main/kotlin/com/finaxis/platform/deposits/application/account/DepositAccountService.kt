package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountDetails
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An account to open for a member. */
data class OpenDepositAccountCommand(
    val memberId: UUID,
    val productId: UUID,
    val opening: AccountOpening,
    /** What the member agrees to pay each month from this month on, or null for the by-laws'. */
    val monthlyAmount: BigDecimal? = null,
) {
    override fun toString(): String = "OpenDepositAccountCommand(product=$productId)"
}

/**
 * Opens and changes deposit accounts (#588, ADR 0068 D4). None of it moves money or needs a second
 * person. Every act asks for the family's `maintain` code at the account's branch, and an account
 * of the other family is as unknown as another tenant's.
 */
@Service
@Suppress("LongParameterList") // The collaborators of four small acts; each is used directly.
class DepositAccountService(
    private val guard: DepositPermissionGuard,
    private val tenants: DepositTenantLookup,
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val opening: DepositAccountOpening,
    private val accounts: DepositAccountStore,
    private val society: SocietyPolicy,
    private val auditService: AuditService,
) {
    /** Opens an account in the member's home branch, once the product's terms are in force. */
    @Transactional
    fun open(
        actor: DepositActor,
        policy: FamilyPolicy,
        command: OpenDepositAccountCommand,
    ): DepositAccount {
        val visibility = visibility(actor, policy)
        val member =
            members.lockForOpening(actor.organisationId, command.memberId, visibility)
        val scope = FamilyScope(actor.organisationId, policy.family)
        val product =
            products.find(scope, command.productId)
                ?: invalid(
                    DepositAccountErrors.PRODUCT_UNKNOWN,
                    "The society has no such product.",
                )
        val today = member.businessDate
        val details = command.opening.details
        requireDetails(policy, product.type, details, product.currencyCode, today)
        command.monthlyAmount?.let { requireMonthly(it, product.currencyCode) }
        versions.inForce(scope, product.id, today) ?: conflict(
            DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
            "No approved terms of the product are in force.",
        )
        val account = opening.open(policy, member, product, command.opening, actor.actorId)
        command.monthlyAmount?.let { plan(actor, account, it, today.withDayOfMonth(1)) }
        return account
    }

    /** Replaces what is stated about a savings account: its name, child and target. */
    @Transactional
    fun changeDetails(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        details: DepositAccountDetails,
    ): DepositAccount {
        val account = lock(actor, policy, accountId)
        requireDetails(
            policy,
            account.productType,
            details,
            account.currencyCode,
            today(actor.organisationId),
        )
        accounts.changeDetails(account, details, actor.actorId)
        return changed(DepositAuditActions.ACCOUNT_CHANGE, actor, policy, account)
    }

    /** Records where the member wants the yearly interest; null goes back to the by-laws'. */
    @Transactional
    fun chooseInterestRoute(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        route: InterestRoute?,
    ): DepositAccount {
        val account = lock(actor, policy, accountId)
        accounts.chooseInterestRoute(account, route, actor.actorId)
        return changed(DepositAuditActions.ACCOUNT_INTEREST_ROUTE, actor, policy, account)
    }

    /**
     * Records what the member agreed to pay each month from [effectiveFrom] on, the first of this
     * month or a later one. Nothing is rewritten: the last one stated for a month counts (N4).
     */
    @Transactional
    fun agreeContribution(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        monthlyAmount: BigDecimal,
        effectiveFrom: LocalDate,
    ): ContributionPlan {
        val account = lock(actor, policy, accountId)
        requireMonthly(monthlyAmount, account.currencyCode)
        val thisMonth = today(actor.organisationId).withDayOfMonth(1)
        if (effectiveFrom.dayOfMonth != 1 ||
            effectiveFrom < thisMonth ||
            effectiveFrom > thisMonth.plusYears(1)
        ) {
            invalid(
                DepositAccountErrors.PLAN_START_INVALID,
                "A monthly amount starts on the first of this month or of one within a year.",
            )
        }
        return plan(actor, account, monthlyAmount, effectiveFrom)
    }

    private fun plan(
        actor: DepositActor,
        account: DepositAccount,
        monthlyAmount: BigDecimal,
        effectiveFrom: LocalDate,
    ): ContributionPlan {
        val applies = maxOf(effectiveFrom, today(actor.organisationId))
        val least =
            society
                .minimumMonthlyDeposits(actor.organisationId, applies)
                .lastOrNull()
                ?.money
                ?.amount
        if (least != null && monthlyAmount < least) {
            invalid(
                DepositAccountErrors.PLAN_BELOW_MINIMUM,
                "The monthly amount is below the least the by-laws ask.",
            )
        }
        val plan = accounts.addPlan(account, monthlyAmount, effectiveFrom, actor.actorId)
        auditService.record(DepositAuditCommands.plan(actor.actorId, account, plan))
        return plan
    }

    private fun lock(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
    ): DepositAccount {
        val visibility = visibility(actor, policy)
        val account =
            accounts
                .lock(FamilyScope(actor.organisationId, policy.family), accountId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        if (account.status == DepositAccountStatus.CLOSED) {
            conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
        }
        return account
    }

    private fun changed(
        action: String,
        actor: DepositActor,
        policy: FamilyPolicy,
        account: DepositAccount,
    ): DepositAccount {
        auditService.record(DepositAuditCommands.account(action, actor.actorId, account))
        val scope = FamilyScope(account.organisationId, policy.family)
        return checkNotNull(accounts.lock(scope, account.id))
    }

    private fun visibility(
        actor: DepositActor,
        policy: FamilyPolicy,
    ): DepositBranchVisibility =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            policy.accountMaintain,
        )

    private fun today(organisationId: UUID): LocalDate =
        tenants.currentBusinessDate(organisationId)
            ?: conflict(
                DepositProductErrors.BUSINESS_DATE_MISSING,
                "The organisation has no business date.",
            )

    private fun requireDetails(
        policy: FamilyPolicy,
        type: DepositProductType,
        details: DepositAccountDetails,
        currencyCode: String,
        today: LocalDate,
    ) {
        policy.problemWithDetails(type, details, currencyCode, today)?.let {
            invalid(DepositAccountErrors.DETAILS_INVALID, it)
        }
    }

    private fun requireMonthly(
        amount: BigDecimal,
        currencyCode: String,
    ) {
        if (!DepositAmounts.fits(amount, currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The monthly amount must not be negative and must fit the currency.",
            )
        }
    }
}
