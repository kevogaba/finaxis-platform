package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingAuditActions
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Writes the configuration change rows of a tenant's regulatory binding (#512, decision N; ADR 0060
 * W4 and D9), in the shape of #509's `PackVersionChangeRows`.
 *
 * The binding is tenant configuration, so each row is written under the tenant's organisation, with
 * module `regulatory`, table `organisation_regulatory_binding`, entity type
 * [RegulatoryBindingAuditActions.ENTITY_TYPE] and the binding's id. A row holds the columns that
 * changed and nothing else: the decision reason is never a change value (#509 decision E).
 *
 * Every call joins the caller's transaction through [ConfigurationChangeRecorder] (`MANDATORY`),
 * so a row commits or rolls back with the write it describes.
 */
@Component
class RegulatoryBindingChangeRows(
    private val recorder: ConfigurationChangeRecorder,
) {
    /**
     * Records a binding's insertion: `ADD` of its pack and status, and of each window date it was
     * inserted with (a change request names its date when it is requested).
     */
    fun added(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
    ) {
        val columns =
            buildList {
                add(ColumnChange.added(PACK_ID_COLUMN, binding.packId))
                add(ColumnChange.added(STATUS_COLUMN, binding.status))
                binding.effectiveFrom?.let { add(ColumnChange.added(EFFECTIVE_FROM_COLUMN, it)) }
                binding.effectiveTo?.let { add(ColumnChange.added(EFFECTIVE_TO_COLUMN, it)) }
            }
        record(actorId = actorId, binding = binding, columns = columns, approvedBy = null)
    }

    /**
     * Records the change of a binding from [before] to [after], the same row before and after an
     * act. The status is a `MODIFY`; a window date that was null is an `ADD` and one that changed
     * a `MODIFY`; an unchanged column writes nothing. [approvedBy] is set on an approval's and a
     * rejection's rows and null on a withdrawal.
     */
    fun transitioned(
        actorId: UUID,
        before: OrganisationRegulatoryBinding,
        after: OrganisationRegulatoryBinding,
        approvedBy: UUID?,
    ) {
        require(before.id == after.id) { SAME_BINDING }
        val columns =
            listOfNotNull(
                ColumnChange.diff(STATUS_COLUMN, before.status, after.status),
                startChange(before.effectiveFrom, after.effectiveFrom),
                ColumnChange.diff(EFFECTIVE_TO_COLUMN, before.effectiveTo, after.effectiveTo),
            )
        record(actorId = actorId, binding = after, columns = columns, approvedBy = approvedBy)
    }

    /**
     * The start date: unset and now set is an addition (the approval of an initial binding starts
     * it); any other difference is a modification. The end date is always a modification (ERD).
     */
    private fun startChange(
        before: LocalDate?,
        after: LocalDate?,
    ): ColumnChange? =
        if (before == null && after != null) {
            ColumnChange.added(EFFECTIVE_FROM_COLUMN, after)
        } else {
            ColumnChange.diff(EFFECTIVE_FROM_COLUMN, before, after)
        }

    private fun record(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        columns: List<ColumnChange>,
        approvedBy: UUID?,
    ) {
        if (columns.isEmpty()) return
        recorder.record(
            ConfigurationChange(
                organisationId = binding.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = RegulatoryBindingAuditActions.ENTITY_TYPE,
                entityId = binding.id,
                tableAffected = TABLE,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "regulatory"
        const val TABLE = "organisation_regulatory_binding"
        const val PACK_ID_COLUMN = "pack_id"
        const val STATUS_COLUMN = "status"
        const val EFFECTIVE_FROM_COLUMN = "effective_from"
        const val EFFECTIVE_TO_COLUMN = "effective_to"
        const val SAME_BINDING = "A change row compares two states of one binding."
    }
}
