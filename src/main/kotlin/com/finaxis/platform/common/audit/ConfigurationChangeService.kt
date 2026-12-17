package com.finaxis.platform.common.audit

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.persistence.SystemActor
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * The recorder of ADR 0060 D9 and W4 (#504). It turns a [ConfigurationChange] into one
 * `configuration_change` row per column and hands them to the store. `MANDATORY` propagation
 * makes a call outside a transaction fail before anything is written, so a change row can never
 * commit apart from the write it describes.
 */
@Service
class ConfigurationChangeService(
    private val store: ConfigurationChangeStore,
    private val objectMapper: ObjectMapper,
) : ConfigurationChangeRecorder {
    /**
     * Records one row per column of [change] in the caller's transaction. A change with no
     * columns returns without touching the store. A name that is not a plain identifier is refused
     * before any insert, and a sensitive value is masked on every present side before it is
     * serialised.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun record(change: ConfigurationChange) {
        if (change.columns.isEmpty()) return
        requireIdentifier("module", change.module)
        requireIdentifier("entityType", change.entityType)
        requireIdentifier("tableAffected", change.tableAffected)
        change.columns.forEach { requireIdentifier("column", it.column) }

        val actor = change.actorId
        val system = actor == null || SystemActor.isSystemActor(actor)
        val actorType =
            if (system) ConfigurationChangeActorType.SYSTEM else ConfigurationChangeActorType.USER
        val actorUserId = if (system) null else actor
        val requestId = RequestContexts.current()?.correlation?.requestId

        store.insert(
            change.columns.map { column ->
                NewConfigurationChangeRow(
                    organisationId = change.organisationId,
                    actorType = actorType,
                    actorUserId = actorUserId,
                    approvedBy = change.approvedBy,
                    branchId = change.branchId,
                    module = change.module,
                    entityType = change.entityType,
                    entityId = change.entityId,
                    tableAffected = change.tableAffected,
                    columnAffected = column.column,
                    changeKind = column.kind,
                    oldValueJson =
                        sideJson(column.kind != ConfigurationChangeKind.ADD, column.oldValue),
                    newValueJson =
                        sideJson(column.kind != ConfigurationChangeKind.DELETE, column.newValue),
                    valueMasked = column.sensitive,
                    requestId = requestId,
                )
            },
        )
    }

    /**
     * The JSON of one side, or `null` when the side is absent. A sensitive column's value is
     * already the mask ([ColumnChange]), so the raw value is never serialised; a JSON null is the
     * text `null`.
     */
    private fun sideJson(
        present: Boolean,
        value: Any?,
    ): String? = if (present) objectMapper.writeValueAsString(value) else null

    private fun requireIdentifier(
        field: String,
        value: String,
    ) {
        require(IDENTIFIER.matches(value)) { "Not an identifier: $field" }
    }

    private companion object {
        val IDENTIFIER = Regex("^[A-Za-z][A-Za-z0-9_.]{0,127}$")
    }
}
