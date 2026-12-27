package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The versioned terms of a deposit product (#587): a proposer proposes and may withdraw, and a
 * second person approves or rejects. Terms are never edited, so they change only through a
 * successor, and never for a date already passed. Every act checks its family's permission first,
 * tenant-wide, and writes its audit and change-log rows in its transaction.
 */
@Service
class DepositProductVersionService(
    private val guard: DepositPermissionGuard,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val checks: DepositTermsChecks,
    private val decisions: DepositVersionDecisions,
    private val changes: DepositChangeRecorder,
) {
    /**
     * Proposes [terms] for the product, which wait as `PENDING` for a second person. The product's
     * row lock serialises proposals, so two never take one version number.
     */
    @Transactional
    fun propose(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
        terms: DepositTerms,
    ): DepositProductVersion {
        val scope = FamilyScope(actor.organisationId, policy.family)
        require(actor, policy.productPropose)
        val product =
            products.find(scope, productId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        checks.requireStartInWindow(actor.organisationId, terms.effectiveFrom, lock = false)
        checks.requireAdmissible(
            product,
            terms,
            versions.approved(scope, product.id, forUpdate = false),
        )
        val version =
            try {
                versions.insert(product, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = DepositProductErrors.PENDING_EXISTS,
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
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
    ): DepositProductVersion {
        require(actor, policy.productPropose)
        return decisions.withdraw(actor, policy, versionId)
    }

    /** Approves a PENDING version another person proposed; see [DepositVersionDecisions]. */
    @Transactional
    fun approve(
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
    ): DepositProductVersion {
        require(actor, policy.productApprove)
        return decisions.approve(actor, policy, versionId)
    }

    /** Rejects a PENDING version another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
        reason: String?,
    ): DepositProductVersion {
        require(actor, policy.productApprove)
        return decisions.reject(actor, policy, versionId, reason)
    }

    /** One version of any status; another tenant's or the other family's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
    ): DepositProductVersion {
        require(actor, policy.productView)
        return versions.find(FamilyScope(actor.organisationId, policy.family), versionId)
            ?: throw ResourceNotFoundException()
    }

    /** A page of one product's versions, highest number first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositProductVersion> {
        require(actor, policy.productView)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        products.find(scope, productId) ?: throw ResourceNotFoundException()
        return versions.list(scope, productId, page, size)
    }

    private fun require(
        actor: DepositActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }
}
