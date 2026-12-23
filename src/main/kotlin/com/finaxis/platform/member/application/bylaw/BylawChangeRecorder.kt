package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.member.domain.BylawStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records the by-law changes in the change log (ADR 0060 D9, #534), in the transaction of the
 * write: a proposal adds its start, its status and one row per parameter key; a later act
 * modifies the status, and a supersession also the predecessor's end. An approval's rows carry the
 * approver. A rejection's reason is never recorded.
 */
@Component
class BylawChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A new proposal. */
    fun proposed(
        actorId: UUID,
        version: BylawPolicyVersion,
    ) {
        record(
            actorId,
            version,
            VERSION_TABLE,
            listOf(
                ColumnChange.added(EFFECTIVE_FROM, version.effectiveFrom),
                ColumnChange.added(STATUS, version.status),
            ),
        )
        record(
            actorId,
            version,
            PARAMETER_TABLE,
            version.parameters.map { (key, value) -> ColumnChange.added(key.key, value) },
        )
    }

    /** The status of [version] moved from [from]; [approvedBy] only on an approval. */
    fun statusChanged(
        actorId: UUID,
        from: BylawStatus,
        version: BylawPolicyVersion,
        approvedBy: UUID? = null,
    ) {
        record(
            actorId,
            version,
            VERSION_TABLE,
            listOf(ColumnChange.modified(STATUS, from, version.status)),
            approvedBy,
        )
    }

    /** [before] was closed by its approved successor. */
    fun superseded(
        actorId: UUID,
        before: BylawPolicyVersion,
        after: BylawPolicyVersion,
    ) {
        record(
            actorId,
            after,
            VERSION_TABLE,
            listOf(
                ColumnChange.modified(EFFECTIVE_TO, before.effectiveTo, after.effectiveTo),
                ColumnChange.modified(STATUS, before.status, after.status),
            ),
            actorId,
        )
    }

    private fun record(
        actorId: UUID,
        version: BylawPolicyVersion,
        table: String,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = version.organisationId,
                actorId = actorId,
                module = "member",
                entityType = "BYLAW_POLICY_VERSION",
                entityId = version.id,
                tableAffected = table,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val VERSION_TABLE = "bylaw_policy_version"
        const val PARAMETER_TABLE = "bylaw_parameter"
        const val EFFECTIVE_FROM = "effective_from"
        const val EFFECTIVE_TO = "effective_to"
        const val STATUS = "status"
    }
}
