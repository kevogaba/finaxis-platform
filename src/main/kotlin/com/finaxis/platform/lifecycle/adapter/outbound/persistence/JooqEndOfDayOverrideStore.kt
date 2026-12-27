package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.web.api.boundedPageOffset
import com.finaxis.platform.jooq.tables.records.BusinessDateOverrideRecord
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE_OVERRIDE
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverride
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverridePage
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverrideStore
import com.finaxis.platform.lifecycle.application.dayend.NewEndOfDayOverride
import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** The `business_date_override` adapter (`V124`, #582). */
@Component
class JooqEndOfDayOverrideStore(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : EndOfDayOverrideStore {
    override fun insert(override: NewEndOfDayOverride): EndOfDayOverride {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(BUSINESS_DATE_OVERRIDE)
            .set(BUSINESS_DATE_OVERRIDE.ORGANISATION_ID, override.organisationId)
            .set(BUSINESS_DATE_OVERRIDE.BUSINESS_DATE, override.businessDate)
            .set(
                BUSINESS_DATE_OVERRIDE.FAILED_CHECKS,
                JSONB.jsonb(objectMapper.writeValueAsString(override.failedChecks)),
            ).set(BUSINESS_DATE_OVERRIDE.REQUEST_REASON, override.reason)
            .set(BUSINESS_DATE_OVERRIDE.STATUS, EndOfDayOverrideStatus.PENDING.name)
            .set(BUSINESS_DATE_OVERRIDE.PROPOSED_BY, override.proposedBy)
            .set(BUSINESS_DATE_OVERRIDE.PROPOSED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.CREATED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.CREATED_BY, override.proposedBy)
            .set(BUSINESS_DATE_OVERRIDE.UPDATED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.UPDATED_BY, override.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toOverride)
    }

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ): EndOfDayOverride? =
        dsl
            .selectFrom(BUSINESS_DATE_OVERRIDE)
            .where(one(organisationId, id))
            .forUpdate()
            .fetchOne()
            ?.let(::toOverride)

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ): EndOfDayOverride? =
        dsl
            .selectFrom(BUSINESS_DATE_OVERRIDE)
            .where(one(organisationId, id))
            .fetchOne()
            ?.let(::toOverride)

    override fun lockAuthorised(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<EndOfDayOverride> =
        dsl
            .selectFrom(BUSINESS_DATE_OVERRIDE)
            .where(BUSINESS_DATE_OVERRIDE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_DATE_OVERRIDE.BUSINESS_DATE.eq(businessDate))
            .and(
                BUSINESS_DATE_OVERRIDE.STATUS.`in`(
                    EndOfDayOverrideStatus.APPROVED.name,
                    EndOfDayOverrideStatus.USED.name,
                ),
            ).orderBy(BUSINESS_DATE_OVERRIDE.ID.desc())
            .forUpdate()
            .fetch()
            .map(::toOverride)

    override fun decide(
        override: EndOfDayOverride,
        status: EndOfDayOverrideStatus,
        decidedBy: UUID,
        reason: String?,
    ): EndOfDayOverride {
        val now = DSL.currentOffsetDateTime()
        val self =
            status == EndOfDayOverrideStatus.APPROVED && decidedBy == override.proposedBy
        return dsl
            .update(BUSINESS_DATE_OVERRIDE)
            .set(BUSINESS_DATE_OVERRIDE.STATUS, status.name)
            .set(BUSINESS_DATE_OVERRIDE.DECIDED_BY, decidedBy)
            .set(BUSINESS_DATE_OVERRIDE.DECIDED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.DECISION_REASON, reason)
            .set(BUSINESS_DATE_OVERRIDE.SELF_APPROVED, self)
            .set(BUSINESS_DATE_OVERRIDE.UPDATED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.UPDATED_BY, decidedBy)
            .set(BUSINESS_DATE_OVERRIDE.ROW_VERSION, BUSINESS_DATE_OVERRIDE.ROW_VERSION.plus(1))
            .where(one(override.organisationId, override.id))
            .and(BUSINESS_DATE_OVERRIDE.STATUS.eq(EndOfDayOverrideStatus.PENDING.name))
            .returning()
            .fetchSingle()
            .let(::toOverride)
    }

    override fun markUsed(
        override: EndOfDayOverride,
        usedBy: UUID,
    ) {
        val now = DSL.currentOffsetDateTime()
        val updated =
            dsl
                .update(BUSINESS_DATE_OVERRIDE)
                .set(BUSINESS_DATE_OVERRIDE.STATUS, EndOfDayOverrideStatus.USED.name)
                .set(BUSINESS_DATE_OVERRIDE.USED_AT, now)
                .set(BUSINESS_DATE_OVERRIDE.UPDATED_AT, now)
                .set(BUSINESS_DATE_OVERRIDE.UPDATED_BY, usedBy)
                .set(
                    BUSINESS_DATE_OVERRIDE.ROW_VERSION,
                    BUSINESS_DATE_OVERRIDE.ROW_VERSION.plus(1),
                ).where(one(override.organisationId, override.id))
                .and(BUSINESS_DATE_OVERRIDE.STATUS.eq(EndOfDayOverrideStatus.APPROVED.name))
                .execute()
        check(updated == 1) { "The override changed under its lock." }
    }

    override fun list(
        organisationId: UUID,
        status: EndOfDayOverrideStatus?,
        page: Int,
        size: Int,
    ): EndOfDayOverridePage {
        val own = BUSINESS_DATE_OVERRIDE.ORGANISATION_ID.eq(organisationId)
        val matching =
            if (status == null) own else own.and(BUSINESS_DATE_OVERRIDE.STATUS.eq(status.name))
        val total = dsl.fetchCount(BUSINESS_DATE_OVERRIDE, matching).toLong()
        val offset =
            boundedPageOffset(page, size, total)
                ?: return EndOfDayOverridePage(emptyList(), total)
        val items =
            dsl
                .selectFrom(BUSINESS_DATE_OVERRIDE)
                .where(matching)
                .orderBy(
                    BUSINESS_DATE_OVERRIDE.BUSINESS_DATE.desc(),
                    BUSINESS_DATE_OVERRIDE.ID.desc(),
                ).limit(size)
                .offset(offset)
                .fetch()
                .map(::toOverride)
        return EndOfDayOverridePage(items, total)
    }

    private fun one(
        organisationId: UUID,
        id: UUID,
    ): Condition =
        BUSINESS_DATE_OVERRIDE.ORGANISATION_ID
            .eq(organisationId)
            .and(BUSINESS_DATE_OVERRIDE.ID.eq(id))

    private fun toOverride(row: BusinessDateOverrideRecord) =
        EndOfDayOverride(
            id = requireNotNull(row.id),
            organisationId = requireNotNull(row.organisationId),
            businessDate = requireNotNull(row.businessDate),
            failedChecks =
                objectMapper
                    .readTree(requireNotNull(row.failedChecks).data())
                    .toList()
                    .map { it.asText() },
            status = EndOfDayOverrideStatus.valueOf(requireNotNull(row.status)),
            requestReason = requireNotNull(row.requestReason),
            proposedBy = requireNotNull(row.proposedBy),
            proposedAt = requireNotNull(row.proposedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
            selfApproved = requireNotNull(row.selfApproved),
            usedAt = row.usedAt,
        )
}
