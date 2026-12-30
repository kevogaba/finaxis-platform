package com.finaxis.platform.shares.application.query

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.dividend.DividendAllocation
import com.finaxis.platform.shares.application.dividend.DividendAllocationStore
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendDeclarationStore
import com.finaxis.platform.shares.application.dividend.DividendRate
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A declaration, its rates and the money it draws on, null once that was reversed. */
data class DividendDeclarationView(
    val declaration: DividendDeclaration,
    val rates: List<DividendRate>,
    val source: AppropriatedFund?,
)

/** The gated reads of dividends: `dividend.view` tenant-wide, their routes' only gate. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class DividendQueryService(
    private val guard: SharePermissionGuard,
    private val declarations: DividendDeclarationStore,
    private val allocations: DividendAllocationStore,
    private val appropriated: AppropriatedFunds,
    private val documents: DocumentStore,
) {
    /** One declaration; another tenant's is not found. */
    @GatedRead
    fun get(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclarationView {
        requireView(actor)
        return viewed(actor, listOf(seen(actor, declarationId))).single()
    }

    /** A page of declarations, newest first. */
    @GatedRead
    fun list(
        actor: ShareActor,
        status: DividendDeclarationStatus?,
        page: Int,
        size: Int,
    ): SharePage<DividendDeclarationView> {
        requireView(actor)
        requireValidPage(page, size)
        val found = declarations.page(actor.organisationId, status, page, size)
        return SharePage(viewed(actor, found.items), found.totalItems)
    }

    /**
     * A page of what each account earns under the run that counts, by account number; only what was
     * paid out by [route] when it is given.
     */
    @GatedRead
    fun allocations(
        actor: ShareActor,
        declarationId: UUID,
        route: DividendPayoutRoute?,
        page: Int,
        size: Int,
    ): SharePage<DividendAllocation> {
        requireView(actor)
        requireValidPage(page, size)
        return allocations.page(seen(actor, declarationId), route, page, size)
    }

    /** The statement of the society's capital attached to a declaration. */
    @GatedRead
    fun capitalEvidence(
        actor: ShareActor,
        declarationId: UUID,
    ): StoredDocument {
        requireView(actor)
        val attached =
            seen(actor, declarationId).decision.capitalEvidenceDocumentId
                ?: throw ResourceNotFoundException()
        return documents.read(actor.organisationId, attached)
    }

    private fun seen(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration =
        declarations.find(actor.organisationId, declarationId) ?: throw ResourceNotFoundException()

    private fun viewed(
        actor: ShareActor,
        found: List<DividendDeclaration>,
    ): List<DividendDeclarationView> {
        val rates = declarations.rates(actor.organisationId, found.map { it.id }.toSet())
        val sources =
            appropriated.find(
                actor.organisationId,
                found.map { it.appropriationId }.toSet(),
                AppropriationPurpose.DIVIDEND,
            )
        return found.map {
            DividendDeclarationView(it, rates[it.id].orEmpty(), sources[it.appropriationId])
        }
    }

    private fun requireView(actor: ShareActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            SharePermissions.DIVIDEND_VIEW,
        )
}
