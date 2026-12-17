package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reconciliation.NumberingCounterState
import com.finaxis.platform.accounting.application.reconciliation.NumberingGap
import com.finaxis.platform.accounting.application.reconciliation.PostingRuleWindowFinding
import com.finaxis.platform.jooq.tables.JournalEntry
import com.finaxis.platform.jooq.tables.JournalLine
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The scheduled journal proof's reads (#361), in jOOQ.
 *
 * [headerVersusLines] is `docs/operations/sql/journal-header-vs-lines.sql` clause for clause, so
 * the sweep and an operator running the file by hand list the same journals
 * (`JournalIntegrityProofIntegrationTests` runs both against the same planted defects). The window
 * on `posting_date` keeps it a range scan of `idx_journal_entry_posting_date`, and each journal's
 * lines are read through `uq_journal_line_entry_number`.
 *
 * [organisations] is the one cross-tenant read: identifiers only, from `accounting_fiscal_year`,
 * because a tenant without a fiscal year cannot hold a journal (every journal names a period).
 */
@Component
class JooqJournalIntegrityStore(
    private val dsl: DSLContext,
) : JournalIntegrityStore {
    override fun countOrganisations(): Int =
        dsl
            .select(DSL.countDistinct(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID))
            .from(ACCOUNTING_FISCAL_YEAR)
            .fetchOne(0, Int::class.java) ?: 0

    override fun organisations(
        limit: Int,
        offset: Int,
    ): List<UUID> =
        dsl
            .selectDistinct(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID)
            .from(ACCOUNTING_FISCAL_YEAR)
            .orderBy(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID)
            .limit(limit)
            .offset(offset)
            .fetch { requireNotNull(it.value1()) }

    override fun headerVersusLines(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<JournalIntegrityFinding> {
        val entry = JOURNAL_ENTRY.`as`("je")
        val agg = LineAggregate.of(entry)
        return dsl
            .select(
                entry.ID,
                entry.ENTRY_NUMBER,
                entry.POSTING_DATE,
                entry.LINE_COUNT,
                agg.present,
                entry.TOTAL_DEBIT_FUNCTIONAL,
                entry.TOTAL_CREDIT_FUNCTIONAL,
                agg.debit,
                agg.credit,
                agg.divergent,
            ).from(entry)
            .crossJoin(DSL.lateral(agg.table))
            .where(entry.ORGANISATION_ID.eq(organisationId))
            .and(entry.POSTING_DATE.between(from, to))
            .and(
                entry.TOTAL_DEBIT_FUNCTIONAL
                    .ne(agg.debit)
                    .or(entry.TOTAL_CREDIT_FUNCTIONAL.ne(agg.credit))
                    .or(agg.debit.ne(agg.credit))
                    .or(entry.LINE_COUNT.ne(agg.present))
                    .or(agg.divergent.gt(0)),
            ).orderBy(entry.POSTING_DATE, entry.ENTRY_NUMBER)
            .limit(limit)
            .fetch { record ->
                JournalIntegrityFinding(
                    journalEntryId = requireNotNull(record[entry.ID]),
                    entryNumber = requireNotNull(record[entry.ENTRY_NUMBER]),
                    postingDate = requireNotNull(record[entry.POSTING_DATE]),
                    declaredLines = requireNotNull(record[entry.LINE_COUNT]),
                    presentLines = requireNotNull(record[agg.present]),
                    headerDebit = requireNotNull(record[entry.TOTAL_DEBIT_FUNCTIONAL]),
                    headerCredit = requireNotNull(record[entry.TOTAL_CREDIT_FUNCTIONAL]),
                    linesDebit = requireNotNull(record[agg.debit]),
                    linesCredit = requireNotNull(record[agg.credit]),
                    divergentLines = requireNotNull(record[agg.divergent]),
                )
            }
    }

    override fun numberingCounter(organisationId: UUID): NumberingCounterState {
        val highest =
            dsl
                .select(DSL.max(JOURNAL_ENTRY.ENTRY_NUMBER))
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
                .fetchOne(0, Long::class.java) ?: 0L
        val next =
            dsl
                .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                .from(REFERENCE_SEQUENCE)
                .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
                .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq(JOURNAL_COUNTER))
                .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE)
        return NumberingCounterState(highest, next)
    }

    /**
     * `journal-numbering-gaps.sql`: `entry_number - row_number()` is constant while the numbers are
     * consecutive and grows by the size of each gap, so a row is a place the offset changes.
     */
    override fun numberingGaps(
        organisationId: UUID,
        fromEntryNumber: Long,
        toEntryNumber: Long,
        limit: Int,
    ): List<NumberingGap> {
        val entryNumber = JOURNAL_ENTRY.ENTRY_NUMBER
        val offset =
            entryNumber
                .minus(
                    DSL
                        .rowNumber()
                        .over(DSL.orderBy(entryNumber))
                        .cast(Long::class.java)
                        .plus(fromEntryNumber - 1L),
                ).`as`("offset_from_expected")
        val numbered =
            DSL
                .select(entryNumber.`as`("entry_number"), offset)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
                .and(entryNumber.between(fromEntryNumber, toEntryNumber))
                .asTable("numbered")
        val number = requireNotNull(numbered.field("entry_number", Long::class.java))
        val current = requireNotNull(numbered.field("offset_from_expected", Long::class.java))
        val previous =
            DSL
                .lag(current, 1, 0L)
                .over(DSL.orderBy(number))
                .`as`("previous_offset")
        val changes =
            DSL
                .select(number.`as`("entry_number"), current.`as`("offset_from_expected"), previous)
                .from(numbered)
                .asTable("changes")
        val changedNumber = requireNotNull(changes.field("entry_number", Long::class.java))
        val changedOffset = requireNotNull(changes.field("offset_from_expected", Long::class.java))
        val changedPrevious = requireNotNull(changes.field("previous_offset", Long::class.java))
        return dsl
            .select(changedNumber, changedOffset, changedPrevious)
            .from(changes)
            .where(changedOffset.ne(changedPrevious))
            .orderBy(changedNumber)
            .limit(limit)
            .fetch { record ->
                val missing =
                    requireNotNull(record[changedOffset]) - requireNotNull(record[changedPrevious])
                val first = requireNotNull(record[changedNumber])
                NumberingGap(
                    firstEntryAfterGap = first,
                    expectedEntryNumber = first - missing,
                    missingNumbers = missing,
                )
            }
    }

    /**
     * `posting-rule-version-window.sql`'s predicate, reached through the journal header: a range
     * of `idx_journal_entry_posting_date` over the window, the posting by its key and the version
     * by its key. A reversal and a manual journal cite no version and join to nothing.
     */
    override fun postingRuleWindowViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<PostingRuleWindowFinding> {
        val entry = JOURNAL_ENTRY.`as`("je")
        val request = POSTING_REQUEST.`as`("pr")
        val version = POSTING_RULE_VERSION.`as`("v")
        return dsl
            .select(
                request.ID,
                entry.ENTRY_NUMBER,
                request.POSTING_DATE,
                version.ID,
                version.STATUS,
            ).from(entry)
            .join(request)
            .on(request.ORGANISATION_ID.eq(entry.ORGANISATION_ID))
            .and(request.ID.eq(entry.POSTING_REQUEST_ID))
            .join(version)
            .on(version.ORGANISATION_ID.eq(request.ORGANISATION_ID))
            .and(version.ID.eq(request.POSTING_RULE_VERSION_ID))
            .where(entry.ORGANISATION_ID.eq(organisationId))
            .and(entry.POSTING_DATE.between(from, to))
            .and(request.STATUS.eq(POSTED))
            .and(
                request.POSTING_DATE
                    .lt(version.EFFECTIVE_FROM)
                    .or(
                        version.EFFECTIVE_TO.isNotNull.and(
                            request.POSTING_DATE.gt(version.EFFECTIVE_TO),
                        ),
                    ).or(version.STATUS.notIn(APPROVED_VERSION_STATUSES)),
            ).orderBy(request.POSTING_DATE, request.ID)
            .limit(limit)
            .fetch { record ->
                PostingRuleWindowFinding(
                    postingRequestId = requireNotNull(record[request.ID]),
                    entryNumber = requireNotNull(record[entry.ENTRY_NUMBER]),
                    postingDate = requireNotNull(record[request.POSTING_DATE]),
                    postingRuleVersionId = requireNotNull(record[version.ID]),
                    versionStatus = requireNotNull(record[version.STATUS]),
                )
            }
    }

    /**
     * The `LATERAL` aggregate of one journal's lines, the query file's `agg`: how many there are,
     * their debit and credit totals, and how many disagree with the header on a copied column.
     */
    private class LineAggregate(
        val table: Table<*>,
        val present: Field<Int?>,
        val debit: Field<BigDecimal?>,
        val credit: Field<BigDecimal?>,
        val divergent: Field<Int?>,
    ) {
        companion object {
            fun of(entry: JournalEntry): LineAggregate {
                val line = JOURNAL_LINE.`as`("jl")
                val present = DSL.count().`as`("present_lines")
                val debit = sideTotal(line, DEBIT).`as`("lines_debit")
                val credit = sideTotal(line, CREDIT).`as`("lines_credit")
                val divergent =
                    DSL
                        .count()
                        .filterWhere(
                            line.FISCAL_PERIOD_ID
                                .ne(entry.FISCAL_PERIOD_ID)
                                .or(line.POSTING_DATE.ne(entry.POSTING_DATE))
                                // A header in the functional currency admits any mix; a
                                // header in another one requires every line in it (ADR 0050
                                // decision 7).
                                .or(
                                    entry.CURRENCY_CODE
                                        .ne(entry.FUNCTIONAL_CURRENCY_CODE)
                                        .and(line.CURRENCY_CODE.ne(entry.CURRENCY_CODE)),
                                ).or(
                                    line.FUNCTIONAL_CURRENCY_CODE.ne(
                                        entry.FUNCTIONAL_CURRENCY_CODE,
                                    ),
                                ).or(line.BRANCH_ID.isDistinctFrom(entry.BRANCH_ID)),
                        ).`as`("divergent_lines")
                val table =
                    DSL
                        .select(present, debit, credit, divergent)
                        .from(line)
                        .where(line.ORGANISATION_ID.eq(entry.ORGANISATION_ID))
                        .and(line.JOURNAL_ENTRY_ID.eq(entry.ID))
                        .asTable("agg")
                return LineAggregate(
                    table = table,
                    present = requireNotNull(table.field(present)),
                    debit = requireNotNull(table.field(debit)),
                    credit = requireNotNull(table.field(credit)),
                    divergent = requireNotNull(table.field(divergent)),
                )
            }

            private fun sideTotal(
                line: JournalLine,
                direction: String,
            ): Field<BigDecimal?> =
                DSL.coalesce(
                    DSL.sum(line.FUNCTIONAL_AMOUNT).filterWhere(line.DIRECTION.eq(direction)),
                    BigDecimal.ZERO,
                )
        }
    }

    private companion object {
        const val DEBIT = "DEBIT"
        const val CREDIT = "CREDIT"
        const val JOURNAL_COUNTER = "JOURNAL"
        const val POSTED = "POSTED"
    }
}

/** The rule-version statuses that govern a posting; any other cites an unapproved version. */
private val APPROVED_VERSION_STATUSES = listOf("ACTIVE", "SUPERSEDED", "RETIRED")
