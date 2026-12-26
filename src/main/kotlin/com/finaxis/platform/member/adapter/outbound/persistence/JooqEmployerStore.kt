package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.EmployerRecord
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.member.application.employer.Employer
import com.finaxis.platform.member.application.employer.EmployerFilter
import com.finaxis.platform.member.application.employer.EmployerPage
import com.finaxis.platform.member.application.employer.EmployerStore
import com.finaxis.platform.member.application.employer.NewEmployer
import com.finaxis.platform.member.domain.EmployerStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** `employer` in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqEmployerStore(
    private val dsl: DSLContext,
) : EmployerStore {
    override fun insert(employer: NewEmployer): Employer {
        val now = OffsetDateTime.now()
        return toEmployer(
            dsl
                .insertInto(EMPLOYER)
                .set(EMPLOYER.ORGANISATION_ID, employer.organisationId)
                .set(EMPLOYER.CODE, employer.code)
                .set(EMPLOYER.NAME, employer.name)
                .set(EMPLOYER.CHECK_OFF_CODE, employer.checkOffCode)
                .set(EMPLOYER.STATUS, EmployerStatus.PENDING_APPROVAL.name)
                .set(EMPLOYER.PROPOSED_BY, employer.proposedBy)
                .set(EMPLOYER.CREATED_AT, now)
                .set(EMPLOYER.CREATED_BY, employer.proposedBy)
                .set(EMPLOYER.UPDATED_AT, now)
                .set(EMPLOYER.UPDATED_BY, employer.proposedBy)
                .returning()
                .fetchSingle(),
        )
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): Employer? {
        val select =
            dsl
                .selectFrom(EMPLOYER)
                .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
                .and(EMPLOYER.ID.eq(id))
        val row = if (forUpdate) select.forUpdate().fetchOne() else select.fetchOne()
        return row?.let(::toEmployer)
    }

    override fun findShared(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, Employer> =
        dsl
            .selectFrom(EMPLOYER)
            .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
            .and(EMPLOYER.ID.`in`(ids))
            .orderBy(EMPLOYER.ID)
            .forShare()
            .fetch()
            .map(::toEmployer)
            .associateBy { it.id }

    override fun byCode(
        organisationId: UUID,
        codes: Set<String>,
    ): List<Employer> =
        if (codes.isEmpty()) {
            emptyList()
        } else {
            dsl
                .selectFrom(EMPLOYER)
                .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
                .and(EMPLOYER.CODE.`in`(codes))
                .and(
                    EMPLOYER.STATUS.notIn(
                        EmployerStatus.REJECTED.name,
                        EmployerStatus.WITHDRAWN.name,
                    ),
                ).fetch()
                .map(::toEmployer)
        }

    override fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, Employer> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            dsl
                .selectFrom(EMPLOYER)
                .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
                .and(EMPLOYER.ID.`in`(ids))
                .fetch()
                .map(::toEmployer)
                .associateBy { it.id }
        }

    override fun update(
        after: Employer,
        actorId: UUID,
    ): Employer =
        toEmployer(
            checkNotNull(
                dsl
                    .update(EMPLOYER)
                    .set(EMPLOYER.NAME, after.name)
                    .set(EMPLOYER.CHECK_OFF_CODE, after.checkOffCode)
                    .set(EMPLOYER.STATUS, after.status.name)
                    .set(EMPLOYER.PROPOSED_NAME, after.proposedName)
                    .set(EMPLOYER.PROPOSED_CHECK_OFF_CODE, after.proposedCheckOffCode)
                    .set(EMPLOYER.PROPOSED_STATUS, after.proposedStatus?.name)
                    .set(EMPLOYER.PROPOSED_BY, after.proposedBy)
                    .set(EMPLOYER.DECIDED_BY, after.decidedBy)
                    .set(EMPLOYER.DECIDED_AT, after.decidedAt?.atOffset(ZoneOffset.UTC))
                    .set(EMPLOYER.DECISION_REASON, after.decisionReason)
                    .set(EMPLOYER.PROPOSAL_WITHDRAWN, after.proposalWithdrawn)
                    .set(EMPLOYER.UPDATED_AT, OffsetDateTime.now())
                    .set(EMPLOYER.UPDATED_BY, actorId)
                    .set(EMPLOYER.ROW_VERSION, EMPLOYER.ROW_VERSION.plus(1))
                    .where(EMPLOYER.ORGANISATION_ID.eq(after.organisationId))
                    .and(EMPLOYER.ID.eq(after.id))
                    .and(EMPLOYER.ROW_VERSION.eq(after.rowVersion))
                    .returning()
                    .fetchOne(),
            ) { "The locked employer was not updated." },
        )

    override fun search(
        organisationId: UUID,
        filter: EmployerFilter,
    ): EmployerPage {
        // `chk_employer_pending`: undecided exactly while something waits.
        val condition =
            DSL.and(
                listOfNotNull(
                    EMPLOYER.ORGANISATION_ID.eq(organisationId),
                    filter.status?.let { EMPLOYER.STATUS.eq(it.name) },
                    filter.pending?.let {
                        if (it) EMPLOYER.DECIDED_BY.isNull else EMPLOYER.DECIDED_BY.isNotNull
                    },
                    // jOOQ escapes `%`, `_` and the escape character.
                    filter.q?.let {
                        EMPLOYER.NAME
                            .containsIgnoreCase(it)
                            .or(EMPLOYER.CODE.containsIgnoreCase(it))
                    },
                ),
            )
        val rows =
            dsl
                .selectFrom(EMPLOYER)
                .where(condition)
                .orderBy(EMPLOYER.CODE, EMPLOYER.ID)
                .limit(filter.size)
                .offset(filter.page.toLong() * filter.size)
                .fetch()
        return EmployerPage(
            items = rows.map(::toEmployer),
            totalItems = dsl.fetchCount(EMPLOYER, condition).toLong(),
        )
    }

    private fun toEmployer(row: EmployerRecord): Employer =
        Employer(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            code = checkNotNull(row.code),
            name = checkNotNull(row.name),
            checkOffCode = row.checkOffCode,
            status = EmployerStatus.valueOf(checkNotNull(row.status)),
            proposedName = row.proposedName,
            proposedCheckOffCode = row.proposedCheckOffCode,
            proposedStatus = row.proposedStatus?.let(EmployerStatus::valueOf),
            proposedBy = checkNotNull(row.proposedBy),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt?.toInstant(),
            decisionReason = row.decisionReason,
            proposalWithdrawn = checkNotNull(row.proposalWithdrawn),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )
}
