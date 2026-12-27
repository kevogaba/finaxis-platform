package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.application.ledger.ManualJournalPreparerLookup
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftContent
import com.finaxis.platform.accounting.application.manual.ManualJournalFilter
import com.finaxis.platform.accounting.application.manual.ManualJournalListing
import com.finaxis.platform.accounting.application.manual.ManualJournalRevision
import com.finaxis.platform.accounting.application.manual.ManualJournalRevisionStore
import com.finaxis.platform.accounting.application.manual.ManualJournalStore
import com.finaxis.platform.accounting.application.manual.NewManualJournal
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.tables.records.ManualJournalLineRecord
import com.finaxis.platform.jooq.tables.records.ManualJournalRecord
import com.finaxis.platform.jooq.tables.records.ManualJournalRevisionRecord
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_REVISION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `manual_journal`, `manual_journal_line` and `manual_journal_revision` adapter. Every
 * statement carries the tenant.
 */
@Component
@Suppress("TooManyFunctions")
class JooqManualJournalStore(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : ManualJournalStore,
    ManualJournalRevisionStore,
    ManualJournalListing,
    ManualJournalPreparerLookup {
    override fun manualJournalMakerOf(
        organisationId: UUID,
        journalEntryId: UUID,
    ): UUID? =
        dsl
            .select(MANUAL_JOURNAL.CREATED_BY)
            .from(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL.JOURNAL_ENTRY_ID.eq(journalEntryId))
            .fetchOne(MANUAL_JOURNAL.CREATED_BY)

    override fun find(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal? =
        dsl
            .selectFrom(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL.ID.eq(journalId))
            .fetchOne()
            ?.let(::toJournal)

    override fun list(
        organisationId: UUID,
        filter: ManualJournalFilter,
        beforeId: UUID?,
        limit: Int,
    ): List<ManualJournal> =
        dsl
            .selectFrom(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(beforeId?.let { MANUAL_JOURNAL.ID.lt(it) } ?: DSL.noCondition())
            .and(DSL.and(conditions(filter)))
            .orderBy(MANUAL_JOURNAL.ID.desc())
            .limit(limit)
            .fetch(::toJournal)

    private fun conditions(filter: ManualJournalFilter): List<Condition> =
        listOfNotNull(
            filter.status?.let { MANUAL_JOURNAL.STATUS.eq(it.name) },
            filter.fromDate?.let { MANUAL_JOURNAL.POSTING_DATE.ge(it) },
            filter.toDate?.let { MANUAL_JOURNAL.POSTING_DATE.le(it) },
            filter.branchId?.let { MANUAL_JOURNAL.BRANCH_ID.eq(it) },
            // jOOQ escapes the LIKE wildcards.
            filter.search?.let {
                MANUAL_JOURNAL.TITLE
                    .containsIgnoreCase(it)
                    .or(MANUAL_JOURNAL.EXTERNAL_REFERENCE.startsWithIgnoreCase(it))
            },
        )

    override fun lockForStateChange(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal? {
        requireActiveTransaction("Locking a manual journal")
        return dsl
            .selectFrom(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL.ID.eq(journalId))
            .forUpdate()
            .fetchOne()
            ?.let(::toJournal)
    }

    override fun create(journal: NewManualJournal): ManualJournal {
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(MANUAL_JOURNAL)
            .set(MANUAL_JOURNAL.ORGANISATION_ID, journal.organisationId)
            .set(MANUAL_JOURNAL.BRANCH_ID, journal.branchId)
            .set(MANUAL_JOURNAL.TITLE, journal.title)
            .set(MANUAL_JOURNAL.EXTERNAL_REFERENCE, journal.externalReference)
            .set(MANUAL_JOURNAL.NARRATIVE, journal.narrative)
            .set(MANUAL_JOURNAL.STATUS, ManualJournalStatus.DRAFT.name)
            .set(MANUAL_JOURNAL.TRANSACTION_DATE, journal.transactionDate)
            .set(MANUAL_JOURNAL.VALUE_DATE, journal.valueDate)
            .set(MANUAL_JOURNAL.POSTING_DATE, journal.postingDate)
            .set(MANUAL_JOURNAL.CREATED_AT, now)
            .set(MANUAL_JOURNAL.CREATED_BY, journal.actorId)
            .set(MANUAL_JOURNAL.UPDATED_AT, now)
            .set(MANUAL_JOURNAL.UPDATED_BY, journal.actorId)
            .returning()
            .fetchOne()
            .requireValue()
            .let(::toJournal)
    }

    override fun updateDraft(
        organisationId: UUID,
        journalId: UUID,
        content: ManualJournalDraftContent,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(MANUAL_JOURNAL)
            .set(MANUAL_JOURNAL.BRANCH_ID, content.branchId)
            .set(MANUAL_JOURNAL.TITLE, content.title)
            .set(MANUAL_JOURNAL.EXTERNAL_REFERENCE, content.externalReference)
            .set(MANUAL_JOURNAL.NARRATIVE, content.narrative)
            .set(MANUAL_JOURNAL.TRANSACTION_DATE, content.transactionDate)
            .set(MANUAL_JOURNAL.VALUE_DATE, content.valueDate)
            .set(MANUAL_JOURNAL.POSTING_DATE, content.postingDate)
            .set(MANUAL_JOURNAL.UPDATED_AT, OffsetDateTime.now(clock))
            .set(MANUAL_JOURNAL.UPDATED_BY, actorId)
            .set(MANUAL_JOURNAL.ROW_VERSION, MANUAL_JOURNAL.ROW_VERSION.plus(1))
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL.ID.eq(journalId))
            .and(MANUAL_JOURNAL.STATUS.eq(ManualJournalStatus.DRAFT.name))
            .and(MANUAL_JOURNAL.ROW_VERSION.eq(expectedRowVersion))
            .execute() == 1

    @Suppress("LongParameterList")
    override fun updateStatus(
        organisationId: UUID,
        journalId: UUID,
        from: ManualJournalStatus,
        to: ManualJournalStatus,
        reason: String?,
        journalEntryId: UUID?,
        actorId: UUID,
    ): Boolean {
        requireActiveTransaction("Moving a manual journal")
        val update =
            dsl
                .update(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.STATUS, to.name)
                .set(MANUAL_JOURNAL.STATUS_REASON, reason)
                .set(MANUAL_JOURNAL.UPDATED_AT, OffsetDateTime.now(clock))
                .set(MANUAL_JOURNAL.UPDATED_BY, actorId)
                .set(MANUAL_JOURNAL.ROW_VERSION, MANUAL_JOURNAL.ROW_VERSION.plus(1))
        val withEntry =
            if (journalEntryId != null) {
                update.set(MANUAL_JOURNAL.JOURNAL_ENTRY_ID, journalEntryId)
            } else {
                update
            }
        return withEntry
            .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL.ID.eq(journalId))
            .and(MANUAL_JOURNAL.STATUS.eq(from.name))
            .execute() == 1
    }

    override fun findLines(
        organisationId: UUID,
        journalId: UUID,
    ): List<ManualJournalLine> =
        dsl
            .selectFrom(MANUAL_JOURNAL_LINE)
            .where(MANUAL_JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID.eq(journalId))
            .orderBy(MANUAL_JOURNAL_LINE.LINE_NUMBER)
            .fetch(::toLine)

    override fun replaceLines(
        organisationId: UUID,
        journalId: UUID,
        lines: List<ManualJournalLine>,
        actorId: UUID,
    ) {
        requireActiveTransaction("Replacing manual-journal lines")
        dsl
            .deleteFrom(MANUAL_JOURNAL_LINE)
            .where(MANUAL_JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID.eq(journalId))
            .execute()
        if (lines.isEmpty()) {
            return
        }
        val now = OffsetDateTime.now(clock)
        val insert =
            dsl.insertInto(
                MANUAL_JOURNAL_LINE,
                MANUAL_JOURNAL_LINE.ORGANISATION_ID,
                MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID,
                MANUAL_JOURNAL_LINE.LINE_NUMBER,
                MANUAL_JOURNAL_LINE.GL_ACCOUNT_ID,
                MANUAL_JOURNAL_LINE.DIRECTION,
                MANUAL_JOURNAL_LINE.AMOUNT,
                MANUAL_JOURNAL_LINE.CURRENCY_CODE,
                MANUAL_JOURNAL_LINE.EXCHANGE_RATE,
                MANUAL_JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                MANUAL_JOURNAL_LINE.SETTLES_AT_CARRYING,
                MANUAL_JOURNAL_LINE.NARRATIVE,
                MANUAL_JOURNAL_LINE.CREATED_AT,
                MANUAL_JOURNAL_LINE.CREATED_BY,
                MANUAL_JOURNAL_LINE.UPDATED_AT,
                MANUAL_JOURNAL_LINE.UPDATED_BY,
            )
        lines
            .fold(insert) { step, line ->
                step.values(
                    organisationId,
                    journalId,
                    line.lineNumber,
                    line.accountId,
                    line.side.name,
                    line.amount,
                    line.currencyCode,
                    line.functionalPerUnitRate,
                    line.functionalAmount,
                    line.settlesAtCarrying,
                    line.narrative,
                    now,
                    actorId,
                    now,
                    actorId,
                )
            }.execute()
    }

    override fun recordRevision(
        replaced: ManualJournal,
        lines: List<ManualJournalLine>,
        actorId: UUID,
    ): Int {
        requireActiveTransaction("Recording a manual-journal revision")
        val highest =
            dsl
                .select(DSL.max(MANUAL_JOURNAL_REVISION.REVISION_NUMBER))
                .from(MANUAL_JOURNAL_REVISION)
                .where(MANUAL_JOURNAL_REVISION.ORGANISATION_ID.eq(replaced.organisationId))
                .and(MANUAL_JOURNAL_REVISION.MANUAL_JOURNAL_ID.eq(replaced.id))
                .fetchSingle()
                .value1()
        val next = (highest ?: 0) + 1
        dsl
            .insertInto(MANUAL_JOURNAL_REVISION)
            .set(MANUAL_JOURNAL_REVISION.ORGANISATION_ID, replaced.organisationId)
            .set(MANUAL_JOURNAL_REVISION.MANUAL_JOURNAL_ID, replaced.id)
            .set(MANUAL_JOURNAL_REVISION.REVISION_NUMBER, next)
            .set(MANUAL_JOURNAL_REVISION.REPLACED_ROW_VERSION, replaced.rowVersion)
            .set(MANUAL_JOURNAL_REVISION.TITLE, replaced.title)
            .set(MANUAL_JOURNAL_REVISION.EXTERNAL_REFERENCE, replaced.externalReference)
            .set(MANUAL_JOURNAL_REVISION.NARRATIVE, replaced.narrative)
            .set(MANUAL_JOURNAL_REVISION.BRANCH_ID, replaced.branchId)
            .set(MANUAL_JOURNAL_REVISION.TRANSACTION_DATE, replaced.transactionDate)
            .set(MANUAL_JOURNAL_REVISION.VALUE_DATE, replaced.valueDate)
            .set(MANUAL_JOURNAL_REVISION.POSTING_DATE, replaced.postingDate)
            .set(MANUAL_JOURNAL_REVISION.LINE_COUNT, lines.size)
            .set(MANUAL_JOURNAL_REVISION.LINES_JSONB, linesJson(lines))
            .set(MANUAL_JOURNAL_REVISION.CREATED_AT, OffsetDateTime.now(clock))
            .set(MANUAL_JOURNAL_REVISION.CREATED_BY, actorId)
            .execute()
        return next
    }

    override fun findRevisions(
        organisationId: UUID,
        journalId: UUID,
        offset: Long,
        limit: Int,
    ): List<ManualJournalRevision> =
        dsl
            .selectFrom(MANUAL_JOURNAL_REVISION)
            .where(MANUAL_JOURNAL_REVISION.ORGANISATION_ID.eq(organisationId))
            .and(MANUAL_JOURNAL_REVISION.MANUAL_JOURNAL_ID.eq(journalId))
            .orderBy(MANUAL_JOURNAL_REVISION.REVISION_NUMBER)
            .limit(limit)
            .offset(offset)
            .fetch(::toRevision)

    override fun countRevisions(
        organisationId: UUID,
        journalId: UUID,
    ): Long =
        dsl
            .fetchCount(
                MANUAL_JOURNAL_REVISION,
                MANUAL_JOURNAL_REVISION.ORGANISATION_ID
                    .eq(organisationId)
                    .and(MANUAL_JOURNAL_REVISION.MANUAL_JOURNAL_ID.eq(journalId)),
            ).toLong()

    /**
     * The replaced lines as the `lines_jsonb` array. The amount is written as a decimal string, so
     * no reader of the JSON parses a `NUMERIC(23, 6)` into binary floating point; so are the rate
     * and the functional amount (ADR 0050 decision 8), and a line without its conversion omits both
     * keys, as every row written before `V48` does.
     */
    private fun linesJson(lines: List<ManualJournalLine>): JSONB =
        JSONB.jsonb(
            objectMapper.writeValueAsString(
                lines.sortedBy { it.lineNumber }.map { line ->
                    linkedMapOf(
                        LINE_NUMBER to line.lineNumber,
                        GL_ACCOUNT_ID to line.accountId.toString(),
                        DIRECTION to line.side.name,
                        AMOUNT to line.amount.toPlainString(),
                        CURRENCY_CODE to line.currencyCode,
                        NARRATIVE to line.narrative,
                    ).apply {
                        line.functionalPerUnitRate?.let { put(EXCHANGE_RATE, it.toPlainString()) }
                        line.functionalAmount?.let { put(FUNCTIONAL_AMOUNT, it.toPlainString()) }
                        if (line.settlesAtCarrying) put(SETTLES_AT_CARRYING, true)
                    }
                },
            ),
        )

    private fun toRevision(record: ManualJournalRevisionRecord) =
        ManualJournalRevision(
            organisationId = record.organisationId.requireValue(),
            journalId = record.manualJournalId.requireValue(),
            revisionNumber = record.revisionNumber.requireValue(),
            replacedRowVersion = record.replacedRowVersion.requireValue(),
            title = record.title.requireValue(),
            externalReference = record.externalReference,
            narrative = record.narrative.requireValue(),
            branchId = record.branchId,
            transactionDate = record.transactionDate,
            valueDate = record.valueDate,
            postingDate = record.postingDate,
            lines =
                objectMapper
                    .readValue<List<Map<String, Any?>>>(
                        record.linesJsonb.requireValue().data(),
                        objectMapper.typeFactory.constructCollectionType(
                            List::class.java,
                            objectMapper.typeFactory.constructMapType(
                                Map::class.java,
                                String::class.java,
                                Any::class.java,
                            ),
                        ),
                    ).map { line ->
                        ManualJournalLine(
                            lineNumber = (line.getValue(LINE_NUMBER) as Number).toInt(),
                            accountId = UUID.fromString(line.getValue(GL_ACCOUNT_ID) as String),
                            side = PostingSide.valueOf(line.getValue(DIRECTION) as String),
                            amount = BigDecimal(line.getValue(AMOUNT) as String),
                            currencyCode = line.getValue(CURRENCY_CODE) as String,
                            narrative = line[NARRATIVE] as String?,
                            functionalPerUnitRate =
                                (line[EXCHANGE_RATE] as String?)?.let(::BigDecimal),
                            functionalAmount =
                                (line[FUNCTIONAL_AMOUNT] as String?)?.let(::BigDecimal),
                            settlesAtCarrying = line[SETTLES_AT_CARRYING] == true,
                        )
                    },
            amendedBy = record.createdBy.requireValue(),
            amendedAt = record.createdAt.requireValue().toInstant(),
        )

    private fun toJournal(record: ManualJournalRecord) =
        ManualJournal(
            id = record.id.requireValue(),
            organisationId = record.organisationId.requireValue(),
            branchId = record.branchId,
            title = record.title.requireValue(),
            externalReference = record.externalReference,
            narrative = record.narrative.requireValue(),
            status = ManualJournalStatus.valueOf(record.status.requireValue()),
            statusReason = record.statusReason,
            transactionDate = record.transactionDate,
            valueDate = record.valueDate,
            postingDate = record.postingDate,
            journalEntryId = record.journalEntryId,
            createdBy = record.createdBy,
            rowVersion = record.rowVersion.requireValue(),
        )

    private fun toLine(record: ManualJournalLineRecord) =
        ManualJournalLine(
            lineNumber = record.lineNumber.requireValue(),
            accountId = record.glAccountId.requireValue(),
            side = PostingSide.valueOf(record.direction.requireValue()),
            amount = record.amount.requireValue(),
            currencyCode = record.currencyCode.requireValue(),
            narrative = record.narrative,
            functionalPerUnitRate = record.exchangeRate,
            functionalAmount = record.functionalAmount,
            settlesAtCarrying = record.settlesAtCarrying.requireValue(),
        )

    private fun requireActiveTransaction(operation: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "$operation takes a row lock or writes rows that must commit with their transaction."
        }
    }

    private companion object {
        // The keys of one element of manual_journal_revision.lines_jsonb (V43).
        const val LINE_NUMBER = "lineNumber"
        const val GL_ACCOUNT_ID = "glAccountId"
        const val DIRECTION = "direction"
        const val AMOUNT = "amount"
        const val CURRENCY_CODE = "currencyCode"
        const val NARRATIVE = "narrative"

        // Added by ADR 0050 decision 8; absent from a line without its conversion.
        const val EXCHANGE_RATE = "exchangeRate"
        const val FUNCTIONAL_AMOUNT = "functionalAmount"

        // Added by ADR 0058; absent from a line that is not flagged as a settlement.
        const val SETTLES_AT_CARRYING = "settlesAtCarrying"
    }
}
