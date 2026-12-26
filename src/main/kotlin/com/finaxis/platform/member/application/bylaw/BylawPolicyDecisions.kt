package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.BylawStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The approver's acts on a PENDING by-law version (#534): approve and reject, by a second person
 * unless the tenant's switch is off. They run in the transaction of [BylawPolicyService].
 */
@Component
class BylawPolicyDecisions(
    private val guard: MemberPermissionGuard,
    private val store: BylawPolicyStore,
    private val checks: BylawPolicyChecks,
    private val auditService: AuditService,
    private val changes: BylawChangeRecorder,
    private val secondPerson: BylawSecondPerson,
) {
    /**
     * Approves [versionId], superseding the approved version it follows. The lock order is the
     * pending row, then the approved version, then the business date `FOR SHARE`; the start,
     * values and legal limits are checked again: each may have changed since the proposal.
     */
    fun approve(
        actor: MemberActor,
        versionId: UUID,
    ): BylawPolicyVersion {
        val organisation = actor.organisationId
        requireApprover(actor)
        val pending = checks.lockPending(organisation, versionId)
        val selfApproved = selfDecision(MemberAuditActions.BYLAW_APPROVE, actor, pending)
        val predecessor = store.latestApproved(organisation, forUpdate = true)
        checks.requireStartInWindow(organisation, pending.effectiveFrom, lock = true)
        BylawParameterCatalog.check(
            pending.parameters.map { BylawParameterInput(it.key.key, it.value) },
            checks.functionalCurrency(organisation),
        )
        checks.requireWithinLaw(organisation, pending.effectiveFrom, pending.parameters)
        checks.requireAfter(predecessor, pending.effectiveFrom)
        predecessor?.let { supersede(actor, it, pending) }
        decide(actor, pending, BylawStatus.APPROVED, null)
        val after = requireNotNull(store.find(organisation, pending.id))
        auditService.record(
            MemberAuditCommands.bylaw(
                MemberAuditActions.BYLAW_APPROVE,
                actor.actorId,
                after,
                selfApproved = selfApproved,
            ),
        )
        changes.statusChanged(actor.actorId, BylawStatus.PENDING, after, approvedBy = actor.actorId)
        return after
    }

    /** Rejects [versionId] with a reason of 1 to 500 code points. */
    fun reject(
        actor: MemberActor,
        versionId: UUID,
        reason: String?,
    ): BylawPolicyVersion {
        requireApprover(actor)
        requireReason(reason)
        val pending = checks.lockPending(actor.organisationId, versionId)
        val selfApproved = selfDecision(MemberAuditActions.BYLAW_REJECT, actor, pending)
        decide(actor, pending, BylawStatus.REJECTED, reason)
        val after = requireNotNull(store.find(actor.organisationId, pending.id))
        auditService.record(
            MemberAuditCommands.bylaw(
                MemberAuditActions.BYLAW_REJECT,
                actor.actorId,
                after,
                selfApproved = selfApproved,
            ),
        )
        changes.statusChanged(actor.actorId, BylawStatus.PENDING, after)
        return after
    }

    private fun requireApprover(actor: MemberActor) {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.BYLAW_APPROVE,
        )
    }

    /**
     * False for a second person. The proposer is refused unless the tenant's switch is off, and
     * is then a self-approval.
     */
    private fun selfDecision(
        action: String,
        actor: MemberActor,
        version: BylawPolicyVersion,
    ): Boolean {
        if (version.proposedBy != actor.actorId) return false
        if (secondPerson.requiredBy(actor.organisationId)) {
            checks.deny(
                action,
                actor,
                version,
                BylawErrors.SELF_DECISION,
                "The proposer may not decide these by-laws.",
            )
        }
        return true
    }

    private fun requireReason(reason: String?) {
        if (reason.isNullOrBlank()) {
            throw InvalidOperationException(
                code = BylawErrors.REASON_REQUIRED,
                safeDetail = "A reason is required.",
            )
        }
        if (reason.codePointCount(0, reason.length) > MAX_REASON_LENGTH) {
            throw InvalidOperationException(
                code = BylawErrors.REASON_TOO_LONG,
                safeDetail = "The reason is longer than 500 characters.",
            )
        }
    }

    /** Closes [predecessor] the day before [successor] starts; the row is already locked. */
    private fun supersede(
        actor: MemberActor,
        predecessor: BylawPolicyVersion,
        successor: BylawPolicyVersion,
    ) {
        val ends = successor.effectiveFrom.minusDays(1)
        check(store.supersede(actor.organisationId, predecessor.id, ends, actor.actorId)) {
            "The locked approved version was not superseded."
        }
        val after = requireNotNull(store.find(actor.organisationId, predecessor.id))
        changes.superseded(actor.actorId, predecessor, after)
    }

    private fun decide(
        actor: MemberActor,
        version: BylawPolicyVersion,
        to: BylawStatus,
        reason: String?,
    ) {
        if (!store.decide(actor.organisationId, version.id, to, actor.actorId, reason)) {
            throw checks.notPending()
        }
    }

    private companion object {
        const val MAX_REASON_LENGTH = 500
    }
}
