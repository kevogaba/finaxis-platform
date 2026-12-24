package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records the employer register's changes in the change log (ADR 0060 D9, #540), in the
 * transaction of the write. An employer holds no personal data; a rejection's reason is never
 * recorded.
 */
@Component
class EmployerChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A new registration. */
    fun registered(
        actorId: UUID,
        employer: Employer,
    ) {
        record(
            actorId,
            employer,
            columns(employer).filter { it.second != null }.map { (name, value) ->
                ColumnChange.added(name, value)
            },
        )
    }

    /** What differs between [before] and [after]; [approvedBy] only on an approval. */
    fun changed(
        actorId: UUID,
        before: Employer,
        after: Employer,
        approvedBy: UUID? = null,
    ) {
        record(
            actorId,
            after,
            columns(before).zip(columns(after)).mapNotNull { (old, new) ->
                ColumnChange.diff(old.first, old.second, new.second, sensitive = false)
            },
            approvedBy,
        )
    }

    private fun columns(employer: Employer): List<Pair<String, Any?>> =
        listOf(
            "code" to employer.code,
            "name" to employer.name,
            "check_off_code" to employer.checkOffCode,
            "status" to employer.status,
            "proposed_name" to employer.proposedName,
            "proposed_check_off_code" to employer.proposedCheckOffCode,
            "proposed_status" to employer.proposedStatus,
        )

    private fun record(
        actorId: UUID,
        employer: Employer,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = employer.organisationId,
                actorId = actorId,
                module = "member",
                entityType = "EMPLOYER",
                entityId = employer.id,
                tableAffected = "employer",
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }
}
