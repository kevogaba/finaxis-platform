package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.leaving.DepositOffset
import com.finaxis.platform.deposits.application.leaving.DepositOffsetStore
import com.finaxis.platform.deposits.application.leaving.DepositRefund
import com.finaxis.platform.deposits.application.leaving.DepositRefundStore
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.OffsetStatus
import com.finaxis.platform.deposits.domain.RefundStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads the refunds and the offsets of one family, in the caller's branches (#600). */
@Service
@Transactional(readOnly = true)
class LeavingQueryService(
    private val guard: DepositPermissionGuard,
    private val refunds: DepositRefundStore,
    private val offsets: DepositOffsetStore,
) {
    /** One refund. */
    @GatedRead
    fun refund(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): DepositRefund {
        val visibility = requireView(actor, policy)
        return refunds
            .find(actor.organisationId, id)
            ?.takeIf { it.family == policy.family && visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of refunds, newest first. */
    @GatedRead
    fun refunds(
        actor: DepositActor,
        policy: FamilyPolicy,
        status: RefundStatus?,
        page: Int,
        size: Int,
    ): DepositPage<DepositRefund> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        return refunds.page(scope, status, visibility.restriction, page, size)
    }

    /** One offset against a loan. */
    @GatedRead
    fun offset(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): DepositOffset {
        val visibility = requireView(actor, policy)
        return offsets
            .find(actor.organisationId, id)
            ?.takeIf { it.family == policy.family && visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of offsets against loans, newest first. */
    @GatedRead
    fun offsets(
        actor: DepositActor,
        policy: FamilyPolicy,
        status: OffsetStatus?,
        page: Int,
        size: Int,
    ): DepositPage<DepositOffset> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        return offsets.page(scope, status, visibility.restriction, page, size)
    }

    private fun requireView(
        actor: DepositActor,
        policy: FamilyPolicy,
    ): DepositBranchVisibility {
        val permission = policy.accountView
        val visibility = guard.branchVisibility(actor.actorId, actor.organisationId, permission)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(permission)
        }
        return visibility
    }
}
