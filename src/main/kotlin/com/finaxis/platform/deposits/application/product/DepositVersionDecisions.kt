package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositVersionStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The acts that end a version's `PENDING` state (#587). They run in the transaction of
 * [DepositProductVersionService], which has checked the permission.
 */
@Component
class DepositVersionDecisions(
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val checks: DepositTermsChecks,
    private val auditService: AuditService,
    private val changes: DepositChangeRecorder,
    private val controls: DepositApprovalControls,
) {
    /**
     * Approves [versionId], superseding the approved version it follows. The lock order is the
     * pending row, the organisation `FOR SHARE` (only when the proposer approves), then the
     * approved version, then the business date `FOR SHARE`. The proposer may approve only while
     * the tenant has switched the second person off (N13), which the audit row then says.
     */
    fun approve(
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
    ): DepositProductVersion {
        val organisation = actor.organisationId
        val scope = FamilyScope(organisation, policy.family)
        val pending = lockPending(scope, versionId)
        val selfApproved = pending.proposedBy == actor.actorId
        if (selfApproved &&
            controls.requiresSecondPerson(organisation, DepositApprovalAct.PRODUCT_TERMS)
        ) {
            denySelfDecision(DepositAuditActions.PRODUCT_APPROVE, actor, pending)
        }
        val predecessor = versions.approved(scope, pending.depositProductId, forUpdate = true)
        checks.requireStartInWindow(organisation, pending.terms.effectiveFrom, lock = true)
        val product = checkNotNull(products.find(scope, pending.depositProductId))
        checks.requireAdmissible(product, pending.terms, predecessor)
        predecessor?.let { supersede(actor, it, pending) }
        val after = decide(actor, pending, DepositVersionStatus.APPROVED)
        changes.decided(
            DepositAuditActions.PRODUCT_APPROVE,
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
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
        reason: String?,
    ): DepositProductVersion {
        requireDepositReason(reason)
        val scope = FamilyScope(actor.organisationId, policy.family)
        val pending = lockPending(scope, versionId)
        if (pending.proposedBy == actor.actorId) {
            denySelfDecision(DepositAuditActions.PRODUCT_REJECT, actor, pending)
        }
        val after = decide(actor, pending, DepositVersionStatus.REJECTED, reason)
        changes.decided(DepositAuditActions.PRODUCT_REJECT, actor.actorId, after)
        return after
    }

    /** Withdraws [versionId] for its proposer. */
    fun withdraw(
        actor: DepositActor,
        policy: FamilyPolicy,
        versionId: UUID,
    ): DepositProductVersion {
        val pending =
            lockPending(FamilyScope(actor.organisationId, policy.family), versionId)
        if (pending.proposedBy != actor.actorId) {
            deny(
                DepositAuditActions.PRODUCT_WITHDRAW,
                actor,
                pending,
                DepositProductErrors.NOT_PROPOSER,
                "Only the proposer may withdraw this version.",
            )
        }
        val after = decide(actor, pending, DepositVersionStatus.WITHDRAWN)
        changes.decided(DepositAuditActions.PRODUCT_WITHDRAW, actor.actorId, after)
        return after
    }

    /**
     * Locks the version `FOR UPDATE` (404 when another tenant's or the other family's) and
     * requires it PENDING.
     */
    private fun lockPending(
        scope: FamilyScope,
        versionId: UUID,
    ): DepositProductVersion {
        val version =
            versions.find(scope, versionId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (version.status != DepositVersionStatus.PENDING) {
            throw ConflictException(
                code = DepositProductErrors.NOT_PENDING,
                safeDetail = "The version is not pending.",
            )
        }
        return version
    }

    private fun denySelfDecision(
        action: String,
        actor: DepositActor,
        version: DepositProductVersion,
    ): Nothing =
        deny(
            action,
            actor,
            version,
            DepositProductErrors.SELF_DECISION,
            "The proposer may not decide this version.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: DepositActor,
        version: DepositProductVersion,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            DepositAuditCommands.version(action, actor.actorId, version, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    /** Closes [predecessor] the day before [successor] starts; the row is already locked. */
    private fun supersede(
        actor: DepositActor,
        predecessor: DepositProductVersion,
        successor: DepositProductVersion,
    ) {
        val ends = successor.terms.effectiveFrom.minusDays(1)
        check(versions.supersede(predecessor, ends, actor.actorId)) {
            "The locked approved version was not superseded."
        }
        val after = readBack(predecessor)
        changes.superseded(actor.actorId, predecessor, after)
    }

    /** Moves the locked [version] to [to] and reads it back. */
    private fun decide(
        actor: DepositActor,
        version: DepositProductVersion,
        to: DepositVersionStatus,
        reason: String? = null,
    ): DepositProductVersion {
        check(versions.decide(version, to, actor.actorId, reason)) {
            "The locked pending version was not decided."
        }
        return readBack(version)
    }

    private fun readBack(version: DepositProductVersion): DepositProductVersion =
        checkNotNull(
            versions.find(FamilyScope(version.organisationId, version.family), version.id),
        )
}
