package com.finaxis.platform.shares.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The versioned terms of a share product (#553, ADR 0064 D3, S11): a proposer proposes and may
 * withdraw, and a second person approves or rejects. Terms are never edited, so a par value
 * changes only through a successor, and never for a date already passed. Every act checks its
 * permission first, tenant-wide, and writes its audit and change-log rows in its transaction.
 */
@Service
class ShareProductVersionService(
    private val guard: SharePermissionGuard,
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val checks: ShareTermsPolicyChecks,
    private val decisions: ShareVersionDecisions,
    private val changes: ShareChangeRecorder,
) {
    /**
     * Proposes [terms] for the product, which wait as `PENDING` for a second person. The product's
     * row lock serialises proposals, so two never take one version number.
     */
    @Transactional
    fun propose(
        actor: ShareActor,
        productId: UUID,
        terms: ShareTerms,
    ): ShareProductVersion {
        val organisation = actor.organisationId
        require(actor, SharePermissions.PRODUCT_PROPOSE)
        val product =
            products.find(organisation, productId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        checks.requireStartInWindow(organisation, terms.effectiveFrom, lock = false)
        checks.requireAdmissible(
            product,
            terms,
            versions.approved(organisation, product.id, forUpdate = false),
        )
        val version =
            try {
                versions.insert(product, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = ShareProductErrors.PENDING_EXISTS,
                    safeDetail = "A version of this product already awaits a decision.",
                    cause = ex,
                )
            }
        changes.proposed(actor.actorId, version)
        return version
    }

    /** Withdraws a PENDING version; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        require(actor, SharePermissions.PRODUCT_PROPOSE)
        return decisions.withdraw(actor, versionId)
    }

    /** Approves a PENDING version another person proposed; see [ShareVersionDecisions]. */
    @Transactional
    fun approve(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        require(actor, SharePermissions.PRODUCT_APPROVE)
        return decisions.approve(actor, versionId)
    }

    /** Rejects a PENDING version another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: ShareActor,
        versionId: UUID,
        reason: String?,
    ): ShareProductVersion {
        require(actor, SharePermissions.PRODUCT_APPROVE)
        return decisions.reject(actor, versionId, reason)
    }

    /** One version of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        require(actor, SharePermissions.PRODUCT_VIEW)
        return versions.find(actor.organisationId, versionId) ?: throw ResourceNotFoundException()
    }

    /** A page of one product's versions, highest number first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: ShareActor,
        productId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareProductVersion> {
        require(actor, SharePermissions.PRODUCT_VIEW)
        requireValidPage(page, size)
        products.find(actor.organisationId, productId) ?: throw ResourceNotFoundException()
        return versions.list(actor.organisationId, productId, page, size)
    }

    private fun require(
        actor: ShareActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }
}
