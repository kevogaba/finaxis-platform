package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.iam.domain.AuthorityLimitAuditActions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The acts of the authority limit lifecycle whose refusal the audit writer records (ADR 0060 W5;
 * decision O of the #508 plan). A closed set, so no caller names an action string. Each entry
 * carries its registry constant, the reference the HIGH-risk coverage scan reads.
 */
enum class AuthorityLimitAct(
    /** The audit action a refusal of this act is recorded under. */
    val action: String,
) {
    /** Proposing a limit. */
    PROPOSE(AuthorityLimitAuditActions.PROPOSE),

    /** Approving a proposed limit. */
    APPROVE(AuthorityLimitAuditActions.APPROVE),

    /** Rejecting a proposed limit. */
    REJECT(AuthorityLimitAuditActions.REJECT),

    /** Withdrawing one's own proposal. */
    WITHDRAW(AuthorityLimitAuditActions.WITHDRAW),
}

/**
 * Writes the HIGH audit rows of the authority limit lifecycle (ADR 0060 O; #508 decision O).
 *
 * One typed method per act, each naming its own action constant, so the act that emits a row is
 * visible at its call site. A row holds identifiers, enumerations and counts only: the amount, the
 * currency, the dates and the reason text are never written here (a reason is the aggregate's own
 * text, and an amount is a configuration change row, ADR 0007 and #366). The subject user is the
 * typed `subjectUserId` (V29) of a user limit, and null for a role limit. There is no open metadata
 * map, so a later caller cannot add a value to a row.
 */
@Component
class AuthorityLimitAudit(
    private val auditService: AuditService,
) {
    /** Records a proposal of [limit] by [actorId] (`authority_limit.propose`). */
    fun proposed(
        actorId: UUID,
        limit: AuthorityLimit,
    ) {
        record(AuthorityLimitAuditActions.PROPOSE, actorId, limit, emptyMap())
    }

    /**
     * Records the approval of [limit] by [actorId] (`authority_limit.approve`). [supersededLimitId]
     * is the predecessor the approval closed, or null when it closed none.
     */
    fun approved(
        actorId: UUID,
        limit: AuthorityLimit,
        supersededLimitId: UUID?,
    ) {
        val extra =
            supersededLimitId?.let { mapOf(METADATA_SUPERSEDED_LIMIT to it.toString()) }.orEmpty()
        record(AuthorityLimitAuditActions.APPROVE, actorId, limit, extra)
    }

    /**
     * Records the rejection of [limit] by [actorId] (`authority_limit.reject`). Only the length of
     * the reason is written, never its text.
     */
    fun rejected(
        actorId: UUID,
        limit: AuthorityLimit,
        reasonLength: Int,
    ) {
        record(
            AuthorityLimitAuditActions.REJECT,
            actorId,
            limit,
            mapOf(METADATA_REASON_LENGTH to reasonLength),
        )
    }

    /** Records the withdrawal of [limit] by its proposer [actorId] (`authority_limit.withdraw`). */
    fun withdrawn(
        actorId: UUID,
        limit: AuthorityLimit,
    ) {
        record(AuthorityLimitAuditActions.WITHDRAW, actorId, limit, emptyMap())
    }

    /**
     * Records a refused [act] as a HIGH `DENIED` row, with [code] as its reason. It goes through
     * [AuditService.recordIndependently], in a transaction of its own, so the row survives the
     * rollback of the refused act. [limitId] is null when the refusal came before a limit existed.
     */
    fun refused(
        act: AuthorityLimitAct,
        actorId: UUID,
        organisationId: UUID,
        limitId: UUID?,
        code: String,
    ) {
        auditService.recordIndependently(
            AuditCommand(
                actorType = ACTOR_TYPE_USER,
                actorId = actorId.toString(),
                tenantId = organisationId.toString(),
                action = act.action,
                resourceType = AuthorityLimitAuditActions.RESOURCE,
                resourceId = limitId?.toString(),
                outcome = AuditOutcome.DENIED,
                severity = AuditSeverity.HIGH,
                reason = code,
            ),
        )
    }

    /** Writes one successful HIGH row for [limit]; the public acts above supply the action. */
    private fun record(
        action: String,
        actorId: UUID,
        limit: AuthorityLimit,
        extra: Map<String, Any?>,
    ) {
        auditService.record(
            AuditCommand(
                actorType = ACTOR_TYPE_USER,
                actorId = actorId.toString(),
                tenantId = limit.organisationId.toString(),
                action = action,
                resourceType = AuthorityLimitAuditActions.RESOURCE,
                resourceId = limit.id.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                subjectUserId = limit.userId?.toString(),
                metadata =
                    mapOf(
                        METADATA_STATUS to limit.status.name,
                        METADATA_SUBJECT_TYPE to limit.subjectType.name,
                        METADATA_OPERATION_CLASS to limit.operationClass.name,
                    ) + extra,
            ),
        )
    }

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
        const val METADATA_STATUS = "status"
        const val METADATA_SUBJECT_TYPE = "subjectType"
        const val METADATA_OPERATION_CLASS = "operationClass"
        const val METADATA_SUPERSEDED_LIMIT = "supersededLimitId"
        const val METADATA_REASON_LENGTH = "reasonLength"
    }
}
