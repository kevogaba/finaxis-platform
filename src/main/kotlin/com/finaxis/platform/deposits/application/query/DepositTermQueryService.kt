package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.DepositTerm
import com.finaxis.platform.deposits.application.term.DepositTermStore
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads the terms of fixed and call deposits, in the caller's branches (#596). */
@Service
@Transactional(readOnly = true)
class DepositTermQueryService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val terms: DepositTermStore,
) {
    /** A page of the terms of one account, newest first. */
    @GatedRead
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositTerm> {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(policy.accountView)
        }
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        reader.account(scope, accountId, visibility.restriction) ?: throw unseen(visibility)
        return terms.page(scope, accountId, page, size)
    }
}
