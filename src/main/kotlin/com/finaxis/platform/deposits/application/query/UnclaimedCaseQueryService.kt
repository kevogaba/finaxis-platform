package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCase
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseStore
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads the cases of unclaimed savings, in the caller's branches (#599). */
@Service
@Transactional(readOnly = true)
class UnclaimedCaseQueryService(
    private val guard: DepositPermissionGuard,
    private val cases: UnclaimedCaseStore,
    private val documents: DocumentStore,
) {
    /** One case. */
    @GatedRead
    fun get(
        actor: DepositActor,
        id: UUID,
    ): UnclaimedCase {
        val visibility = requireView(actor)
        return seen(actor, id, visibility)
    }

    /** A page of cases, newest first. */
    @GatedRead
    fun list(
        actor: DepositActor,
        status: UnclaimedCaseStatus?,
        page: Int,
        size: Int,
    ): DepositPage<UnclaimedCase> {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        return cases.page(actor.organisationId, status, visibility.restriction, page, size)
    }

    /** The minute of the general meeting that agreed. */
    @GatedRead
    fun minute(
        actor: DepositActor,
        id: UUID,
    ): StoredDocument {
        val visibility = requireView(actor)
        val attached =
            seen(actor, id, visibility).meetingDocumentId ?: throw ResourceNotFoundException()
        return documents.read(actor.organisationId, attached)
    }

    private fun seen(
        actor: DepositActor,
        id: UUID,
        visibility: DepositBranchVisibility,
    ): UnclaimedCase =
        cases.find(actor.organisationId, id, visibility.restriction) ?: throw unseen(visibility)

    private fun requireView(actor: DepositActor): DepositBranchVisibility {
        val permission = FamilyPolicy.unclaimed.accountView
        val visibility = guard.branchVisibility(actor.actorId, actor.organisationId, permission)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(permission)
        }
        return visibility
    }
}
