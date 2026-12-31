package com.finaxis.platform.lending.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.lending.domain.DecisionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records each successful act of the lending set-up in the transaction of the write: one audit
 * row and, for what configures the module, its changes in the change log (ADR 0060 D9). A new row
 * adds one entry for each column, and a decision modifies the status. A rejection's reason is
 * never recorded. The insider register is about people and not a configuration, so its services
 * write the audit row only.
 */
@Component
class LendingChangeRecorder(
    private val auditService: AuditService,
    private val recorder: ConfigurationChangeRecorder,
) {
    /** By [action], [record] of [table], which nobody has to decide on, was created. */
    fun created(
        action: String,
        actorId: UUID,
        record: CreatedRecord,
        table: String,
        columns: Map<String, Any?>,
    ) {
        auditService.record(LendingAuditCommands.created(action, actorId, record))
        write(actorId, record, table, added(columns))
    }

    /** By [action], [record] of [table] was proposed with [columns]. */
    fun proposed(
        action: String,
        actorId: UUID,
        record: DecidedRecord,
        table: String,
        columns: Map<String, Any?>,
    ) {
        auditService.record(LendingAuditCommands.about(action, actorId, record))
        write(
            actorId,
            record,
            table,
            added(columns + (STATUS to record.decision.status)),
        )
    }

    /** By [action], [record], which waited, was decided on; an approval names its approver. */
    fun decided(
        action: String,
        actorId: UUID,
        record: DecidedRecord,
        table: String,
    ) {
        val decision = record.decision
        auditService.record(
            LendingAuditCommands.about(action, actorId, record, decision.selfApproved),
        )
        write(
            actorId,
            record,
            table,
            listOf(ColumnChange.modified(STATUS, DecisionStatus.PENDING, decision.status)),
            approvedBy = actorId.takeIf { decision.status == DecisionStatus.APPROVED },
        )
    }

    /** An approval of [actorId] put a later one in the place of [record]. */
    fun superseded(
        actorId: UUID,
        record: DecidedRecord,
        table: String,
        alsoChanged: List<ColumnChange> = emptyList(),
    ) {
        val status = ColumnChange.modified(STATUS, DecisionStatus.APPROVED, record.decision.status)
        write(actorId, record, table, alsoChanged + status, approvedBy = actorId)
    }

    private fun added(columns: Map<String, Any?>): List<ColumnChange> =
        columns
            .filterValues { it != null }
            .map { (column, value) -> ColumnChange.added(column, value) }

    private fun write(
        actorId: UUID,
        record: CreatedRecord,
        table: String,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = record.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = record.resourceType,
                entityId = record.id,
                tableAffected = table,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "lending"
        const val STATUS = "status"
    }
}
