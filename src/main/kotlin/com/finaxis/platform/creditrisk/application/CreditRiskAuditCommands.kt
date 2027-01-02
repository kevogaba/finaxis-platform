package com.finaxis.platform.creditrisk.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import java.util.UUID

/** Something of credit risk that an audit row is about. */
interface AuditedRecord {
    /** Its id. */
    val id: UUID

    /** Its tenant. */
    val organisationId: UUID

    /** What an audit row calls it. */
    val resourceType: String

    /** What an audit row says about it: ids, names of enumerations, dates and counts only. */
    fun auditFacts(): Map<String, Any>
}

/**
 * The one place the credit risk module builds an audit command, so no row holds an amount or typed
 * text (ADR 0007): there is no `reason`, `before` or `after`.
 * `CreditRiskAuditFreeTextRuleTests` makes this the only way in.
 */
object CreditRiskAuditCommands {
    /** An act on [record] that succeeded; marked when its proposer approved it themselves. */
    fun done(
        action: String,
        actorId: UUID,
        record: AuditedRecord,
        selfApproved: Boolean = false,
    ): AuditCommand =
        on(
            action,
            actorId,
            record,
            if (selfApproved) mapOf("selfApproved" to true) else emptyMap(),
            AuditOutcome.SUCCESS,
        )

    /** An act on [record] that was refused with [refusalCode]. */
    fun denied(
        action: String,
        actorId: UUID,
        record: AuditedRecord,
        refusalCode: String,
    ): AuditCommand =
        on(action, actorId, record, mapOf("refusalCode" to refusalCode), AuditOutcome.DENIED)

    private fun on(
        action: String,
        actorId: UUID,
        record: AuditedRecord,
        more: Map<String, Any>,
        outcome: AuditOutcome,
    ): AuditCommand =
        AuditCommand(
            actorType = if (SystemActor.isSystemActor(actorId)) "SYSTEM" else "USER",
            actorId = actorId.toString(),
            tenantId = record.organisationId.toString(),
            action = action,
            resourceType = record.resourceType,
            resourceId = record.id.toString(),
            outcome = outcome,
            severity = AuditSeverity.HIGH,
            metadata = record.auditFacts() + more,
        )
}
