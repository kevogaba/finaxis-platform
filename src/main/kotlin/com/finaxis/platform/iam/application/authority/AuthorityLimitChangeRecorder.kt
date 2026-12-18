package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records the authority limit's configuration changes in the change log (#504, ADR 0060 D9, W4;
 * #508 decision O). A proposal is one `ADD` row per recorded column: the subject, the class, the
 * currency, the amount, the window and the status. Every later act is a `MODIFY` of the status,
 * and a supersession also a `MODIFY` of the predecessor's `effective_to`. An approval's rows carry
 * the approver in `approved_by`. A reason is never recorded.
 *
 * Every call joins the caller's transaction through [ConfigurationChangeRecorder], so a row
 * commits or rolls back with the act it describes.
 */
@Component
class AuthorityLimitChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records a new proposal: each of its recorded columns is an addition. */
    fun proposed(
        actorId: UUID,
        limit: AuthorityLimit,
    ) {
        val columns =
            buildList {
                add(ColumnChange.added(SUBJECT_TYPE_COLUMN, limit.subjectType))
                when (limit.subjectType) {
                    AuthoritySubjectType.ROLE -> add(ColumnChange.added(ROLE_COLUMN, limit.roleId))
                    AuthoritySubjectType.USER -> add(ColumnChange.added(USER_COLUMN, limit.userId))
                }
                add(ColumnChange.added(OPERATION_CLASS_COLUMN, limit.operationClass))
                add(ColumnChange.added(CURRENCY_COLUMN, limit.currencyCode))
                add(ColumnChange.added(MAX_AMOUNT_COLUMN, limit.maxAmount))
                add(ColumnChange.added(EFFECTIVE_FROM_COLUMN, limit.effectiveFrom))
                limit.effectiveTo?.let { add(ColumnChange.added(EFFECTIVE_TO_COLUMN, it)) }
                add(ColumnChange.added(STATUS_COLUMN, limit.status))
            }
        record(actorId = actorId, limit = limit, columns = columns, approvedBy = null)
    }

    /**
     * Records a limit's status moving from [from] to its status in [limit]. [approvedBy] is the
     * approving actor on an approval and null on every other act.
     */
    fun statusChanged(
        actorId: UUID,
        from: AuthorityLimitStatus,
        limit: AuthorityLimit,
        approvedBy: UUID?,
    ) {
        record(
            actorId = actorId,
            limit = limit,
            columns = listOf(ColumnChange.modified(STATUS_COLUMN, from, limit.status)),
            approvedBy = approvedBy,
        )
    }

    /**
     * Records the supersession of [before] by its approved successor: the predecessor's window
     * end and its status, each as a modification, approved by [actorId].
     */
    fun superseded(
        actorId: UUID,
        before: AuthorityLimit,
        after: AuthorityLimit,
    ) {
        val columns =
            listOfNotNull(
                ColumnChange.diff(EFFECTIVE_TO_COLUMN, before.effectiveTo, after.effectiveTo),
                ColumnChange.modified(STATUS_COLUMN, before.status, after.status),
            )
        record(actorId = actorId, limit = after, columns = columns, approvedBy = actorId)
    }

    private fun record(
        actorId: UUID,
        limit: AuthorityLimit,
        columns: List<ColumnChange>,
        approvedBy: UUID?,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = limit.organisationId,
                actorId = actorId,
                module = CONFIGURATION_MODULE,
                entityType = LIMIT_ENTITY,
                entityId = limit.id,
                tableAffected = LIMIT_TABLE,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val CONFIGURATION_MODULE = "iam"
        const val LIMIT_ENTITY = "AUTHORITY_LIMIT"
        const val LIMIT_TABLE = "authority_limit"
        const val SUBJECT_TYPE_COLUMN = "subject_type"
        const val ROLE_COLUMN = "role_id"
        const val USER_COLUMN = "user_id"
        const val OPERATION_CLASS_COLUMN = "operation_class"
        const val CURRENCY_COLUMN = "currency_code"
        const val MAX_AMOUNT_COLUMN = "max_amount"
        const val EFFECTIVE_FROM_COLUMN = "effective_from"
        const val EFFECTIVE_TO_COLUMN = "effective_to"
        const val STATUS_COLUMN = "status"
    }
}
