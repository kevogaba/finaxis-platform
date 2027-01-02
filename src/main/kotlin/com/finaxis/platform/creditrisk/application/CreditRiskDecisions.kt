package com.finaxis.platform.creditrisk.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecuredLoans
import org.springframework.stereotype.Component
import java.util.UUID

/** An act of credit risk that somebody proposed and somebody decides on. */
data class ProposedAct(
    val record: AuditedRecord,
    /** The loan it is about. */
    val credit: SecuredCredit,
    val proposedBy: UUID,
    /** What the audit calls its approval. */
    val action: String,
)

/**
 * Who may approve an act of credit risk, the same for every act (ADR 0070 N11). A refused person
 * is recorded `DENIED` in a transaction of its own, so the refusal stays when the act rolls back.
 */
@Component
class CreditRiskDecisions(
    private val auditService: AuditService,
    private val switches: MakerCheckerSwitches,
    private val loans: SecuredLoans,
) {
    /**
     * Requires that [actor] may approve [act]: somebody with no interest in the loan, whatever a
     * switch says, and another person than the proposer while [switch] is on. Returns whether
     * they approve their own.
     */
    fun requireApprover(
        actor: CreditRiskActor,
        act: ProposedAct,
        switch: MakerCheckerSwitch,
    ): Boolean {
        if (loans.hasInterest(actor.actorId, act.credit)) {
            deny(
                actor,
                act,
                CreditRiskErrors.INTEREST_IN_LOAN,
                "You have an interest in this loan, so somebody else decides.",
            )
        }
        val own = act.proposedBy == actor.actorId
        if (own && switches.requiresSecondPerson(actor.organisationId, switch)) {
            deny(
                actor,
                act,
                CreditRiskErrors.SELF_DECISION,
                "The person who proposed this may not decide on it.",
            )
        }
        return own
    }

    private fun deny(
        actor: CreditRiskActor,
        act: ProposedAct,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            CreditRiskAuditCommands.denied(act.action, actor.actorId, act.record, code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
