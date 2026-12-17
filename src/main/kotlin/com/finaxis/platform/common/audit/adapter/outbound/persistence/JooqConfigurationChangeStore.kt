package com.finaxis.platform.common.audit.adapter.outbound.persistence

import com.finaxis.platform.common.audit.ConfigurationChangeEntry
import com.finaxis.platform.common.audit.ConfigurationChangeFilter
import com.finaxis.platform.common.audit.ConfigurationChangeKind
import com.finaxis.platform.common.audit.ConfigurationChangePage
import com.finaxis.platform.common.audit.ConfigurationChangeQueries
import com.finaxis.platform.common.audit.ConfigurationChangeStore
import com.finaxis.platform.common.audit.NewConfigurationChangeRow
import com.finaxis.platform.common.web.api.boundedPageOffset
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.time.ZoneOffset

/**
 * jOOQ adapter of the configuration change log (#504, ADR 0060 D9). Inserts every row of one
 * change in one multi-row statement through the application's own [DSLContext], so it joins the
 * caller's transaction. Each row takes the database's transaction time for both `occurred_at` and
 * `created_at` (ERD "the write's transaction time"), so one write's rows share it.
 */
@Repository
class JooqConfigurationChangeStore(
    private val dsl: DSLContext,
) : ConfigurationChangeStore,
    ConfigurationChangeQueries {
    /** Returns one bounded page of [filter]'s rows, newest first, with the count of all matches. */
    override fun search(filter: ConfigurationChangeFilter): ConfigurationChangePage {
        val condition = searchCondition(filter)
        val total = dsl.fetchCount(CONFIGURATION_CHANGE, condition).toLong()
        val offset =
            boundedPageOffset(filter.page, filter.size, total)
                ?: return ConfigurationChangePage(emptyList(), total)
        val items =
            dsl
                .selectFrom(CONFIGURATION_CHANGE)
                .where(condition)
                .orderBy(CONFIGURATION_CHANGE.OCCURRED_AT.desc(), CONFIGURATION_CHANGE.ID.desc())
                .limit(filter.size)
                .offset(offset)
                .fetch(::toEntry)
        return ConfigurationChangePage(items, total)
    }

    /** Every filter ANDed onto the organisation, which is always applied. */
    private fun searchCondition(filter: ConfigurationChangeFilter): Condition {
        var condition: Condition = CONFIGURATION_CHANGE.ORGANISATION_ID.eq(filter.organisationId)
        filter.occurredFrom?.let {
            condition =
                condition.and(CONFIGURATION_CHANGE.OCCURRED_AT.ge(it.atOffset(ZoneOffset.UTC)))
        }
        filter.occurredTo?.let {
            condition =
                condition.and(CONFIGURATION_CHANGE.OCCURRED_AT.lt(it.atOffset(ZoneOffset.UTC)))
        }
        filter.entityType?.let {
            condition =
                condition.and(
                    CONFIGURATION_CHANGE.ENTITY_TYPE.eq(it),
                )
        }
        filter.entityId?.let { condition = condition.and(CONFIGURATION_CHANGE.ENTITY_ID.eq(it)) }
        filter.actorUserId?.let {
            condition = condition.and(CONFIGURATION_CHANGE.ACTOR_USER_ID.eq(it))
        }
        return condition
    }

    private fun toEntry(record: Record): ConfigurationChangeEntry =
        ConfigurationChangeEntry(
            id = requireNotNull(record.get(CONFIGURATION_CHANGE.ID)),
            occurredAt = requireNotNull(record.get(CONFIGURATION_CHANGE.OCCURRED_AT)).toInstant(),
            actorType = requireNotNull(record.get(CONFIGURATION_CHANGE.ACTOR_TYPE)),
            actorUserId = record.get(CONFIGURATION_CHANGE.ACTOR_USER_ID),
            approvedBy = record.get(CONFIGURATION_CHANGE.APPROVED_BY),
            branchId = record.get(CONFIGURATION_CHANGE.BRANCH_ID),
            module = requireNotNull(record.get(CONFIGURATION_CHANGE.MODULE)),
            entityType = requireNotNull(record.get(CONFIGURATION_CHANGE.ENTITY_TYPE)),
            entityId = requireNotNull(record.get(CONFIGURATION_CHANGE.ENTITY_ID)),
            tableAffected = requireNotNull(record.get(CONFIGURATION_CHANGE.TABLE_AFFECTED)),
            columnAffected = requireNotNull(record.get(CONFIGURATION_CHANGE.COLUMN_AFFECTED)),
            changeKind =
                ConfigurationChangeKind.valueOf(
                    requireNotNull(record.get(CONFIGURATION_CHANGE.CHANGE_KIND)),
                ),
            oldValueJson = record.get(CONFIGURATION_CHANGE.OLD_VALUE)?.data(),
            newValueJson = record.get(CONFIGURATION_CHANGE.NEW_VALUE)?.data(),
            valueMasked = requireNotNull(record.get(CONFIGURATION_CHANGE.VALUE_MASKED)),
            requestId = record.get(CONFIGURATION_CHANGE.REQUEST_ID),
        )

    override fun insert(rows: List<NewConfigurationChangeRow>) {
        if (rows.isEmpty()) return
        val values =
            rows.map { row ->
                DSL.row(
                    DSL.`val`(row.organisationId, CONFIGURATION_CHANGE.ORGANISATION_ID),
                    DSL.`val`(row.actorType.name, CONFIGURATION_CHANGE.ACTOR_TYPE),
                    DSL.`val`(row.actorUserId, CONFIGURATION_CHANGE.ACTOR_USER_ID),
                    DSL.`val`(row.approvedBy, CONFIGURATION_CHANGE.APPROVED_BY),
                    DSL.`val`(row.branchId, CONFIGURATION_CHANGE.BRANCH_ID),
                    DSL.`val`(row.module, CONFIGURATION_CHANGE.MODULE),
                    DSL.`val`(row.entityType, CONFIGURATION_CHANGE.ENTITY_TYPE),
                    DSL.`val`(row.entityId, CONFIGURATION_CHANGE.ENTITY_ID),
                    DSL.`val`(row.tableAffected, CONFIGURATION_CHANGE.TABLE_AFFECTED),
                    DSL.`val`(row.columnAffected, CONFIGURATION_CHANGE.COLUMN_AFFECTED),
                    DSL.`val`(row.changeKind.name, CONFIGURATION_CHANGE.CHANGE_KIND),
                    jsonValue(row.oldValueJson, CONFIGURATION_CHANGE.OLD_VALUE),
                    jsonValue(row.newValueJson, CONFIGURATION_CHANGE.NEW_VALUE),
                    DSL.`val`(row.valueMasked, CONFIGURATION_CHANGE.VALUE_MASKED),
                    DSL.currentOffsetDateTime(),
                    DSL.`val`(row.requestId, CONFIGURATION_CHANGE.REQUEST_ID),
                    DSL.currentOffsetDateTime(),
                )
            }
        dsl
            .insertInto(
                CONFIGURATION_CHANGE,
                CONFIGURATION_CHANGE.ORGANISATION_ID,
                CONFIGURATION_CHANGE.ACTOR_TYPE,
                CONFIGURATION_CHANGE.ACTOR_USER_ID,
                CONFIGURATION_CHANGE.APPROVED_BY,
                CONFIGURATION_CHANGE.BRANCH_ID,
                CONFIGURATION_CHANGE.MODULE,
                CONFIGURATION_CHANGE.ENTITY_TYPE,
                CONFIGURATION_CHANGE.ENTITY_ID,
                CONFIGURATION_CHANGE.TABLE_AFFECTED,
                CONFIGURATION_CHANGE.COLUMN_AFFECTED,
                CONFIGURATION_CHANGE.CHANGE_KIND,
                CONFIGURATION_CHANGE.OLD_VALUE,
                CONFIGURATION_CHANGE.NEW_VALUE,
                CONFIGURATION_CHANGE.VALUE_MASKED,
                CONFIGURATION_CHANGE.OCCURRED_AT,
                CONFIGURATION_CHANGE.REQUEST_ID,
                CONFIGURATION_CHANGE.CREATED_AT,
            ).valuesOfRows(values)
            .execute()
    }

    /** A JSONB value typed for [field]; SQL NULL for an absent side. */
    private fun jsonValue(
        json: String?,
        field: Field<JSONB?>,
    ) = DSL.`val`(json?.let(JSONB::valueOf), field)
}
