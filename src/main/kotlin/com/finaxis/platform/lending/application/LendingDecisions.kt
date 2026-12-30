package com.finaxis.platform.lending.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Something of the lending set-up that an audit row is about. */
interface CreatedRecord {
    /** Its id. */
    val id: UUID

    /** Its tenant. */
    val organisationId: UUID

    /** What an audit row calls it. */
    val resourceType: String

    /** What an audit row says about it: ids, names of enumerations, dates and counts only. */
    fun auditFacts(): Map<String, Any>
}

/** Something of the lending set-up that one person proposes and another decides on. */
interface DecidedRecord : CreatedRecord {
    /** Who proposed it, and what became of it. */
    val decision: Decision
}

/**
 * Who may end what waits for a decision, the same for every [DecidedRecord]. A refused person is
 * recorded `DENIED` in a transaction of its own, so the refusal stays when the act rolls back.
 */
@Component
class LendingDecisions(
    private val auditService: AuditService,
    private val controls: LendingApprovalControls,
) {
    /** Requires [record], which the caller has locked, to wait for a decision. */
    fun requirePending(record: DecidedRecord) {
        if (record.decision.status != DecisionStatus.PENDING) {
            conflict(LendingErrors.NOT_PENDING, "Nothing here waits for a decision.")
        }
    }

    /**
     * Requires that [actor] may approve what [proposedBy] asked for: another person, unless the
     * tenant switched the second person of [act] off. Returns whether they approve their own.
     */
    fun requireApprover(
        actor: LendingActor,
        record: DecidedRecord,
        act: LendingApprovalAct,
        action: String,
        proposedBy: UUID = record.decision.proposedBy,
    ): Boolean {
        val own = proposedBy == actor.actorId
        if (own && controls.requiresSecondPerson(actor.organisationId, act)) {
            denySelfDecision(actor, record, action)
        }
        return own
    }

    /** Requires another person than the proposer, whatever the switch says: they withdraw. */
    fun requireRejecter(
        actor: LendingActor,
        record: DecidedRecord,
        action: String,
    ) {
        if (record.decision.proposedBy == actor.actorId) denySelfDecision(actor, record, action)
    }

    /** Requires the proposer. */
    fun requireProposer(
        actor: LendingActor,
        record: DecidedRecord,
        action: String,
    ) {
        if (record.decision.proposedBy != actor.actorId) {
            deny(
                actor,
                record,
                action,
                LendingErrors.NOT_PROPOSER,
                "Only the person who proposed this may withdraw it.",
            )
        }
    }

    private fun denySelfDecision(
        actor: LendingActor,
        record: DecidedRecord,
        action: String,
    ): Nothing =
        deny(
            actor,
            record,
            action,
            LendingErrors.SELF_DECISION,
            "The person who proposed this may not decide on it.",
        )

    private fun deny(
        actor: LendingActor,
        record: DecidedRecord,
        action: String,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            LendingAuditCommands.about(action, actor.actorId, record, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
