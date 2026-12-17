package com.finaxis.platform.common.audit

import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

/** One row of `configuration_change` as a test reads it (#504); the JSON texts are kept raw. */
data class RecordedChange(
    val module: String,
    val entityType: String,
    val tableAffected: String,
    val columnAffected: String,
    val changeKind: String,
    /** `old_value::text`: SQL NULL is null, a JSON null is the text `null`. */
    val oldJson: String?,
    val newJson: String?,
    /** `old_value #>> '{}'`: a scalar's text. */
    val oldText: String?,
    val newText: String?,
    val valueMasked: Boolean,
    val actorType: String,
    val actorUserId: UUID?,
    val approvedBy: UUID?,
    val requestId: String?,
    val occurredAt: OffsetDateTime,
)

/** Reads the change rows of one entity, oldest first, for the #504 tests. */
class ConfigurationChangeRows(
    private val dsl: DSLContext,
) {
    /** Returns the rows of [entityId] in [organisationId], ordered by id (monotonic). */
    fun forEntity(
        organisationId: UUID,
        entityId: UUID,
    ): List<RecordedChange> =
        dsl
            .fetch(
                """
                SELECT module, entity_type, table_affected, column_affected, change_kind,
                       old_value::text AS old_json, new_value::text AS new_json,
                       old_value #>> '{}' AS old_text, new_value #>> '{}' AS new_text,
                       value_masked, actor_type, actor_user_id, approved_by, request_id,
                       occurred_at
                FROM public.configuration_change
                WHERE organisation_id = ? AND entity_id = ?
                ORDER BY id
                """.trimIndent(),
                organisationId,
                entityId,
            ).map { row ->
                RecordedChange(
                    module = row.get("module", String::class.java),
                    entityType = row.get("entity_type", String::class.java),
                    tableAffected = row.get("table_affected", String::class.java),
                    columnAffected = row.get("column_affected", String::class.java),
                    changeKind = row.get("change_kind", String::class.java),
                    oldJson = row.get("old_json", String::class.java),
                    newJson = row.get("new_json", String::class.java),
                    oldText = row.get("old_text", String::class.java),
                    newText = row.get("new_text", String::class.java),
                    valueMasked = row.get("value_masked", Boolean::class.java),
                    actorType = row.get("actor_type", String::class.java),
                    actorUserId = row.get("actor_user_id", UUID::class.java),
                    approvedBy = row.get("approved_by", UUID::class.java),
                    requestId = row.get("request_id", String::class.java),
                    occurredAt = row.get("occurred_at", OffsetDateTime::class.java),
                )
            }
}
