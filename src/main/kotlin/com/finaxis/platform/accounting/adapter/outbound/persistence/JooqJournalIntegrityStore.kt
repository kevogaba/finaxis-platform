package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.reconciliation.InterBranchFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reconciliation.NumberingCounterState
import com.finaxis.platform.accounting.application.reconciliation.NumberingGap
import com.finaxis.platform.accounting.application.reconciliation.PostingRuleWindowFinding
import com.finaxis.platform.accounting.application.reconciliation.RealisedFxFinding
import com.finaxis.platform.accounting.application.reconciliation.YearCloseFinding
import com.finaxis.platform.accounting.application.reconciliation.YearCloseResidue
import com.finaxis.platform.jooq.tables.GlAccount
import com.finaxis.platform.jooq.tables.JournalEntry
import com.finaxis.platform.jooq.tables.JournalLine
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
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
     *
     * A posting across branches has one journal per branch (#519), and each shares the request, so
     * only the request's first journal (its lowest entry number) is listed: one posting is one
     * finding, however many branches it wrote.
     */
    override fun postingRuleWindowViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<PostingRuleWindowFinding> {
        val entry = JOURNAL_ENTRY.`as`("je")
        val earlier = JOURNAL_ENTRY.`as`("earlier")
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
            ).and(
                DSL.notExists(
                    dsl
                        .selectOne()
                        .from(earlier)
                        .where(earlier.ORGANISATION_ID.eq(entry.ORGANISATION_ID))
                        .and(earlier.POSTING_REQUEST_ID.eq(entry.POSTING_REQUEST_ID))
                        .and(earlier.ENTRY_NUMBER.lt(entry.ENTRY_NUMBER)),
                ),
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
     * `journal-realised-fx.sql` (#489, ADR 0058): each journal of the window is aggregated over
     * its lines (the net it holds on the `FX_REALISED` account and the net its restated lines
     * require), and one is listed when they differ; a `REVERSAL` is judged against the net of the
     * journal it reverses instead, and a year-end `CLOSING` journal, which may clear a non-zero
     * realised balance and carries no market amount, is not a settlement and is never listed. An
     * `OPENING` journal (`V71`, #520, ADR 0061 B6) may open the realised account with a balance no
     * settlement produced, so it is never listed either. A range of
     * `idx_journal_entry_posting_date`, the lines by `uq_journal_line_entry_number`.
     */
    override fun realisedFxViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<RealisedFxFinding> {
        val net = realisedNetTable(organisationId, from, to)
        val id = requireNotNull(net.field("id", UUID::class.java))
        val number = requireNotNull(net.field("entry_number", Long::class.java))
        val type = requireNotNull(net.field("entry_type", String::class.java))
        val date = requireNotNull(net.field("posting_date", LocalDate::class.java))
        val reverses = requireNotNull(net.field("reverses_journal_entry_id", UUID::class.java))
        val actualNet = requireNotNull(net.field("actual_net", BigDecimal::class.java))
        val expectedNet = requireNotNull(net.field("expected_net", BigDecimal::class.java))
        val originalNet = originalRealisedNet(organisationId, reverses)
        val original = originalNet.`as`("original_net")
        val isReversal = type.eq(REVERSAL)
        return dsl
            .select(id, number, type, date, expectedNet, actualNet, original)
            .from(net)
            .where(
                isReversal
                    .and(actualNet.ne(originalNet.neg()))
                    .or(
                        type
                            .notIn(REVERSAL, CLOSING, OPENING)
                            .and(actualNet.ne(expectedNet)),
                    ),
            ).orderBy(date, number)
            .limit(limit)
            .fetch { record ->
                val reversal = record[type] == REVERSAL
                RealisedFxFinding(
                    journalEntryId = requireNotNull(record[id]),
                    entryNumber = requireNotNull(record[number]),
                    entryType = requireNotNull(record[type]),
                    postingDate = requireNotNull(record[date]),
                    expectedNet =
                        if (reversal) {
                            requireNotNull(record[original]).negate()
                        } else {
                            requireNotNull(record[expectedNet])
                        },
                    actualNet = requireNotNull(record[actualNet]),
                )
            }
    }

    /** One row per journal of the window: its realised net and the net its restated lines need. */
    private fun realisedNetTable(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Table<*> {
        val entry = JOURNAL_ENTRY.`as`("je")
        val line = JOURNAL_LINE.`as`("jl")
        val account = GL_ACCOUNT.`as`("ga")
        return dsl
            .select(
                entry.ID,
                entry.ENTRY_NUMBER,
                entry.ENTRY_TYPE,
                entry.POSTING_DATE,
                entry.REVERSES_JOURNAL_ENTRY_ID,
                actualRealisedNet(line, account).`as`("actual_net"),
                expectedRealisedNet(line).`as`("expected_net"),
            ).from(entry)
            .join(line)
            .on(line.ORGANISATION_ID.eq(entry.ORGANISATION_ID))
            .and(line.JOURNAL_ENTRY_ID.eq(entry.ID))
            .join(account)
            .on(account.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(account.ID.eq(line.GL_ACCOUNT_ID))
            .where(entry.ORGANISATION_ID.eq(organisationId))
            .and(entry.POSTING_DATE.between(from, to))
            .groupBy(
                entry.ID,
                entry.ENTRY_NUMBER,
                entry.ENTRY_TYPE,
                entry.POSTING_DATE,
                entry.REVERSES_JOURNAL_ENTRY_ID,
            ).asTable("net")
    }

    /**
     * The request part of `inter-branch-net-zero.sql` (#519, R5): each posting request of the
     * window whose journals' net on the `INTER_BRANCH` account is not zero, with the lowest entry
     * number it wrote (its primary journal). The window is on `posting_date`, and every journal of
     * a request shares its date, so the range holds whole requests; the lines are read through
     * `uq_journal_line_entry_number`. The tenant-wide total is not read here: the close guard
     * reads it from a checkpoint, so the sweep never scans every inter-branch line.
     */
    override fun interBranchViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<InterBranchFinding> {
        val entry = JOURNAL_ENTRY.`as`("je")
        val line = JOURNAL_LINE.`as`("jl")
        val account = GL_ACCOUNT.`as`("ga")
        val net = DSL.sum(signedDebit(line))
        val primary = DSL.min(entry.ENTRY_NUMBER)
        return dsl
            .select(entry.POSTING_REQUEST_ID, primary, net)
            .from(line)
            .join(entry)
            .on(entry.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(entry.ID.eq(line.JOURNAL_ENTRY_ID))
            .join(account)
            .on(account.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(account.ID.eq(line.GL_ACCOUNT_ID))
            .where(line.ORGANISATION_ID.eq(organisationId))
            .and(account.DESIGNATION.eq(INTER_BRANCH))
            .and(entry.POSTING_DATE.between(from, to))
            .groupBy(entry.POSTING_REQUEST_ID)
            .having(net.ne(BigDecimal.ZERO))
            .orderBy(primary, entry.POSTING_REQUEST_ID)
            .limit(limit)
            .fetch { record ->
                InterBranchFinding(
                    postingRequestId = requireNotNull(record.value1()),
                    primaryEntryNumber = requireNotNull(record.value2()),
                    net = requireNotNull(record.value3()),
                )
            }
    }

    /** A line's functional amount as debit minus credit, as `inter-branch-net-zero.sql` sums. */
    private fun signedDebit(line: JournalLine): Field<BigDecimal?> =
        DSL
            .`when`(line.DIRECTION.eq(DEBIT), line.FUNCTIONAL_AMOUNT)
            .otherwise(line.FUNCTIONAL_AMOUNT.neg())

    /** What a journal holds on the `FX_REALISED` account, credit minus debit. */
    private fun actualRealisedNet(
        line: JournalLine,
        account: GlAccount,
    ): Field<BigDecimal?> =
        DSL.coalesce(
            DSL.sum(signedCredit(line)).filterWhere(account.DESIGNATION.eq(FX_REALISED)),
            BigDecimal.ZERO,
        )

    /** What its restated lines require the realised account to hold, credit minus debit. */
    private fun expectedRealisedNet(line: JournalLine): Field<BigDecimal?> =
        DSL.coalesce(
            DSL
                .sum(
                    DSL
                        .`when`(
                            line.DIRECTION.eq(CREDIT),
                            line.MARKET_FUNCTIONAL_AMOUNT.minus(line.FUNCTIONAL_AMOUNT),
                        ).otherwise(
                            line.FUNCTIONAL_AMOUNT.minus(line.MARKET_FUNCTIONAL_AMOUNT),
                        ),
                ).filterWhere(line.MARKET_FUNCTIONAL_AMOUNT.isNotNull),
            BigDecimal.ZERO,
        )

    /** The net the journal [reverses] holds on the `FX_REALISED` account, `0` when none. */
    private fun originalRealisedNet(
        organisationId: UUID,
        reverses: Field<UUID?>,
    ): Field<BigDecimal> {
        val line = JOURNAL_LINE.`as`("ol")
        val account = GL_ACCOUNT.`as`("oa")
        return DSL
            .field(
                dsl
                    .select(DSL.coalesce(DSL.sum(signedCredit(line)), BigDecimal.ZERO))
                    .from(line)
                    .join(account)
                    .on(account.ORGANISATION_ID.eq(line.ORGANISATION_ID))
                    .and(account.ID.eq(line.GL_ACCOUNT_ID))
                    .where(line.ORGANISATION_ID.eq(organisationId))
                    .and(line.JOURNAL_ENTRY_ID.eq(reverses))
                    .and(account.DESIGNATION.eq(FX_REALISED)),
            )
    }

    /**
     * `fiscal-year-close-zero-pnl.sql` (#370, ADR 0059), for the newest year whose final period is
     * `CLOSED` or `LOCKED`: the signed functional balance of every branch scope and income or
     * expense account at the year's last day, the non-zero ones listed (head office, a `NULL`
     * branch, is a scope of its own).
     */
    override fun yearCloseResidue(
        organisationId: UUID,
        limit: Int,
    ): YearCloseResidue? {
        val (yearId, endDate) = newestClosedYear(organisationId) ?: return null
        val line = JOURNAL_LINE.`as`("jl")
        val account = GL_ACCOUNT.`as`("ga")
        val balance =
            DSL.sum(
                DSL
                    .`when`(line.DIRECTION.eq(DEBIT), line.FUNCTIONAL_AMOUNT)
                    .otherwise(line.FUNCTIONAL_AMOUNT.neg()),
            )
        val findings =
            dsl
                .select(
                    line.BRANCH_ID,
                    line.GL_ACCOUNT_ID,
                    account.ACCOUNT_CODE,
                    account.ACCOUNT_CLASS,
                    balance,
                ).from(line)
                .join(account)
                .on(account.ORGANISATION_ID.eq(line.ORGANISATION_ID))
                .and(account.ID.eq(line.GL_ACCOUNT_ID))
                .and(account.ACCOUNT_CLASS.`in`(PROFIT_AND_LOSS_CLASSES))
                .where(line.ORGANISATION_ID.eq(organisationId))
                .and(line.POSTING_DATE.le(endDate))
                .groupBy(
                    line.BRANCH_ID,
                    line.GL_ACCOUNT_ID,
                    account.ACCOUNT_CODE,
                    account.ACCOUNT_CLASS,
                ).having(balance.ne(BigDecimal.ZERO))
                .orderBy(line.BRANCH_ID.asc().nullsFirst(), account.ACCOUNT_CODE)
                .limit(limit)
                .fetch { record ->
                    YearCloseFinding(
                        branchId = record[line.BRANCH_ID],
                        glAccountId = requireNotNull(record[line.GL_ACCOUNT_ID]),
                        accountCode = requireNotNull(record[account.ACCOUNT_CODE]),
                        accountClass = requireNotNull(record[account.ACCOUNT_CLASS]),
                        signedBalance = requireNotNull(record[balance]),
                    )
                }
        return YearCloseResidue(yearId, endDate, findings)
    }

    /** The id and last day of the tenant's newest year whose final period is closed or locked. */
    private fun newestClosedYear(organisationId: UUID): Pair<UUID, LocalDate>? {
        val year = ACCOUNTING_FISCAL_YEAR
        val period = ACCOUNTING_FISCAL_PERIOD
        val closed =
            dsl
                .select(year.ID, year.END_DATE)
                .from(year)
                .where(year.ORGANISATION_ID.eq(organisationId))
                .andExists(
                    DSL
                        .selectOne()
                        .from(period)
                        .where(period.ORGANISATION_ID.eq(year.ORGANISATION_ID))
                        .and(period.FISCAL_YEAR_ID.eq(year.ID))
                        .and(period.END_DATE.eq(year.END_DATE))
                        .and(period.STATUS.`in`(CLOSED_PERIOD_STATUSES)),
                ).orderBy(year.END_DATE.desc())
                .limit(1)
                .fetchOne() ?: return null
        return requireNotNull(closed[year.ID]) to requireNotNull(closed[year.END_DATE])
    }

    /** Credit positive, debit negative: the signed net the realised proof sums. */
    private fun signedCredit(line: JournalLine): Field<BigDecimal?> =
        DSL
            .`when`(line.DIRECTION.eq(CREDIT), line.FUNCTIONAL_AMOUNT)
            .otherwise(line.FUNCTIONAL_AMOUNT.neg())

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
        const val FX_REALISED = "FX_REALISED"
        const val INTER_BRANCH = "INTER_BRANCH"
        const val REVERSAL = "REVERSAL"
        const val CLOSING = "CLOSING"
        const val OPENING = "OPENING"
    }
}

/** The rule-version statuses that govern a posting; any other cites an unapproved version. */
private val APPROVED_VERSION_STATUSES = listOf("ACTIVE", "SUPERSEDED", "RETIRED")

/** The final-period statuses that make a fiscal year closed. */
private val CLOSED_PERIOD_STATUSES = listOf("CLOSED", "LOCKED")

/** The account classes a year-end close clears. */
private val PROFIT_AND_LOSS_CLASSES = listOf("INCOME", "EXPENSE")
