package com.finaxis.platform.lending.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import java.util.UUID

/**
 * The one place the lending module builds an audit command, so no row holds an amount or typed
 * text (ADR 0007): there is no `reason`, `before` or `after`, and the facts are ids, enumeration
 * names, dates and counts. `LendingAuditFreeTextRuleTests` makes this the only way in.
 */
object LendingAuditCommands {
    /**
     * An act on [record]. It succeeded unless [refusalCode] says why not; it is marked when the
     * person approved their own proposal.
     */
    fun about(
        action: String,
        actorId: UUID,
        record: DecidedRecord,
        selfApproved: Boolean = false,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = record.organisationId.toString(),
            action = action,
            resourceType = record.resourceType,
            resourceId = record.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    putAll(record.auditFacts())
                    put("status", record.decision.status.name)
                    if (selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** The creation of [resource], an act nobody has to decide on; [more] adds its facts. */
    fun created(
        action: String,
        actorId: UUID,
        resource: CreatedRecord,
        more: Map<String, Any> = emptyMap(),
    ): AuditCommand = on(action, actorId, resource, more, AuditOutcome.SUCCESS)

    /** An act on [resource] that was refused with [refusalCode]. */
    fun denied(
        action: String,
        actorId: UUID,
        resource: CreatedRecord,
        refusalCode: String,
        more: Map<String, Any> = emptyMap(),
    ): AuditCommand =
        on(
            action,
            actorId,
            resource,
            more + ("refusalCode" to refusalCode),
            AuditOutcome.DENIED,
        )

    private fun on(
        action: String,
        actorId: UUID,
        resource: CreatedRecord,
        more: Map<String, Any>,
        outcome: AuditOutcome,
    ): AuditCommand =
        AuditCommand(
            actorType =
                if (SystemActor.isSystemActor(actorId)) ACTOR_TYPE_SYSTEM else ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = resource.organisationId.toString(),
            action = action,
            resourceType = resource.resourceType,
            resourceId = resource.id.toString(),
            outcome = outcome,
            severity = AuditSeverity.HIGH,
            metadata = resource.auditFacts() + more,
        )

    private const val ACTOR_TYPE_USER = "USER"
    private const val ACTOR_TYPE_SYSTEM = "SYSTEM"
}
