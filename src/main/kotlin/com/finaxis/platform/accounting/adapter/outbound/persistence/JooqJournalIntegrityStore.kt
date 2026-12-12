package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.jooq.tables.JournalEntry
import com.finaxis.platform.jooq.tables.JournalLine
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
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
    }
}
