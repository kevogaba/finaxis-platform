package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.MemberPayoutAccountSwitch
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBeneficiaryRules
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Finds the members the acts of this package are about. */
@Component
class PayoutMembers(
    private val register: MemberRegisterLookup,
    private val standings: MemberStandings,
) {
    /** The member, whose home branch must be one that [visibility] covers. */
    fun require(
        organisationId: UUID,
        memberId: UUID,
        visibility: PaymentBranchVisibility,
    ): RegisteredMember =
        register
            .find(organisationId, memberId)
            ?.takeIf { visibility.covers(it.homeBranchId) }
            ?: throw unseen(visibility)

    /** Holds the member until the transaction ends and says where they stand. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun hold(
        organisationId: UUID,
        memberId: UUID,
    ): MemberStandingStatus =
        checkNotNull(standings.lockForAct(organisationId, memberId)) { "Unknown member." }.status
}

/**
 * Where a member is paid by bank or mobile money (#572, ADR 0067 M4): one person proposes and a
 * second approves, and until then the old account stays in use. Every act is authorised at the
 * member's home branch and holds the member first.
 */
@Service
@Transactional
class MemberPayoutAccountService(
    private val guard: PaymentPermissionGuard,
    private val members: PayoutMembers,
    private val accounts: MemberPayoutAccountStore,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: MemberPayoutAccountSwitch,
    private val auditService: AuditService,
) {
    /** Proposes an account, or another one to replace the account of that channel. */
    fun propose(
        actor: PaymentActor,
        account: NewMemberPayoutAccount,
    ): MemberPayoutAccount {
        val member =
            requireMember(actor, account.memberId, PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE)
        PayoutBeneficiaryRules.problem(account.channel, account.beneficiary)?.let {
            invalid(PaymentErrors.PAYOUT_ACCOUNT_INVALID, it)
        }
        if (members.hold(actor.organisationId, account.memberId) in OUTSIDE) {
            conflict(PaymentErrors.PAYOUT_ACCOUNT_MEMBER, "The member has left the society.")
        }
        val pending =
            try {
                accounts.insert(actor.organisationId, account, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PaymentErrors.PAYOUT_ACCOUNT_WAITING,
                    safeDetail = "A proposal for this channel already waits for a decision.",
                    cause = ex,
                )
            }
        audit(PaymentAuditActions.PAYOUT_ACCOUNT_PROPOSE, actor, member, pending)
        return pending
    }

    /** Approves a proposal, which replaces the member's account of the same channel. */
    fun approve(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
    ): MemberPayoutAccount {
        val act = PaymentAuditActions.PAYOUT_ACCOUNT_APPROVE
        val (member, pending) =
            lock(actor, memberId, accountId, PaymentPermissions.PAYOUT_ACCOUNT_APPROVE)
        pending.require(MemberPayoutAccountStatus.PENDING)
        if (pending.proposedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, member, pending)
        }
        val approved = accounts.approve(pending, actor.actorId)
        audit(act, actor, member, approved)
        return approved
    }

    /** Rejects a proposal with a reason; never its proposer, who withdraws. */
    fun reject(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
        reason: String?,
    ): MemberPayoutAccount {
        val act = PaymentAuditActions.PAYOUT_ACCOUNT_REJECT
        val (member, pending) =
            lock(actor, memberId, accountId, PaymentPermissions.PAYOUT_ACCOUNT_APPROVE)
        val stated = requirePaymentReason(reason)
        pending.require(MemberPayoutAccountStatus.PENDING)
        if (pending.proposedBy == actor.actorId) denySelfDecision(act, actor, member, pending)
        val rejected =
            accounts.close(pending, MemberPayoutAccountStatus.REJECTED, actor.actorId, stated)
        audit(act, actor, member, rejected)
        return rejected
    }

    /** Takes a proposal back for its proposer. */
    fun withdraw(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
    ): MemberPayoutAccount {
        val act = PaymentAuditActions.PAYOUT_ACCOUNT_WITHDRAW
        val (member, pending) =
            lock(actor, memberId, accountId, PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE)
        pending.require(MemberPayoutAccountStatus.PENDING)
        if (pending.proposedBy != actor.actorId) {
            deny(
                act,
                actor,
                member,
                pending,
                PaymentErrors.PAYOUT_ACCOUNT_NOT_PROPOSER to
                    "Only the person who proposed this account may withdraw it.",
            )
        }
        val withdrawn =
            accounts.close(pending, MemberPayoutAccountStatus.WITHDRAWN, actor.actorId, null)
        audit(act, actor, member, withdrawn)
        return withdrawn
    }

    /** Ends the use of an approved account. What a batch already copied from it stays. */
    fun end(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
    ): MemberPayoutAccount {
        val (member, approved) =
            lock(actor, memberId, accountId, PaymentPermissions.PAYOUT_ACCOUNT_APPROVE)
        approved.require(MemberPayoutAccountStatus.APPROVED)
        val ended = accounts.end(approved, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_ACCOUNT_END, actor, member, ended)
        return ended
    }

    private fun lock(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
        permission: String,
    ): Pair<RegisteredMember, MemberPayoutAccount> {
        val member = requireMember(actor, memberId, permission)
        members.hold(actor.organisationId, memberId)
        val account =
            accounts.find(actor.organisationId, memberId, accountId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        return member to account
    }

    private fun requireMember(
        actor: PaymentActor,
        memberId: UUID,
        permission: String,
    ): RegisteredMember =
        members.require(
            actor.organisationId,
            memberId,
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission),
        )

    private fun MemberPayoutAccount.require(status: MemberPayoutAccountStatus) {
        if (this.status != status) {
            conflict(PaymentErrors.PAYOUT_ACCOUNT_STATE, "The account is not ${status.name}.")
        }
    }

    private fun audit(
        action: String,
        actor: PaymentActor,
        member: RegisteredMember,
        account: MemberPayoutAccount,
    ) = auditService.record(
        PayoutAuditCommands.account(action, actor.actorId, member.homeBranchId, account),
    )

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        member: RegisteredMember,
        account: MemberPayoutAccount,
    ): Nothing =
        deny(
            action,
            actor,
            member,
            account,
            PaymentErrors.PAYOUT_ACCOUNT_SELF_DECISION to
                "The person who proposed this account may not decide on it.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        member: RegisteredMember,
        account: MemberPayoutAccount,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            PayoutAuditCommands.account(
                action,
                actor.actorId,
                member.homeBranchId,
                account,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private companion object {
        /** Where a member has nothing to be paid. */
        val OUTSIDE = setOf(MemberStandingStatus.NOT_ADMITTED, MemberStandingStatus.EXITED)
    }
}
