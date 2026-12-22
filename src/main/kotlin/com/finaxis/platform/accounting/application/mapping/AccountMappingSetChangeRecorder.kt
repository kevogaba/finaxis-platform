package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records account-mapping-set creation, draft amendment and lifecycle transitions in the
 * configuration change log (#518, ADR 0060 D9, ADR 0061; the posting-rule recorder's shape).
 *
 * The set's own columns go to `gl_account_mapping_set`; its mappings are one `mappings` row in
 * `gl_account_mapping`, a list of `{account_role, gl_account_id}` in role order, because a mapping
 * has no identity of its own and a draft replaces them all. `approved_by` is set only on an
 * approval. Every call joins the caller's transaction through [ConfigurationChangeRecorder], so a
 * row commits or rolls back with the write it describes.
 */
@Component
class AccountMappingSetChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records the set's stored columns and its mappings, all as added. */
    fun created(
        actorId: UUID,
        set: AccountMappingSet,
        mappings: List<AccountMapping>,
    ) {
        record(
            organisationId = set.organisationId,
            entityId = set.id,
            table = SET_TABLE,
            actorId = actorId,
            columns =
                listOfNotNull(
                    ColumnChange.added("code", set.code),
                    ColumnChange.added("name", set.name),
                    set.description?.let { ColumnChange.added("description", it) },
                    ColumnChange.added("status", set.status.name),
                ),
        )
        record(
            organisationId = set.organisationId,
            entityId = set.id,
            table = MAPPING_TABLE,
            actorId = actorId,
            columns = listOf(ColumnChange.added(MAPPINGS_COLUMN, mappingsValue(mappings))),
        )
    }

    /** Records the columns and the mappings that a draft amendment changed. */
    fun amended(
        actorId: UUID,
        before: AccountMappingSet,
        after: AccountMappingSet,
        beforeMappings: List<AccountMapping>,
        afterMappings: List<AccountMapping>,
    ) {
        record(
            organisationId = after.organisationId,
            entityId = after.id,
            table = SET_TABLE,
            actorId = actorId,
            columns =
                listOfNotNull(
                    ColumnChange.diff("name", before.name, after.name),
                    ColumnChange.diff("description", before.description, after.description),
                ),
        )
        record(
            organisationId = after.organisationId,
            entityId = after.id,
            table = MAPPING_TABLE,
            actorId = actorId,
            columns =
                listOfNotNull(
                    ColumnChange.diff(
                        MAPPINGS_COLUMN,
                        mappingsValue(beforeMappings),
                        mappingsValue(afterMappings),
                    ),
                ),
        )
    }

    /**
     * Records a lifecycle transition as the status change it made. [approvedBy] is set on an
     * approval only.
     */
    fun transitioned(
        actorId: UUID,
        before: AccountMappingSet,
        after: AccountMappingSet,
        approvedBy: UUID?,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = after.organisationId,
                actorId = actorId,
                module = ACCOUNTING_MODULE,
                entityType = ENTITY,
                entityId = after.id,
                tableAffected = SET_TABLE,
                columns =
                    listOfNotNull(
                        ColumnChange.diff("status", before.status.name, after.status.name),
                    ),
                approvedBy = approvedBy,
            ),
        )
    }

    /** The mappings as the change log stores them: role order, the role and account per row. */
    private fun mappingsValue(mappings: List<AccountMapping>): List<Map<String, Any?>> =
        mappings.sortedBy { it.role.ordinal }.map { mapping ->
            linkedMapOf(
                "account_role" to mapping.role.name,
                "gl_account_id" to mapping.glAccountId,
            )
        }

    private fun record(
        organisationId: UUID,
        entityId: UUID,
        table: String,
        actorId: UUID,
        columns: List<ColumnChange>,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = organisationId,
                actorId = actorId,
                module = ACCOUNTING_MODULE,
                entityType = ENTITY,
                entityId = entityId,
                tableAffected = table,
                columns = columns,
                approvedBy = null,
            ),
        )
    }

    private companion object {
        const val ACCOUNTING_MODULE = "accounting"
        const val ENTITY = "ACCOUNT_MAPPING_SET"
        const val SET_TABLE = "gl_account_mapping_set"
        const val MAPPING_TABLE = "gl_account_mapping"
        const val MAPPINGS_COLUMN = "mappings"
    }
}
