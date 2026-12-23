package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.appropriation.NewAppropriation
import com.finaxis.platform.accounting.application.appropriation.SurplusAppropriationStore
import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.jooq.tables.records.SurplusAppropriationRecord
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The jOOQ store of surplus appropriations and their lines (#524, `V74`). Every statement is
 * tenant-scoped; [update] is a compare-and-set on `row_version`, and [lock] is `FOR UPDATE`.
 */
@Repository
class JooqSurplusAppropriationStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : SurplusAppropriationStore {
    override fun create(appropriation: NewAppropriation): SurplusAppropriation {
        val now = OffsetDateTime.now(clock)
        val record =
            dsl
                .insertInto(SURPLUS_APPROPRIATION)
                .set(SURPLUS_APPROPRIATION.ORGANISATION_ID, appropriation.organisationId)
                .set(SURPLUS_APPROPRIATION.YEAR_END_DATE, appropriation.yearEndDate)
                .set(SURPLUS_APPROPRIATION.FISCAL_YEAR_ID, appropriation.fiscalYearId)
                .set(SURPLUS_APPROPRIATION.AGM_DATE, appropriation.agmDate)
                .set(SURPLUS_APPROPRIATION.POSTING_DATE, appropriation.postingDate)
                .set(SURPLUS_APPROPRIATION.SURPLUS_SOURCE, appropriation.surplusSource.name)
                .set(SURPLUS_APPROPRIATION.NET_SURPLUS, appropriation.netSurplus)
                .set(
                    SURPLUS_APPROPRIATION.FUNCTIONAL_CURRENCY_CODE,
                    appropriation.functionalCurrencyCode,
                ).set(SURPLUS_APPROPRIATION.NARRATIVE, appropriation.narrative)
                .set(SURPLUS_APPROPRIATION.STATUS, AppropriationStatus.DRAFT.name)
                .set(SURPLUS_APPROPRIATION.CREATED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_BY, appropriation.createdBy)
                .set(SURPLUS_APPROPRIATION.UPDATED_AT, now)
                .set(SURPLUS_APPROPRIATION.UPDATED_BY, appropriation.createdBy)
                .returning()
                .fetchOne()
        val created = requireNotNull(record) { "an insert returns its row" }
        insertLines(
            appropriation.organisationId,
            created.id.requireValue(),
            appropriation.lines,
            appropriation.createdBy,
        )
        return toAppropriation(created, appropriation.lines)
    }

    override fun find(
        organisationId: UUID,
        appropriationId: UUID,
    ): SurplusAppropriation? =
        dsl
            .selectFrom(SURPLUS_APPROPRIATION)
            .where(byId(organisationId, appropriationId))
            .fetchOne()
            ?.let { toAppropriation(it, linesOf(organisationId, appropriationId)) }

    override fun lock(
        organisationId: UUID,
        appropriationId: UUID,
    ): SurplusAppropriation? =
        dsl
            .selectFrom(SURPLUS_APPROPRIATION)
            .where(byId(organisationId, appropriationId))
            .forUpdate()
            .fetchOne()
            ?.let { toAppropriation(it, linesOf(organisationId, appropriationId)) }

    override fun list(
        organisationId: UUID,
        status: AppropriationStatus?,
        offset: Long,
        limit: Int,
    ): List<SurplusAppropriation> =
        dsl
            .selectFrom(SURPLUS_APPROPRIATION)
            .where(listCondition(organisationId, status))
            .orderBy(SURPLUS_APPROPRIATION.CREATED_AT.desc(), SURPLUS_APPROPRIATION.ID.desc())
            .offset(offset)
            .limit(limit)
            .fetch()
            .map { toAppropriation(it, emptyList()) }

    override fun count(
        organisationId: UUID,
        status: AppropriationStatus?,
    ): Long =
        dsl
            .selectCount()
            .from(SURPLUS_APPROPRIATION)
            .where(listCondition(organisationId, status))
            .fetchOne(0, Long::class.java)
            ?: 0L

    override fun update(
        appropriation: SurplusAppropriation,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(SURPLUS_APPROPRIATION)
            .set(SURPLUS_APPROPRIATION.YEAR_END_DATE, appropriation.yearEndDate)
            .set(SURPLUS_APPROPRIATION.FISCAL_YEAR_ID, appropriation.fiscalYearId)
            .set(SURPLUS_APPROPRIATION.AGM_DATE, appropriation.agmDate)
            .set(SURPLUS_APPROPRIATION.POSTING_DATE, appropriation.postingDate)
            .set(SURPLUS_APPROPRIATION.SURPLUS_SOURCE, appropriation.surplusSource.name)
            .set(SURPLUS_APPROPRIATION.NET_SURPLUS, appropriation.netSurplus)
            .set(SURPLUS_APPROPRIATION.MINIMUM_PERCENT, appropriation.minimumPercent)
            .set(SURPLUS_APPROPRIATION.PACK_VERSION_ID, appropriation.packVersionId)
            .set(SURPLUS_APPROPRIATION.NARRATIVE, appropriation.narrative)
            .set(SURPLUS_APPROPRIATION.STATUS, appropriation.status.name)
            .set(SURPLUS_APPROPRIATION.STATUS_REASON, appropriation.statusReason)
            .set(SURPLUS_APPROPRIATION.SUBMITTED_BY, appropriation.submittedBy)
            .set(SURPLUS_APPROPRIATION.SUBMITTED_AT, appropriation.submittedAt?.offset())
            .set(SURPLUS_APPROPRIATION.DECIDED_BY, appropriation.decidedBy)
            .set(SURPLUS_APPROPRIATION.DECIDED_AT, appropriation.decidedAt?.offset())
            .set(SURPLUS_APPROPRIATION.POSTING_REQUEST_ID, appropriation.postingRequestId)
            .set(SURPLUS_APPROPRIATION.REVERSED_BY, appropriation.reversedBy)
            .set(SURPLUS_APPROPRIATION.REVERSED_AT, appropriation.reversedAt?.offset())
            .set(
                SURPLUS_APPROPRIATION.REVERSAL_POSTING_REQUEST_ID,
                appropriation.reversalPostingRequestId,
            ).set(SURPLUS_APPROPRIATION.UPDATED_AT, OffsetDateTime.now(clock))
            .set(SURPLUS_APPROPRIATION.UPDATED_BY, actorId)
            .set(SURPLUS_APPROPRIATION.ROW_VERSION, SURPLUS_APPROPRIATION.ROW_VERSION.plus(1))
            .where(byId(appropriation.organisationId, appropriation.id))
            .and(SURPLUS_APPROPRIATION.ROW_VERSION.eq(appropriation.rowVersion))
            .execute() == 1

    override fun replaceLines(
        organisationId: UUID,
        appropriationId: UUID,
        lines: List<AppropriationLine>,
        actorId: UUID,
    ) {
        dsl
            .deleteFrom(SURPLUS_APPROPRIATION_LINE)
            .where(SURPLUS_APPROPRIATION_LINE.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID.eq(appropriationId))
            .execute()
        insertLines(organisationId, appropriationId, lines, actorId)
    }

    override fun postedYearEnds(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<LocalDate> =
        dsl
            .select(SURPLUS_APPROPRIATION.YEAR_END_DATE)
            .from(SURPLUS_APPROPRIATION)
            .where(SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION.YEAR_END_DATE.between(from, to))
            .and(SURPLUS_APPROPRIATION.STATUS.eq(AppropriationStatus.POSTED.name))
            .fetch(SURPLUS_APPROPRIATION.YEAR_END_DATE)
            .filterNotNull()

    private fun insertLines(
        organisationId: UUID,
        appropriationId: UUID,
        lines: List<AppropriationLine>,
        actorId: UUID,
    ) {
        val now = OffsetDateTime.now(clock)
        lines.forEach { line ->
            dsl
                .insertInto(SURPLUS_APPROPRIATION_LINE)
                .set(SURPLUS_APPROPRIATION_LINE.ORGANISATION_ID, organisationId)
                .set(SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID, appropriationId)
                .set(SURPLUS_APPROPRIATION_LINE.LINE_NUMBER, line.lineNumber)
                .set(SURPLUS_APPROPRIATION_LINE.KIND, line.kind.name)
                .set(SURPLUS_APPROPRIATION_LINE.GL_ACCOUNT_ID, line.accountId)
                .set(SURPLUS_APPROPRIATION_LINE.AMOUNT, line.amount)
                .set(SURPLUS_APPROPRIATION_LINE.CREATED_AT, now)
                .set(SURPLUS_APPROPRIATION_LINE.CREATED_BY, actorId)
                .set(SURPLUS_APPROPRIATION_LINE.UPDATED_AT, now)
                .set(SURPLUS_APPROPRIATION_LINE.UPDATED_BY, actorId)
                .execute()
        }
    }

    private fun linesOf(
        organisationId: UUID,
        appropriationId: UUID,
    ): List<AppropriationLine> =
        dsl
            .selectFrom(SURPLUS_APPROPRIATION_LINE)
            .where(SURPLUS_APPROPRIATION_LINE.ORGANISATION_ID.eq(organisationId))
            .and(SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID.eq(appropriationId))
            .orderBy(SURPLUS_APPROPRIATION_LINE.LINE_NUMBER.asc())
            .fetch()
            .map {
                AppropriationLine(
                    lineNumber = it.lineNumber.requireValue(),
                    kind = AppropriationLineKind.valueOf(it.kind.requireValue()),
                    accountId = it.glAccountId.requireValue(),
                    amount = it.amount.requireValue(),
                )
            }

    private fun byId(
        organisationId: UUID,
        appropriationId: UUID,
    ) = SURPLUS_APPROPRIATION.ORGANISATION_ID
        .eq(organisationId)
        .and(SURPLUS_APPROPRIATION.ID.eq(appropriationId))

    private fun listCondition(
        organisationId: UUID,
        status: AppropriationStatus?,
    ) = SURPLUS_APPROPRIATION.ORGANISATION_ID.eq(organisationId).and(
        status?.let { SURPLUS_APPROPRIATION.STATUS.eq(it.name) } ?: DSL.noCondition(),
    )

    private fun toAppropriation(
        row: SurplusAppropriationRecord,
        lines: List<AppropriationLine>,
    ): SurplusAppropriation =
        SurplusAppropriation(
            id = row.id.requireValue(),
            organisationId = row.organisationId.requireValue(),
            yearEndDate = row.yearEndDate.requireValue(),
            fiscalYearId = row.fiscalYearId,
            agmDate = row.agmDate.requireValue(),
            postingDate = row.postingDate.requireValue(),
            surplusSource = SurplusSource.valueOf(row.surplusSource.requireValue()),
            netSurplus = row.netSurplus.requireValue(),
            functionalCurrencyCode = row.functionalCurrencyCode.requireValue().trim(),
            minimumPercent = row.minimumPercent,
            packVersionId = row.packVersionId,
            narrative = row.narrative,
            status = AppropriationStatus.valueOf(row.status.requireValue()),
            statusReason = row.statusReason,
            createdBy = row.createdBy.requireValue(),
            submittedBy = row.submittedBy,
            submittedAt = row.submittedAt?.toInstant(),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt?.toInstant(),
            postingRequestId = row.postingRequestId,
            reversedBy = row.reversedBy,
            reversedAt = row.reversedAt?.toInstant(),
            reversalPostingRequestId = row.reversalPostingRequestId,
            rowVersion = row.rowVersion.requireValue(),
            lines = lines,
        )

    private fun Instant.offset(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
}
