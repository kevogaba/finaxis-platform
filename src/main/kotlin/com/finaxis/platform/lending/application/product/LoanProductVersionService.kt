package com.finaxis.platform.lending.application.product

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingApprovalAct
import com.finaxis.platform.lending.application.LendingChangeRecorder
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanTerms
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The versions of a loan product's terms (#605, ADR 0069 N1). A version is proposed whole and
 * never edited, a second person approves or rejects it, and the next one supersedes it; a loan
 * keeps the version it was made under. Every act checks its permission first, tenant-wide, and
 * writes its audit and change-log rows in its transaction.
 */
@Service
class LoanProductVersionService(
    private val guard: LendingPermissionGuard,
    private val stores: LoanProductStores,
    private val checks: LoanTermsChecks,
    private val decisions: LendingDecisions,
    private val changes: LendingChangeRecorder,
) {
    private val versions = stores.versions

    /** Proposes the next version of the terms of a product. */
    @Transactional
    fun propose(
        actor: LendingActor,
        productId: UUID,
        terms: LoanTerms,
    ): LoanProductVersion {
        require(actor, LendingPermissions.PRODUCT_PROPOSE)
        val product = productOf(actor, productId)
        val predecessor = versions.approved(actor.organisationId, productId, forUpdate = false)
        checks.requireAdmissible(product, terms, predecessor, lock = false)
        val version =
            try {
                versions.insert(product, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LendingErrors.PENDING_EXISTS,
                    "A version of this product already waits for a decision.",
                    ex,
                )
            }
        changes.proposed(
            LendingAuditActions.PRODUCT_PROPOSE,
            actor.actorId,
            version,
            TABLE,
            stated(terms),
        )
        return version
    }

    /**
     * Approves a version another person proposed, closing the approved one the day before it
     * starts. The lock order is the pending row, the organisation `FOR SHARE` (only when the
     * proposer approves), the approved version, then the business date `FOR SHARE`.
     */
    @Transactional
    fun approve(
        actor: LendingActor,
        versionId: UUID,
    ): LoanProductVersion {
        require(actor, LendingPermissions.PRODUCT_APPROVE)
        val organisation = actor.organisationId
        val pending = lockPending(actor, versionId)
        val action = LendingAuditActions.PRODUCT_APPROVE
        decisions.requireApprover(actor, pending, LendingApprovalAct.PRODUCT, action)
        val predecessor = versions.approved(organisation, pending.productId, forUpdate = true)
        val product = productOf(actor, pending.productId)
        checks.requireAdmissible(product, pending.terms, predecessor, lock = true)
        predecessor?.let { supersede(actor, it, pending) }
        return decide(actor, pending, DecisionStatus.APPROVED, action)
    }

    /** Rejects a version another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: LendingActor,
        versionId: UUID,
        reason: String?,
    ): LoanProductVersion {
        require(actor, LendingPermissions.PRODUCT_APPROVE)
        val stated = requireReason(reason)
        val pending = lockPending(actor, versionId)
        val action = LendingAuditActions.PRODUCT_REJECT
        decisions.requireRejecter(actor, pending, action)
        return decide(actor, pending, DecisionStatus.REJECTED, action, stated)
    }

    /** Withdraws a version; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        versionId: UUID,
    ): LoanProductVersion {
        require(actor, LendingPermissions.PRODUCT_PROPOSE)
        val pending = lockPending(actor, versionId)
        val action = LendingAuditActions.PRODUCT_WITHDRAW
        decisions.requireProposer(actor, pending, action)
        return decide(actor, pending, DecisionStatus.WITHDRAWN, action)
    }

    /** One version of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: LendingActor,
        versionId: UUID,
    ): LoanProductVersion {
        require(actor, LendingPermissions.PRODUCT_VIEW)
        return versions.find(actor.organisationId, versionId) ?: throw ResourceNotFoundException()
    }

    /** A page of a product's versions, the newest first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: LendingActor,
        productId: UUID,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductVersion> {
        require(actor, LendingPermissions.PRODUCT_VIEW)
        requireValidPage(page, size)
        productOf(actor, productId)
        return versions.list(actor.organisationId, productId, page, size)
    }

    private fun productOf(
        actor: LendingActor,
        productId: UUID,
    ): LoanProduct =
        stores.products.find(actor.organisationId, productId) ?: throw ResourceNotFoundException()

    private fun lockPending(
        actor: LendingActor,
        versionId: UUID,
    ): LoanProductVersion {
        val version =
            versions.find(actor.organisationId, versionId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        decisions.requirePending(version)
        return version
    }

    /** Closes [predecessor] the day before [successor] starts; the row is already locked. */
    private fun supersede(
        actor: LendingActor,
        predecessor: LoanProductVersion,
        successor: LoanProductVersion,
    ) {
        val ends = successor.terms.effectiveFrom.minusDays(1)
        check(versions.supersede(predecessor, ends, actor.actorId)) {
            "The locked approved version was not superseded."
        }
        changes.superseded(
            actor.actorId,
            readBack(predecessor),
            TABLE,
            listOf(ColumnChange.modified("effective_to", null, ends)),
        )
    }

    private fun decide(
        actor: LendingActor,
        version: LoanProductVersion,
        to: DecisionStatus,
        action: String,
        reason: String? = null,
    ): LoanProductVersion {
        check(versions.decide(version, to, actor.actorId, reason)) {
            "The locked pending version was not decided."
        }
        val after = readBack(version)
        changes.decided(action, actor.actorId, after, TABLE)
        return after
    }

    private fun readBack(version: LoanProductVersion): LoanProductVersion =
        checkNotNull(versions.find(version.organisationId, version.id))

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private companion object {
        const val TABLE = "loan_product_version"
    }
}
