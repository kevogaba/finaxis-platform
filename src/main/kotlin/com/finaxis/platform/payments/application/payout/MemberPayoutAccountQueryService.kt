package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The reads of where members are paid (#572). Every account is masked; only a proposal is opened,
 * for who may approve it, because nobody can check what they cannot read.
 */
@Service
class MemberPayoutAccountQueryService(
    private val guard: PaymentPermissionGuard,
    private val register: MemberRegisterLookup,
    private val accounts: MemberPayoutAccountStore,
    private val auditService: AuditService,
) {
    /** A page of the member's accounts, newest first, read at the member's home branch. */
    @GatedRead
    @Transactional(readOnly = true)
    fun ofMember(
        actor: PaymentActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<MemberPayoutAccount> {
        val permission = PaymentPermissions.PAYOUT_VIEW
        val visibility = guard.branchVisibility(actor.actorId, actor.organisationId, permission)
        if (visibility.restriction?.isEmpty() == true) throw MissingPermissionException(permission)
        memberAt(actor, memberId, visibility)
        requireValidPage(page, size)
        return accounts.list(actor.organisationId, memberId, status = null, page, size)
    }

    /** A page of the tenant's accounts of one [status] when given, for who may approve them. */
    @GatedRead
    @Transactional(readOnly = true)
    fun ofTenant(
        actor: PaymentActor,
        status: MemberPayoutAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<MemberPayoutAccount> {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.PAYOUT_VIEW,
        )
        requireValidPage(page, size)
        return accounts.list(actor.organisationId, memberId = null, status, page, size)
    }

    /** What a pending proposal says in full. Each opening is audited. */
    @GatedRead
    @Transactional
    fun proposal(
        actor: PaymentActor,
        memberId: UUID,
        accountId: UUID,
    ): PayoutBeneficiary {
        // As the decision itself: the code and every view it implies.
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.PAYOUT_ACCOUNT_APPROVE,
            )
        val member = memberAt(actor, memberId, visibility)
        val pending =
            accounts.find(actor.organisationId, memberId, accountId)
                ?: throw ResourceNotFoundException()
        if (pending.status != MemberPayoutAccountStatus.PENDING) {
            conflict(PaymentErrors.PAYOUT_ACCOUNT_STATE, "Only a pending proposal is opened.")
        }
        val beneficiary = checkNotNull(accounts.beneficiaryOf(pending))
        auditService.record(
            PayoutAuditCommands.account(
                PaymentAuditActions.PAYOUT_ACCOUNT_OPEN,
                actor.actorId,
                member.homeBranchId,
                pending,
            ),
        )
        return beneficiary
    }

    private fun memberAt(
        actor: PaymentActor,
        memberId: UUID,
        visibility: PaymentBranchVisibility,
    ): RegisteredMember =
        register
            .find(actor.organisationId, memberId)
            ?.takeIf { visibility.covers(it.homeBranchId) }
            ?: throw unseen(visibility)
}
