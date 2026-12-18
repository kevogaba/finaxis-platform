package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.regulatory.application.catalog.CitedValue
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind
import com.finaxis.platform.regulatory.application.catalog.ParameterDifference
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes the configuration change rows of the pack-version acts (#509, decision O; ADR 0060 W4 and
 * Q4; ERD "Writing a change row").
 *
 * Global configuration is recorded under [PlatformOrganisation.ID] (Q4). One row is written per
 * table per act: the version's own columns to `regulatory_pack_version`, and each changed key to
 * `regulatory_parameter` with the key as the column and the cited value (type, value, citation) as
 * the side. Values are converted by [JsonValues.citedValue] before the recorder sees them, so the
 * change log holds plain values, never canonical JSON text.
 *
 * Every write joins the caller's transaction through [ConfigurationChangeRecorder] (`MANDATORY`).
 */
@Component
class PackVersionChangeRows(
    private val recorder: ConfigurationChangeRecorder,
) {
    /**
     * Records the modifications of the version's own columns (`status`, `content_digest`, ...). An
     * empty list writes nothing. [approvedBy] is set on an approval's rows.
     */
    fun versionColumns(
        actorId: UUID,
        versionId: UUID,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        if (columns.isEmpty()) return
        record(actorId, versionId, TABLE_VERSION, columns, approvedBy)
    }

    /**
     * Records each parameter [differences] holds as one change: an addition, a removal or a
     * modification of the key's cited value. An empty list writes nothing.
     */
    fun parameters(
        actorId: UUID,
        versionId: UUID,
        differences: List<ParameterDifference>,
        approvedBy: UUID? = null,
    ) {
        if (differences.isEmpty()) return
        record(actorId, versionId, TABLE_PARAMETER, differences.map(::columnOf), approvedBy)
    }

    private fun columnOf(difference: ParameterDifference): ColumnChange {
        val before = difference.before?.let(::cited)
        val after = difference.after?.let(::cited)
        return when (difference.kind) {
            ParameterChangeKind.ADDED -> {
                ColumnChange.added(difference.parameterKey, after)
            }

            ParameterChangeKind.REMOVED -> {
                ColumnChange.deleted(difference.parameterKey, before)
            }

            ParameterChangeKind.CHANGED -> {
                ColumnChange.modified(difference.parameterKey, before, after)
            }
        }
    }

    private fun cited(value: CitedValue): Map<String, Any?> =
        JsonValues.citedValue(value.valueType, value.canonicalValueJson, value.sourceCitation)

    private fun record(
        actorId: UUID,
        versionId: UUID,
        table: String,
        columns: List<ColumnChange>,
        approvedBy: UUID?,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = PlatformOrganisation.ID,
                actorId = actorId,
                module = MODULE,
                entityType = RegulatoryPackVersion.AGGREGATE_TYPE,
                entityId = versionId,
                tableAffected = table,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "regulatory"
        const val TABLE_VERSION = "regulatory_pack_version"
        const val TABLE_PARAMETER = "regulatory_parameter"
    }
}

/**
 * The change of a version's `status` column from [from] to [to] (#509, decision O). Every act that
 * moves a version writes it the same way, so the change row names the column and the two states.
 */
internal fun statusColumn(
    from: RegulatoryPackVersionStatus,
    to: RegulatoryPackVersionStatus,
): ColumnChange = ColumnChange.modified("status", from.name, to.name)
