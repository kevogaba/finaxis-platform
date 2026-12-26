package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MemberImportBatchRecord
import com.finaxis.platform.jooq.tables.references.MEMBER_IMPORT_BATCH
import com.finaxis.platform.member.application.imports.ImportOutcome
import com.finaxis.platform.member.application.imports.MemberImportBatch
import com.finaxis.platform.member.application.imports.MemberImportBatchPage
import com.finaxis.platform.member.application.imports.MemberImportStore
import com.finaxis.platform.member.domain.ImportBatchStatus
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportIssue
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Import batches in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberImportStore(
    private val dsl: DSLContext,
) : MemberImportStore {
    override fun insert(
        organisationId: UUID,
        storedObjectId: UUID,
        actorId: UUID,
    ): MemberImportBatch? {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(MEMBER_IMPORT_BATCH)
            .set(MEMBER_IMPORT_BATCH.ORGANISATION_ID, organisationId)
            .set(MEMBER_IMPORT_BATCH.STORED_OBJECT_ID, storedObjectId)
            .set(MEMBER_IMPORT_BATCH.STATUS, ImportBatchStatus.VALIDATING.name)
            .set(MEMBER_IMPORT_BATCH.PROPOSED_BY, actorId)
            .set(MEMBER_IMPORT_BATCH.CREATED_AT, now)
            .set(MEMBER_IMPORT_BATCH.CREATED_BY, actorId)
            .set(MEMBER_IMPORT_BATCH.UPDATED_AT, now)
            .set(MEMBER_IMPORT_BATCH.UPDATED_BY, actorId)
            .onConflictDoNothing()
            .returning()
            .fetchOne()
            ?.toBatch()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): MemberImportBatch? {
        val query =
            dsl
                .selectFrom(MEMBER_IMPORT_BATCH)
                .where(ofTenant(organisationId))
                .and(MEMBER_IMPORT_BATCH.ID.eq(id))
        return if (forUpdate) {
            query.forUpdate().fetchOne { it.toBatch() }
        } else {
            query.fetchOne { it.toBatch() }
        }
    }

    override fun update(
        after: MemberImportBatch,
        actorId: UUID,
    ): MemberImportBatch {
        val outcome = after.outcome
        return checkNotNull(
            dsl
                .update(MEMBER_IMPORT_BATCH)
                .set(MEMBER_IMPORT_BATCH.STATUS, after.status.name)
                .set(MEMBER_IMPORT_BATCH.ROW_COUNT, outcome.rowCount)
                .set(MEMBER_IMPORT_BATCH.MEMBER_COUNT, outcome.memberCount)
                .set(MEMBER_IMPORT_BATCH.ERROR_COUNT, outcome.errorCount)
                .set(MEMBER_IMPORT_BATCH.WARNING_COUNT, outcome.warningCount)
                .set(MEMBER_IMPORT_BATCH.FLAGGED_COUNT, outcome.flaggedCount)
                .set(MEMBER_IMPORT_BATCH.HIGHEST_LEGACY_NUMBER, outcome.highestLegacyNumber)
                .set(MEMBER_IMPORT_BATCH.REPORT, encode(after.report))
                .set(MEMBER_IMPORT_BATCH.DECIDED_BY, after.decidedBy)
                .set(
                    MEMBER_IMPORT_BATCH.DECIDED_AT,
                    after.decidedAt?.atOffset(ZoneOffset.UTC),
                ).set(MEMBER_IMPORT_BATCH.DECISION_REASON, after.decisionReason)
                .set(
                    MEMBER_IMPORT_BATCH.APPLIED_AT,
                    after.appliedAt?.atOffset(ZoneOffset.UTC),
                ).set(MEMBER_IMPORT_BATCH.FAILURE_CODE, after.failureCode)
                .set(MEMBER_IMPORT_BATCH.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER_IMPORT_BATCH.UPDATED_BY, actorId)
                .set(MEMBER_IMPORT_BATCH.ROW_VERSION, MEMBER_IMPORT_BATCH.ROW_VERSION.plus(1))
                .where(ofTenant(after.organisationId))
                .and(MEMBER_IMPORT_BATCH.ID.eq(after.id))
                .and(MEMBER_IMPORT_BATCH.ROW_VERSION.eq(after.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked import batch ${after.id} was not written." }
            .toBatch()
    }

    override fun search(
        organisationId: UUID,
        status: ImportBatchStatus?,
        page: Int,
        size: Int,
    ): MemberImportBatchPage {
        var condition = ofTenant(organisationId)
        status?.let { condition = condition.and(MEMBER_IMPORT_BATCH.STATUS.eq(it.name)) }
        val items =
            dsl
                .select(MEMBER_IMPORT_BATCH.fields().filter { it != MEMBER_IMPORT_BATCH.REPORT })
                .from(MEMBER_IMPORT_BATCH)
                .where(condition)
                .orderBy(MEMBER_IMPORT_BATCH.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { it.into(MEMBER_IMPORT_BATCH).toBatch() }
        return MemberImportBatchPage(
            items,
            dsl.fetchCount(MEMBER_IMPORT_BATCH, condition).toLong(),
        )
    }

    private fun ofTenant(organisationId: UUID): Condition =
        MEMBER_IMPORT_BATCH.ORGANISATION_ID.eq(organisationId)

    private fun encode(issues: List<ImportIssue>): JSONB =
        JSONB.valueOf(
            mapper.writeValueAsString(
                issues.map { StoredIssue(it.line, it.code.name, it.column) },
            ),
        )

    private fun decode(report: JSONB?): List<ImportIssue> =
        report
            ?.let { mapper.readValue(it.data(), Array<StoredIssue>::class.java) }
            .orEmpty()
            .map { ImportIssue(it.line, ImportCode.valueOf(it.code), it.column) }

    private fun MemberImportBatchRecord.toBatch(): MemberImportBatch =
        MemberImportBatch(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            storedObjectId = checkNotNull(storedObjectId),
            status = ImportBatchStatus.valueOf(checkNotNull(status)),
            outcome =
                ImportOutcome(
                    rowCount = rowCount ?: 0,
                    memberCount = memberCount ?: 0,
                    errorCount = errorCount ?: 0,
                    warningCount = warningCount ?: 0,
                    flaggedCount = flaggedCount ?: 0,
                    highestLegacyNumber = highestLegacyNumber,
                ),
            report = decode(report),
            proposedBy = checkNotNull(proposedBy),
            proposedAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            decisionReason = decisionReason,
            appliedAt = appliedAt?.toInstant(),
            failureCode = failureCode,
        )

    /** The stored form of a finding. */
    private data class StoredIssue(
        val line: Int = 0,
        val code: String = "",
        val column: String? = null,
    )

    private companion object {
        /** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
        val mapper: JsonMapper = JsonMapper.builder().findAndAddModules().build()
    }
}
