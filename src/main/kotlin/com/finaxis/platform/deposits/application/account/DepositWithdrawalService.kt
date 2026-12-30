package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** How a member is paid, and who signed for them. */
data class PayWithdrawalCommand(
    /** Null for the way the member prefers, which is cash until they have an account. */
    val channel: PayoutChannel?,
    /** The signatories of a joint, group or company member, by member id. */
    val signedBy: Set<UUID> = emptySet(),
)

/**
 * Pays members their savings (#595, ADR 0068 N8). A withdrawal and its payout are posted together.
 * One larger than the by-laws let pass at once is announced first; the notice holds no money and is
 * used once. The family says what may be withdrawn: nothing is of non-withdrawable deposits.
 *
 * Locks: the member and the business date, the notice, the account.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class DepositWithdrawalService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val members: DepositMembers,
    private val society: SocietyPolicy,
    private val withdrawals: WithdrawalStore,
    private val payments: WithdrawalPayments,
    private val auditService: AuditService,
) {
    /** Pays [amount] out of [accountId], an account of [policy]'s family, at once. */
    fun withdraw(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        amount: BigDecimal,
        command: PayWithdrawalCommand,
    ): SavingsWithdrawal {
        val account = account(actor, policy, accountId, visibility(actor))
        val member = lockMember(account)
        if (availableOn(account, amount, member.businessDate) != null) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_NOTICE_REQUIRED,
                "The by-laws ask for notice of a withdrawal this large.",
            )
        }
        // Named before the write: the movement, the payout and the ledger's key carry it.
        val id = uuidV7()
        val payment = pay(actor, account, member, id to amount, command)
        return withdrawals.record(account, id, amount, payment, actor.actorId)
    }

    /** Records that the member announced a withdrawal of [amount]. */
    fun giveNotice(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        amount: BigDecimal,
    ): SavingsWithdrawal {
        val account = account(actor, policy, accountId, visibility(actor))
        val member = lockMember(account)
        requireWithdrawable(policy)
        if (account.status == DepositAccountStatus.CLOSED) {
            conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
        }
        if (amount.signum() <= 0 || !DepositAmounts.fits(amount, account.currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
        val today = member.businessDate
        val availableOn =
            availableOn(account, amount, today)
                ?: conflict(
                    DepositAccountErrors.WITHDRAWAL_NOTICE_NOT_NEEDED,
                    "The by-laws ask for no notice of a withdrawal this small.",
                )
        val notice =
            withdrawals.announce(
                account,
                amount,
                WithdrawalNotice(today, availableOn),
                actor.actorId,
            )
        auditService.record(
            DepositAuditCommands.notice(
                DepositAuditActions.NOTICE_GIVE,
                actor.actorId,
                account,
                notice,
            ),
        )
        return notice
    }

    /** Pays the announced withdrawal [withdrawalId], whose day has come. */
    fun payNotice(
        actor: DepositActor,
        policy: FamilyPolicy,
        withdrawalId: UUID,
        command: PayWithdrawalCommand,
    ): SavingsWithdrawal {
        val (account, member, notice) = lockNotice(actor, policy, withdrawalId)
        if (member.businessDate < checkNotNull(notice.notice).availableOn) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_NOTICE_RUNNING,
                "The days of notice are not over.",
            )
        }
        val payment = pay(actor, account, member, notice.id to notice.amount, command)
        return withdrawals.markPosted(notice, payment, actor.actorId)
    }

    /** Takes the announced withdrawal [withdrawalId] back for the member. */
    fun cancelNotice(
        actor: DepositActor,
        policy: FamilyPolicy,
        withdrawalId: UUID,
    ): SavingsWithdrawal {
        val (account, _, notice) = lockNotice(actor, policy, withdrawalId)
        val cancelled = withdrawals.cancel(notice, actor.actorId)
        auditService.record(
            DepositAuditCommands.notice(
                DepositAuditActions.NOTICE_CANCEL,
                actor.actorId,
                account,
                cancelled,
            ),
        )
        return cancelled
    }

    private fun pay(
        actor: DepositActor,
        account: DepositAccount,
        member: LockedDepositor,
        withdrawal: Pair<UUID, BigDecimal>,
        command: PayWithdrawalCommand,
    ): WithdrawalPayment =
        payments.pay(
            WithdrawalOrder(
                withdrawalId = withdrawal.first,
                actorId = actor.actorId,
                account = account,
                member = member,
                amount = withdrawal.second,
                channel = command.channel,
                signedBy = command.signedBy,
            ),
        )

    /** The first day [amount] may be paid when it is announced on [today], or null for at once. */
    private fun availableOn(
        account: DepositAccount,
        amount: BigDecimal,
        today: LocalDate,
    ): LocalDate? =
        society
            .forTenant(account.organisationId, today)
            .withdrawalNotice
            ?.takeIf { amount > it.above.amount }
            ?.let { today.plusDays(it.days.toLong()) }

    private fun requireWithdrawable(policy: FamilyPolicy) {
        if (policy.withdrawalEvent == null) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_NOT_ALLOWED,
                "These deposits are not paid out before the member leaves.",
            )
        }
    }

    private fun lockNotice(
        actor: DepositActor,
        policy: FamilyPolicy,
        withdrawalId: UUID,
    ): Triple<DepositAccount, LockedDepositor, SavingsWithdrawal> {
        val visibility = visibility(actor)
        val scope = FamilyScope(actor.organisationId, policy.family)
        val seen = withdrawals.find(scope, withdrawalId) ?: throw unseen(visibility)
        val account = account(actor, policy, seen.depositAccountId, visibility)
        val member = lockMember(account)
        val notice = checkNotNull(withdrawals.find(scope, withdrawalId, forUpdate = true))
        if (notice.status != WithdrawalStatus.NOTICE) {
            conflict(
                DepositAccountErrors.WITHDRAWAL_NOT_WAITING,
                "The withdrawal is no notice that waits.",
            )
        }
        return Triple(account, member, notice)
    }

    private fun visibility(actor: DepositActor): DepositBranchVisibility =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.SAVINGS_WITHDRAW,
        )

    private fun account(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        visibility: DepositBranchVisibility,
    ): DepositAccount =
        reader.account(
            FamilyScope(actor.organisationId, policy.family),
            accountId,
            visibility.restriction,
        ) ?: throw unseen(visibility)

    private fun lockMember(account: DepositAccount): LockedDepositor =
        checkNotNull(members.lockAdmitted(account.organisationId, account.memberId)) {
            "An account belongs to an admitted member."
        }
}
