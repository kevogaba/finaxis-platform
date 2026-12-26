package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApproval
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApprovalStore
import com.finaxis.platform.common.application.shownTo
import com.finaxis.platform.common.persistence.ActorRefLookup
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ADOPTION
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record7
import org.jooq.Select
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

private typealias PendingRow = Record7<String, UUID, String, UUID, OffsetDateTime, UUID, UUID>

/**
 * Reads the pending approvals as one `UNION ALL`, a branch for each type asked for. Every branch
 * goes through [pending], which holds the one rule of whose approvals they are, and both the page
 * and the counts read the same union, so they cannot disagree.
 */
@Component
class JooqPendingAccountingApprovalStore(
    private val dsl: DSLContext,
) : PendingAccountingApprovalStore {
    private val people = ActorRefLookup(dsl)

    /** Every type has a source: the store's test plants and reads one record of each. */
    private val sources: Map<AccountingApprovalType, Source> =
        mapOf(
            AccountingApprovalType.GL_ACCOUNT to glAccounts(),
            AccountingApprovalType.MANUAL_JOURNAL to manualJournals(),
            AccountingApprovalType.FISCAL_PERIOD_CLOSE to periodCloses(),
            AccountingApprovalType.POSTING_RULE_VERSION to ruleVersions(),
            AccountingApprovalType.EXCHANGE_RATE to rates(),
            AccountingApprovalType.EXCHANGE_RATE_TOLERANCE to tolerances(),
            AccountingApprovalType.ACCOUNT_MAPPING_SET to mappingSets(),
            AccountingApprovalType.OPENING_BALANCE to openings(),
            AccountingApprovalType.CHART_TEMPLATE_ADOPTION to adoptions(),
            AccountingApprovalType.SURPLUS_APPROPRIATION to appropriations(),
            AccountingApprovalType.BALANCE_WATCH_THRESHOLD to thresholds(),
        )

    override fun page(
        organisationId: UUID,
        actorId: UUID,
        types: Set<AccountingApprovalType>,
        offset: Long,
        limit: Int,
    ): List<PendingAccountingApproval> {
        val pending = union(organisationId, actorId, types)
        val rows =
            dsl
                .select(
                    TYPE,
                    RECORD_ID,
                    LABEL,
                    SUBMITTED_BY,
                    SUBMITTED_AT,
                    BRANCH_ID,
                    PARENT_RECORD_ID,
                ).from(pending)
                .orderBy(SUBMITTED_AT, TYPE, RECORD_ID)
                .limit(limit)
                .offset(offset)
                .fetch()
        val submitters = people.find(organisationId, rows.map { it.value4() })
        return rows.map { row ->
            PendingAccountingApproval(
                type = AccountingApprovalType.valueOf(row.value1()),
                recordId = row.value2(),
                parentRecordId = row.value7(),
                label = row.value3(),
                submittedBy = submitters[row.value4()].shownTo(platformCaller = false),
                submittedAt = row.value5().toInstant(),
                branchId = row.value6(),
            )
        }
    }

    override fun counts(
        organisationId: UUID,
        actorId: UUID,
        types: Set<AccountingApprovalType>,
    ): Map<AccountingApprovalType, Long> =
        dsl
            .select(TYPE, DSL.count())
            .from(union(organisationId, actorId, types))
            .groupBy(TYPE)
            .fetch()
            .associate { AccountingApprovalType.valueOf(it.value1()) to it.value2().toLong() }

    private fun union(
        organisationId: UUID,
        actorId: UUID,
        types: Set<AccountingApprovalType>,
    ): Table<PendingRow> =
        types
            .map { pending(it, sources.getValue(it), organisationId, actorId) }
            .reduce { all, next -> all.unionAll(next) }
            .asTable("pending")

    /** The rows of [source] awaiting someone other than their maker and their last submitter. */
    private fun pending(
        type: AccountingApprovalType,
        source: Source,
        organisationId: UUID,
        actorId: UUID,
    ): Select<PendingRow> {
        val submittedBy = source.submittedBy.coerce(UUID::class.java)
        return dsl
            .select(
                DSL.inline(type.name).`as`(TYPE),
                source.record.column("id", UUID::class.java).`as`(RECORD_ID),
                source.label.coerce(String::class.java).`as`(LABEL),
                submittedBy.`as`(SUBMITTED_BY),
                source.submittedAt.coerce(OffsetDateTime::class.java).`as`(SUBMITTED_AT),
                source.branchId.coerce(UUID::class.java).`as`(BRANCH_ID),
                source.parentId.coerce(UUID::class.java).`as`(PARENT_RECORD_ID),
            ).from(source.from)
            .where(source.record.column("organisation_id", UUID::class.java).eq(organisationId))
            .and(source.awaiting)
            .and(source.madeBy.coerce(UUID::class.java).isDistinctFrom(actorId))
            .and(submittedBy.isDistinctFrom(actorId))
    }

    private fun glAccounts() =
        logged(
            record = GL_ACCOUNT,
            log = GL_ACCOUNT_TRANSITION_LOG,
            label = words(GL_ACCOUNT.ACCOUNT_CODE, GL_ACCOUNT.ACCOUNT_NAME),
        )

    private fun manualJournals() =
        logged(
            record = MANUAL_JOURNAL,
            log = MANUAL_JOURNAL_TRANSITION_LOG,
            label = MANUAL_JOURNAL.TITLE,
        ).copy(branchId = MANUAL_JOURNAL.BRANCH_ID)

    private fun ruleVersions(): Source {
        val version = POSTING_RULE_VERSION
        val source =
            logged(
                record = version,
                log = POSTING_RULE_VERSION_TRANSITION_LOG,
                label = versioned(POSTING_RULE.RULE_CODE, version.VERSION_NUMBER),
            )
        return source.copy(
            parentId = version.POSTING_RULE_ID,
            from =
                source.from
                    .join(POSTING_RULE)
                    .on(POSTING_RULE.ORGANISATION_ID.eq(version.ORGANISATION_ID))
                    .and(POSTING_RULE.ID.eq(version.POSTING_RULE_ID)),
        )
    }

    private fun periodCloses(): Source {
        val request = FISCAL_PERIOD_CLOSE_REQUEST
        val period = ACCOUNTING_FISCAL_PERIOD
        val year = ACCOUNTING_FISCAL_YEAR
        return Source(
            record = request,
            from =
                request
                    .join(period)
                    .on(period.ORGANISATION_ID.eq(request.ORGANISATION_ID))
                    .and(period.ID.eq(request.FISCAL_PERIOD_ID))
                    .join(year)
                    .on(year.ORGANISATION_ID.eq(period.ORGANISATION_ID))
                    .and(year.ID.eq(period.FISCAL_YEAR_ID)),
            label = words(year.YEAR_CODE, period.PERIOD_NAME),
            awaiting = request.STATUS.eq(REQUESTED),
            madeBy = request.REQUESTED_BY,
            submittedBy = request.REQUESTED_BY,
            submittedAt = request.REQUESTED_AT,
            parentId = request.FISCAL_PERIOD_ID,
        )
    }

    private fun rates() =
        Source(
            record = EXCHANGE_RATE,
            from = EXCHANGE_RATE,
            label =
                words(
                    EXCHANGE_RATE.CURRENCY_CODE,
                    EXCHANGE_RATE.RATE_TYPE,
                    day(EXCHANGE_RATE.RATE_DATE),
                ),
            awaiting = EXCHANGE_RATE.STATUS.eq(REQUESTED),
            madeBy = EXCHANGE_RATE.PROPOSED_BY,
            submittedBy = EXCHANGE_RATE.PROPOSED_BY,
            submittedAt = EXCHANGE_RATE.PROPOSED_AT,
        )

    private fun tolerances() =
        Source(
            record = EXCHANGE_RATE_TOLERANCE,
            from = EXCHANGE_RATE_TOLERANCE,
            label =
                DSL.coalesce(
                    EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE.cast(SQLDataType.CLOB),
                    DSL.inline("Default"),
                ),
            awaiting = EXCHANGE_RATE_TOLERANCE.STATUS.eq(REQUESTED),
            madeBy = EXCHANGE_RATE_TOLERANCE.PROPOSED_BY,
            submittedBy = EXCHANGE_RATE_TOLERANCE.PROPOSED_BY,
            submittedAt = EXCHANGE_RATE_TOLERANCE.PROPOSED_AT,
        )

    private fun thresholds() =
        Source(
            record = BALANCE_WATCH_THRESHOLD,
            from = BALANCE_WATCH_THRESHOLD,
            label =
                DSL
                    .`when`(BALANCE_WATCH_THRESHOLD.WATCH_KIND.eq("SUSPENSE"), "Suspense")
                    .otherwise("Clearing"),
            awaiting = BALANCE_WATCH_THRESHOLD.STATUS.eq(REQUESTED),
            madeBy = BALANCE_WATCH_THRESHOLD.PROPOSED_BY,
            submittedBy = BALANCE_WATCH_THRESHOLD.PROPOSED_BY,
            submittedAt = BALANCE_WATCH_THRESHOLD.PROPOSED_AT,
        )

    private fun mappingSets() =
        Source(
            record = GL_ACCOUNT_MAPPING_SET,
            from = GL_ACCOUNT_MAPPING_SET,
            label = words(GL_ACCOUNT_MAPPING_SET.CODE, GL_ACCOUNT_MAPPING_SET.NAME),
            awaiting = GL_ACCOUNT_MAPPING_SET.STATUS.eq(SUBMITTED),
            madeBy = GL_ACCOUNT_MAPPING_SET.CREATED_BY,
            submittedBy = GL_ACCOUNT_MAPPING_SET.SUBMITTED_BY,
            submittedAt = GL_ACCOUNT_MAPPING_SET.SUBMITTED_AT,
        )

    private fun openings() =
        Source(
            record = OPENING_BALANCE_BATCH,
            from = OPENING_BALANCE_BATCH,
            label = day(OPENING_BALANCE_BATCH.OPENING_DATE),
            awaiting = OPENING_BALANCE_BATCH.STATUS.eq(SUBMITTED),
            madeBy = OPENING_BALANCE_BATCH.CREATED_BY,
            submittedBy = OPENING_BALANCE_BATCH.SUBMITTED_BY,
            submittedAt = OPENING_BALANCE_BATCH.SUBMITTED_AT,
        )

    private fun adoptions() =
        Source(
            record = CHART_TEMPLATE_ADOPTION,
            from =
                CHART_TEMPLATE_ADOPTION
                    .join(CHART_TEMPLATE)
                    .on(CHART_TEMPLATE.ID.eq(CHART_TEMPLATE_ADOPTION.CHART_TEMPLATE_ID)),
            label = versioned(CHART_TEMPLATE.CODE, CHART_TEMPLATE.VERSION_NUMBER),
            awaiting = CHART_TEMPLATE_ADOPTION.STATUS.eq(SUBMITTED),
            madeBy = CHART_TEMPLATE_ADOPTION.CREATED_BY,
            submittedBy = CHART_TEMPLATE_ADOPTION.SUBMITTED_BY,
            submittedAt = CHART_TEMPLATE_ADOPTION.SUBMITTED_AT,
        )

    private fun appropriations() =
        Source(
            record = SURPLUS_APPROPRIATION,
            from = SURPLUS_APPROPRIATION,
            label = day(SURPLUS_APPROPRIATION.YEAR_END_DATE),
            awaiting = SURPLUS_APPROPRIATION.STATUS.eq(SUBMITTED),
            madeBy = SURPLUS_APPROPRIATION.CREATED_BY,
            submittedBy = SURPLUS_APPROPRIATION.SUBMITTED_BY,
            submittedAt = SURPLUS_APPROPRIATION.SUBMITTED_AT,
        )

    /**
     * A record whose row does not say who submitted it: that is its transition log's latest
     * `SUBMIT`, which is what the approval itself reads. A pending record with no such row (only
     * imported or repaired data could hold one) cannot be approved, so it is not listed.
     */
    private fun logged(
        record: Table<*>,
        log: Table<*>,
        label: Field<String?>,
    ): Source {
        val submission =
            DSL
                .select(
                    log.column("created_by", UUID::class.java).`as`(SUBMITTED_BY),
                    log.column("created_at", OffsetDateTime::class.java).`as`(SUBMITTED_AT),
                ).from(log)
                .where(
                    log
                        .column("organisation_id", UUID::class.java)
                        .eq(record.column("organisation_id", UUID::class.java)),
                ).and(
                    log
                        .column("entity_id", UUID::class.java)
                        .eq(record.column("id", UUID::class.java)),
                ).and(log.column("transition_name", String::class.java).eq("SUBMIT"))
                .orderBy(
                    log.column("created_at", OffsetDateTime::class.java).desc(),
                    log.column("id", UUID::class.java).desc(),
                ).limit(1)
                .asTable("submission")
        return Source(
            record = record,
            from = record.crossJoin(DSL.lateral(submission)),
            label = label,
            awaiting = record.column("status", String::class.java).eq(SUBMITTED),
            madeBy = record.column("created_by", UUID::class.java),
            submittedBy = submission.column("submitted_by", UUID::class.java),
            submittedAt = submission.column("submitted_at", OffsetDateTime::class.java),
        )
    }

    /**
     * Where one type's pending records are, who is behind them and what to call them. [parentId] is
     * the record whose page shows them, for a type that has no page of its own.
     */
    private data class Source(
        val record: Table<*>,
        val from: Table<*>,
        val label: Field<String?>,
        val awaiting: Condition,
        val madeBy: Field<out UUID?>,
        val submittedBy: Field<out UUID?>,
        val submittedAt: Field<out OffsetDateTime?>,
        val branchId: Field<UUID?> = DSL.inline(null, SQLDataType.UUID),
        val parentId: Field<UUID?> = DSL.inline(null, SQLDataType.UUID),
    )

    private companion object {
        /** The status of a record submitted for approval. */
        const val SUBMITTED = "PENDING_APPROVAL"

        /** The status of a proposal or a request. */
        const val REQUESTED = "PENDING"

        val TYPE: Field<String> = DSL.field(DSL.name("type"), String::class.java)
        val RECORD_ID: Field<UUID> = DSL.field(DSL.name("record_id"), UUID::class.java)
        val LABEL: Field<String> = DSL.field(DSL.name("label"), String::class.java)
        val SUBMITTED_BY: Field<UUID> = DSL.field(DSL.name("submitted_by"), UUID::class.java)
        val SUBMITTED_AT: Field<OffsetDateTime> =
            DSL.field(DSL.name("submitted_at"), OffsetDateTime::class.java)
        val BRANCH_ID: Field<UUID> = DSL.field(DSL.name("branch_id"), UUID::class.java)
        val PARENT_RECORD_ID: Field<UUID> =
            DSL.field(DSL.name("parent_record_id"), UUID::class.java)

        fun words(vararg parts: Field<*>): Field<String?> =
            parts
                .map { it.cast(SQLDataType.CLOB) }
                .reduce { all, next -> all.concat(DSL.inline(" ")).concat(next) }

        fun versioned(
            code: Field<*>,
            version: Field<*>,
        ): Field<String?> = words(code, DSL.inline("v").concat(version.cast(SQLDataType.CLOB)))

        /** A date as every accounting body spells one. */
        fun day(date: Field<*>): Field<String?> = DSL.toChar(date, "dd-mm-yyyy")
    }
}
