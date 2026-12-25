package com.finaxis.platform.shares.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.application.ShareApprovalAct
import com.finaxis.platform.shares.application.ShareApprovalControls
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.ShareVersionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The acts that end a version's `PENDING` state (#553). They run in the transaction of
 * [ShareProductVersionService], which has checked the permission.
 */
@Component
class ShareVersionDecisions(
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val checks: ShareTermsPolicyChecks,
    private val auditService: AuditService,
    private val changes: ShareChangeRecorder,
    private val controls: ShareApprovalControls,
) {
    /**
     * Approves [versionId], superseding the approved version it follows. The lock order is the
     * pending row, the organisation `FOR SHARE` (only when the proposer approves), then the
     * approved version, then the business date `FOR SHARE`. The proposer may approve only while
     * the tenant has switched the second person off (S19), which the audit row then says.
     */
    fun approve(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        val organisation = actor.organisationId
        val pending = lockPending(actor, versionId)
        val selfApproved = pending.proposedBy == actor.actorId
        if (selfApproved &&
            controls.requiresSecondPerson(organisation, ShareApprovalAct.PRODUCT_TERMS)
        ) {
            denySelfDecision(ShareAuditActions.PRODUCT_APPROVE, actor, pending)
        }
        val predecessor = versions.approved(organisation, pending.shareProductId, forUpdate = true)
        checks.requireStartInWindow(organisation, pending.terms.effectiveFrom, lock = true)
        val product = checkNotNull(products.find(organisation, pending.shareProductId))
        checks.requireAdmissible(product, pending.terms, predecessor)
        predecessor?.let { supersede(actor, it, pending) }
        val after = decide(actor, pending, ShareVersionStatus.APPROVED)
        changes.decided(
            ShareAuditActions.PRODUCT_APPROVE,
            actor.actorId,
            after,
            approvedBy = actor.actorId,
            selfApproved = selfApproved,
        )
        return after
    }

    /**
     * Rejects [versionId] with a reason of 1 to 500 code points. Never the proposer, whatever the
     * tenant's switch says: they withdraw.
     */
    fun reject(
        actor: ShareActor,
        versionId: UUID,
        reason: String?,
    ): ShareProductVersion {
        requireReason(reason)
        val pending = lockPending(actor, versionId)
        if (pending.proposedBy == actor.actorId) {
            denySelfDecision(ShareAuditActions.PRODUCT_REJECT, actor, pending)
        }
        val after = decide(actor, pending, ShareVersionStatus.REJECTED, reason)
        changes.decided(ShareAuditActions.PRODUCT_REJECT, actor.actorId, after)
        return after
    }

    /** Withdraws [versionId] for its proposer. */
    fun withdraw(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        val pending = lockPending(actor, versionId)
        if (pending.proposedBy != actor.actorId) {
            deny(
                ShareAuditActions.PRODUCT_WITHDRAW,
                actor,
                pending,
                ShareProductErrors.NOT_PROPOSER,
                "Only the proposer may withdraw this version.",
            )
        }
        val after = decide(actor, pending, ShareVersionStatus.WITHDRAWN)
        changes.decided(ShareAuditActions.PRODUCT_WITHDRAW, actor.actorId, after)
        return after
    }

    /** Locks the version `FOR UPDATE` (404 when not this tenant's) and requires it PENDING. */
    private fun lockPending(
        actor: ShareActor,
        versionId: UUID,
    ): ShareProductVersion {
        val version =
            versions.find(actor.organisationId, versionId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (version.status != ShareVersionStatus.PENDING) {
            throw ConflictException(
                code = ShareProductErrors.NOT_PENDING,
                safeDetail = "The version is not pending.",
            )
        }
        return version
    }

    private fun denySelfDecision(
        action: String,
        actor: ShareActor,
        version: ShareProductVersion,
    ): Nothing =
        deny(
            action,
            actor,
            version,
            ShareProductErrors.SELF_DECISION,
            "The proposer may not decide this version.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: ShareActor,
        version: ShareProductVersion,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            ShareAuditCommands.versionDenied(action, actor.actorId, version, code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun requireReason(reason: String?) {
        if (reason.isNullOrBlank()) {
            throw InvalidOperationException(
                code = ShareProductErrors.REASON_REQUIRED,
                safeDetail = "A reason is required.",
            )
        }
        if (reason.codePointCount(0, reason.length) > MAX_REASON_LENGTH) {
            throw InvalidOperationException(
                code = ShareProductErrors.REASON_TOO_LONG,
                safeDetail = "The reason is longer than 500 characters.",
            )
        }
    }

    /** Closes [predecessor] the day before [successor] starts; the row is already locked. */
    private fun supersede(
        actor: ShareActor,
        predecessor: ShareProductVersion,
        successor: ShareProductVersion,
    ) {
        val ends = successor.terms.effectiveFrom.minusDays(1)
        check(versions.supersede(actor.organisationId, predecessor.id, ends, actor.actorId)) {
            "The locked approved version was not superseded."
        }
        val after = checkNotNull(versions.find(actor.organisationId, predecessor.id))
        changes.superseded(actor.actorId, predecessor, after)
    }

    /** Moves the locked [version] to [to] and reads it back. */
    private fun decide(
        actor: ShareActor,
        version: ShareProductVersion,
        to: ShareVersionStatus,
        reason: String? = null,
    ): ShareProductVersion {
        check(versions.decide(actor.organisationId, version.id, to, actor.actorId, reason)) {
            "The locked pending version was not decided."
        }
        return checkNotNull(versions.find(actor.organisationId, version.id))
    }

    private companion object {
        const val MAX_REASON_LENGTH = 500
    }
}
