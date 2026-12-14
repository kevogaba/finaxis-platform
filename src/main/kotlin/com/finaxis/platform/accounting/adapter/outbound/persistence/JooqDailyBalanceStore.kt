package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.AffectedSeries
import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.DailyBalanceRow
import com.finaxis.platform.accounting.application.balances.DailyBalanceStore
import com.finaxis.platform.accounting.application.balances.DailyMovement
import com.finaxis.platform.accounting.application.balances.LedgerMovementSource
import com.finaxis.platform.accounting.application.balances.OpeningChainBreak
import com.finaxis.platform.accounting.application.balances.ProjectionDrift
import com.finaxis.platform.accounting.application.balances.SignedBalances
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.BatchBindStep
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The operand of the as-of read's `MIN`: `posting_date`, and for a read bounded by `business_date`
 * not a bare column.
 *
 * `MIN(posting_date)` is rewritten by PostgreSQL into an ordered walk of
 * `idx_journal_entry_posting_date` that filters on `business_date`, and which of that and the
 * index-only range scan on `idx_journal_entry_business_date` it picks is a cost estimate that
 * moves with the visibility map. The walk reads a tenant's whole posting history (issue #234:
 * 49,728 rows filtered, ~50k blocks). `+ 0` keeps the value and takes away the rewrite, so a
 * bounded aggregate always runs over the range scan V14 built for it. Unbounded, the rewrite is
 * the right plan: the first entry of the posting-date index, one probe. Both as-of queries use it.
 */
internal fun earliestPostingDate(bounded: Boolean): Field<LocalDate> =
    if (bounded) {
        DSL.field("{0} + 0", SQLDataType.LOCALDATE, JOURNAL_ENTRY.POSTING_DATE)
    } else {
        JOURNAL_ENTRY.POSTING_DATE
    }

/** The batch's one prepared statement: every column of a projection row, bound per row. */
private fun insertTemplate(dsl: DSLContext): BatchBindStep =
    dsl.batch(
        dsl
            .insertInto(
                GL_ACCOUNT_DAILY_BALANCE,
                GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID,
                GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID,
                GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID,
                GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE,
                GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE,
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE,
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT,
                GL_ACCOUNT_DAILY_BALANCE.BUILT_AT,
                GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE,
            ).values(
                null as UUID?,
                null as UUID?,
                null as UUID?,
                null as String?,
                null as LocalDate?,
                null as BigDecimal?,
                null as BigDecimal?,
                null as BigDecimal?,
                null as String?,
                null as BigDecimal?,
                null as BigDecimal?,
                null as BigDecimal?,
                null as Int?,
                null as OffsetDateTime?,
                null as LocalDate?,
            ),
    )

private fun branchMatches(
    field: Field<UUID?>,
    branchId: UUID?,
): Condition = branchId?.let { field.eq(it) } ?: field.isNull

/**
 * The projection's persistence, and the `journal_line` aggregates it is rebuilt from.
 *
 * Both halves live here on purpose. The rebuild query is not an incidental detail of how the
 * projection is stored — it *is* the projection's definition (`INV-13`), and keeping the read of
 * the source beside the write of the derived rows makes a change to one that forgets the other
 * visible in one file.
 *
 * Every aggregate is bounded by tenant, account and a date, and is served by
 * `idx_journal_line_account_date`, whose `INCLUDE` list carries `direction`, `functional_amount`
 * and `branch_id` — so the grouping never leaves the index. `functional_currency_code` is
 * deliberately not grouped on anywhere except the drift proof: it is in neither the index key nor
 * its `INCLUDE` list, so a `GROUP BY` over it would force a heap fetch for every line in range.
 *
 * **`amount` is read only for a foreign-currency account** (ADR 0053 decision 3). It is outside the
 * index's `INCLUDE` list, so summing it costs a heap fetch per line; a functional-currency account
 * converts at par, so its own-currency figures are its functional ones and its reads stay
 * index-only. The drift proof reads every account's `amount`, as it already pays the heap for
 * `functional_currency_code`.
 */
@Component
class JooqDailyBalanceStore(
    private val dsl: DSLContext,
) : DailyBalanceStore,
    LedgerMovementSource {
    override fun seriesAffectedBetween(
        organisationId: UUID,
        fromBusinessDate: LocalDate,
        toBusinessDate: LocalDate,
        functionalCurrency: String,
    ): List<AffectedSeries> =
        dsl
            .select(
                JOURNAL_LINE.GL_ACCOUNT_ID,
                JOURNAL_LINE.BRANCH_ID,
                DSL.min(JOURNAL_LINE.POSTING_DATE).`as`(EARLIEST),
            ).from(JOURNAL_LINE)
            .join(JOURNAL_ENTRY)
            .on(JOURNAL_LINE.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
            .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID))
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.BUSINESS_DATE.between(fromBusinessDate, toBusinessDate))
            .groupBy(JOURNAL_LINE.GL_ACCOUNT_ID, JOURNAL_LINE.BRANCH_ID)
            .fetch { record ->
                AffectedSeries(
                    key =
                        BalanceKey(
                            organisationId = organisationId,
                            accountId = record[JOURNAL_LINE.GL_ACCOUNT_ID].requireValue(),
                            branchId = record[JOURNAL_LINE.BRANCH_ID],
                            currencyCode = functionalCurrency,
                        ),
                    fromDate = record.get(EARLIEST, LocalDate::class.java).requireValue(),
                )
            }

    override fun lastRowBefore(
        key: BalanceKey,
        before: LocalDate,
    ): DailyBalanceRow? = latestRow(key, GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.lt(before))

    override fun latestRowAsOf(
        key: BalanceKey,
        asOfDate: LocalDate,
    ): DailyBalanceRow? = latestRow(key, GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.le(asOfDate))

    override fun seriesOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
    ): List<BalanceKey> =
        dsl
            .selectDistinct(
                GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID,
                GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE,
            ).from(GL_ACCOUNT_DAILY_BALANCE)
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(accountId))
            .and(
                branchId
                    ?.let { GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID.eq(it) }
                    ?: DSL.noCondition(),
            ).fetch { record ->
                BalanceKey(
                    organisationId = organisationId,
                    accountId = accountId,
                    branchId = record[GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID],
                    currencyCode =
                        record[GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE].requireValue().trim(),
                )
            }

    override fun movementsFrom(
        key: BalanceKey,
        fromDate: LocalDate,
        accountCurrency: String,
    ): List<DailyMovement> {
        val foreign = accountCurrency != key.currencyCode
        return dsl
            .select(
                listOf<Field<*>>(JOURNAL_LINE.POSTING_DATE, debitSum(), creditSum()) +
                    accountCurrencySums(foreign) +
                    DSL.count().`as`(LINES),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(key.organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(key.accountId))
            .and(JOURNAL_LINE.POSTING_DATE.ge(fromDate))
            .and(branchMatches(JOURNAL_LINE.BRANCH_ID, key.branchId))
            .groupBy(JOURNAL_LINE.POSTING_DATE)
            .orderBy(JOURNAL_LINE.POSTING_DATE)
            .fetch { record -> movementOf(key, accountCurrency, foreign, record) }
    }

    override fun projectionWatermark(organisationId: UUID): LocalDate? =
        dsl
            .select(DSL.max(GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE))
            .from(GL_ACCOUNT_DAILY_BALANCE)
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(organisationId))
            .fetchOne(0, LocalDate::class.java)

    override fun signedMovement(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        afterDate: LocalDate,
        toDate: LocalDate,
    ): SignedBalances =
        dsl
            .select(
                DSL.coalesce(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT), BigDecimal.ZERO),
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(JOURNAL_LINE.POSTING_DATE.le(toDate))
            .and(JOURNAL_LINE.POSTING_DATE.gt(afterDate))
            .and(
                branchId
                    ?.let { JOURNAL_LINE.BRANCH_ID.eq(it) }
                    ?: DSL.noCondition(),
            ).fetchOne()
            ?.let { SignedBalances(it.value1() ?: BigDecimal.ZERO, it.value2() ?: BigDecimal.ZERO) }
            ?: SignedBalances(BigDecimal.ZERO, BigDecimal.ZERO)

    /**
     * `MIN(posting_date)` over the journals recorded after the watermark.
     *
     * The header table and not `journal_line`, because `business_date` lives only on the header -
     * a line denormalises the columns its read-path indexes are keyed on and nothing else. With a
     * null watermark the predicate is dropped and the answer is the tenant's first posting date,
     * which is the right answer for a tenant whose projection has never been built.
     */
    override fun earliestPostingDateRecordedAfter(
        organisationId: UUID,
        afterBusinessDate: LocalDate?,
    ): LocalDate? =
        dsl
            .select(DSL.min(earliestPostingDate(afterBusinessDate != null)))
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(
                afterBusinessDate
                    ?.let { JOURNAL_ENTRY.BUSINESS_DATE.ge(it) }
                    ?: DSL.noCondition(),
            ).fetchOne(0, LocalDate::class.java)

    override fun journalSeriesOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        functionalCurrency: String,
    ): List<BalanceKey> =
        dsl
            .selectDistinct(JOURNAL_LINE.BRANCH_ID)
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(
                branchId
                    ?.let { JOURNAL_LINE.BRANCH_ID.eq(it) }
                    ?: DSL.noCondition(),
            ).fetch { record ->
                BalanceKey(
                    organisationId = organisationId,
                    accountId = accountId,
                    branchId = record[JOURNAL_LINE.BRANCH_ID],
                    currencyCode = functionalCurrency,
                )
            }

    override fun movementsForAccountFrom(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        functionalCurrency: String,
        accountCurrency: String,
    ): List<DailyMovement> {
        val foreign = accountCurrency != functionalCurrency
        return dsl
            .select(
                listOf<Field<*>>(
                    JOURNAL_LINE.BRANCH_ID,
                    JOURNAL_LINE.POSTING_DATE,
                    debitSum(),
                    creditSum(),
                ) + accountCurrencySums(foreign) + DSL.count().`as`(LINES),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(JOURNAL_LINE.POSTING_DATE.ge(fromDate))
            .groupBy(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.POSTING_DATE)
            .orderBy(JOURNAL_LINE.POSTING_DATE)
            .fetch { record ->
                movementOf(
                    BalanceKey(
                        organisationId = organisationId,
                        accountId = accountId,
                        branchId = record[JOURNAL_LINE.BRANCH_ID],
                        currencyCode = functionalCurrency,
                    ),
                    accountCurrency,
                    foreign,
                    record,
                )
            }
    }

    /**
     * One day's movement from a grouped record, whose own-currency sums are present only when
     * [foreign]; otherwise they are the functional sums, exact because a functional-currency line
     * converts at par.
     */
    private fun movementOf(
        key: BalanceKey,
        accountCurrency: String,
        foreign: Boolean,
        record: Record,
    ): DailyMovement {
        val debit = record.get(DEBIT, BigDecimal::class.java) ?: BigDecimal.ZERO
        val credit = record.get(CREDIT, BigDecimal::class.java) ?: BigDecimal.ZERO
        return DailyMovement(
            key = key,
            postingDate = record[JOURNAL_LINE.POSTING_DATE].requireValue(),
            accountCurrencyCode = accountCurrency,
            debitFunctional = debit,
            creditFunctional = credit,
            debitAccountCurrency =
                if (foreign) {
                    record.get(DEBIT_ACCOUNT, BigDecimal::class.java) ?: BigDecimal.ZERO
                } else {
                    debit
                },
            creditAccountCurrency =
                if (foreign) {
                    record.get(CREDIT_ACCOUNT, BigDecimal::class.java) ?: BigDecimal.ZERO
                } else {
                    credit
                },
            lineCount = record.get(LINES, Int::class.java) ?: 0,
        )
    }

    override fun earliestBusinessDate(organisationId: UUID): LocalDate? =
        dsl
            .select(DSL.min(JOURNAL_ENTRY.BUSINESS_DATE))
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .fetchOne(0, LocalDate::class.java)

    override fun signedBalanceBefore(
        key: BalanceKey,
        before: LocalDate,
        accountCurrency: String,
    ): SignedBalances {
        val foreign = accountCurrency != key.currencyCode
        val functional =
            DSL.coalesce(
                DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT),
                BigDecimal.ZERO,
            )
        // `journal_line` has no generated signed own-currency column, and adding one would rewrite
        // the ledger's largest table, so the sign is applied here.
        val own =
            DSL.coalesce(
                DSL.sum(
                    DSL
                        .case_()
                        .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                        .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                ),
                BigDecimal.ZERO,
            )
        val record =
            dsl
                .select(if (foreign) listOf(functional, own) else listOf(functional))
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(key.organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(key.accountId))
                .and(JOURNAL_LINE.POSTING_DATE.lt(before))
                .and(branchMatches(JOURNAL_LINE.BRANCH_ID, key.branchId))
                .fetchOne()
        val signedFunctional = record?.get(0, BigDecimal::class.java) ?: BigDecimal.ZERO
        return SignedBalances(
            functional = signedFunctional,
            accountCurrency =
                if (foreign) {
                    record?.get(1, BigDecimal::class.java) ?: BigDecimal.ZERO
                } else {
                    signedFunctional
                },
        )
    }

    override fun deleteFrom(
        key: BalanceKey,
        fromDate: LocalDate,
    ): Int =
        dsl
            .deleteFrom(GL_ACCOUNT_DAILY_BALANCE)
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(key.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(key.accountId))
            .and(branchMatches(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, key.branchId))
            .and(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE.eq(key.currencyCode))
            .and(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.ge(fromDate))
            .execute()

    override fun insertAll(
        rows: List<DailyBalanceRow>,
        builtAt: Instant,
        builtForBusinessDate: LocalDate,
    ) {
        if (rows.isEmpty()) {
            return
        }
        val stamped = OffsetDateTime.ofInstant(builtAt, ZoneOffset.UTC)
        // One prepared statement executed once per row, rather than a multi-row VALUES list built
        // by calling `values(...)` in a loop and discarding what it returns. jOOQ's builder happens
        // to be mutable, so the discarding form works today; a batch says what it means and does
        // not depend on that.
        insertTemplate(dsl)
            .let { template ->
                rows.fold(template) { batch, row ->
                    batch.bind(
                        row.key.organisationId,
                        row.key.accountId,
                        row.key.branchId,
                        row.key.currencyCode,
                        row.postingDate,
                        row.openingSignedFunctional,
                        row.debitFunctional,
                        row.creditFunctional,
                        row.accountCurrencyCode,
                        row.openingSignedAccountCurrency,
                        row.debitAccountCurrency,
                        row.creditAccountCurrency,
                        row.lineCount,
                        stamped,
                        builtForBusinessDate,
                    )
                }
            }.execute()
    }

    /**
     * The proof, as a `FULL OUTER JOIN` between the stored rows and the rebuild aggregate.
     *
     * The join has to be full rather than inner because the two failure directions are opposite: a
     * day the journal has and the projection does not is a build that never ran, and a day the
     * projection has and the journal does not is a phantom that would be added into a balance. An
     * inner join sees neither, and would report a sound projection for both.
     *
     * This is the one place `functional_currency_code` **is** grouped on. A proof runs per period
     * rather than per rollover, so it can afford the heap fetch, and it is where a tenant that
     * somehow held two functional currencies would show up as a mismatch rather than as a silently
     * merged sum.
     */
    override fun openingChainBreaks(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): List<OpeningChainBreak> =
        dsl
            // Schema-qualified: platform_runtime leads the pool's search_path (#391, V42).
            .resultQuery(
                OPENING_CHAIN_SQL,
                organisationId,
                accountId,
                toDate,
                fromDate,
            ).fetch { record ->
                OpeningChainBreak(
                    key =
                        BalanceKey(
                            organisationId = organisationId,
                            accountId = accountId,
                            branchId = record.get("branch_id", UUID::class.java),
                            currencyCode =
                                record.get("currency_code", String::class.java).requireValue(),
                        ),
                    postingDate = record.get("posting_date", LocalDate::class.java).requireValue(),
                    recordedOpening =
                        record
                            .get("opening_signed_functional", BigDecimal::class.java)
                            .requireValue(),
                    expectedOpening =
                        record.get("expected_opening", BigDecimal::class.java).requireValue(),
                    recordedOpeningAccountCurrency =
                        record
                            .get("opening_signed_account_currency", BigDecimal::class.java)
                            .requireValue(),
                    expectedOpeningAccountCurrency =
                        record
                            .get("expected_opening_account_currency", BigDecimal::class.java)
                            .requireValue(),
                )
            }

    override fun drift(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): List<ProjectionDrift> {
        val stored = storedSide(organisationId, accountId, fromDate, toDate)
        val rebuilt = rebuiltSide(organisationId, accountId, fromDate, toDate)
        val sides = DriftSides(stored, rebuilt)
        return dsl
            .select(sides.selected)
            .from(stored)
            .fullOuterJoin(rebuilt)
            // Plain equality on every condition, and a null-free branch key to make that possible.
            // PostgreSQL rejects a FULL JOIN whose conditions are not hash- or merge-joinable, and
            // `IS NOT DISTINCT FROM` is neither - so the obvious way to write this proof does not
            // execute at all. Coalescing the nullable branch to a sentinel keeps head office
            // matching head office without it.
            .on(sides.storedBranchKey.eq(sides.journalBranchKey))
            .and(sides.storedCurrency.eq(sides.journalCurrency))
            .and(sides.storedAccountCurrency.eq(sides.journalAccountCurrency))
            .and(sides.storedDate.eq(sides.journalDate))
            .where(sides.disagreement)
            .fetch { sides.toDrift(organisationId, accountId, it) }
    }

    /**
     * The two sides of the proof's join, with their fields resolved once.
     *
     * A holder rather than two dozen locals inside [drift], because the same fields are needed
     * three times over - in the projection, in the join predicate and in the mapper - and repeating
     * `stored.field(...)` at each site is where a mismatched pair would hide.
     */
    private class DriftSides(
        stored: Table<*>,
        rebuilt: Table<*>,
    ) {
        val storedBranch = stored.field(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID).requireValue()
        val storedBranchKey = stored.field(BRANCH_KEY, UUID::class.java).requireValue()
        val storedCurrency = stored.field(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE).requireValue()
        val storedDate = stored.field(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE).requireValue()
        val storedDebit = stored.field(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL).requireValue()
        val storedCredit = stored.field(GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL).requireValue()
        val storedLines = stored.field(GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT).requireValue()
        val storedAccountCurrency =
            stored.field(GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE).requireValue()
        val storedDebitOwn =
            stored.field(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY).requireValue()
        val storedCreditOwn =
            stored.field(GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY).requireValue()
        val journalBranch = rebuilt.field(JOURNAL_LINE.BRANCH_ID).requireValue()
        val journalBranchKey = rebuilt.field(BRANCH_KEY, UUID::class.java).requireValue()
        val journalCurrency = rebuilt.field(JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE).requireValue()
        val journalDate = rebuilt.field(JOURNAL_LINE.POSTING_DATE).requireValue()
        val journalDebit = rebuilt.field(DEBIT, BigDecimal::class.java).requireValue()
        val journalCredit = rebuilt.field(CREDIT, BigDecimal::class.java).requireValue()
        val journalLines = rebuilt.field(LINES, Int::class.java).requireValue()
        val journalAccountCurrency = rebuilt.field(LINE_CURRENCY, String::class.java).requireValue()
        val journalDebitOwn = rebuilt.field(DEBIT_ACCOUNT, BigDecimal::class.java).requireValue()
        val journalCreditOwn = rebuilt.field(CREDIT_ACCOUNT, BigDecimal::class.java).requireValue()

        /** Every field the proof returns, in the order the mapper reads them. */
        val selected =
            listOf(
                storedBranch,
                storedCurrency,
                storedDate,
                storedDebit,
                storedCredit,
                storedLines,
                journalBranch,
                journalCurrency,
                journalDate,
                journalDebit,
                journalCredit,
                journalLines,
                storedAccountCurrency,
                storedDebitOwn,
                storedCreditOwn,
                journalAccountCurrency,
                journalDebitOwn,
                journalCreditOwn,
            )

        /**
         * The ways the two sides can disagree.
         *
         * The first two disjuncts are what a plain inner join would lose: a day the journal has and
         * the projection does not is a build that never ran, and a day the projection has and the
         * journal does not is a phantom that would be added into a balance. The own-currency sums
         * are compared beside the functional ones, so a row whose functional figures agree and
         * whose own-currency figures do not is drift; a line in a currency the row does not name
         * does not join, so it surfaces as one of the first two.
         */
        val disagreement: Condition =
            storedDate
                .isNull
                .or(journalDate.isNull)
                .or(storedDebit.ne(journalDebit))
                .or(storedCredit.ne(journalCredit))
                .or(storedLines.ne(journalLines))
                .or(storedDebitOwn.ne(journalDebitOwn))
                .or(storedCreditOwn.ne(journalCreditOwn))

        /** One disagreeing row, taking its identity from whichever side produced it. */
        fun toDrift(
            organisationId: UUID,
            accountId: UUID,
            record: Record,
        ) = ProjectionDrift(
            key =
                BalanceKey(
                    organisationId = organisationId,
                    accountId = accountId,
                    branchId = record[storedBranch] ?: record[journalBranch],
                    currencyCode =
                        (record[storedCurrency] ?: record[journalCurrency]).requireValue().trim(),
                ),
            postingDate = (record[storedDate] ?: record[journalDate]).requireValue(),
            projectedDebit = record[storedDebit],
            projectedCredit = record[storedCredit],
            projectedLineCount = record[storedLines],
            journalDebit = record[journalDebit],
            journalCredit = record[journalCredit],
            journalLineCount = record[journalLines],
            projectedAccountCurrencyCode = record[storedAccountCurrency]?.trim(),
            projectedDebitAccountCurrency = record[storedDebitOwn],
            projectedCreditAccountCurrency = record[storedCreditOwn],
            journalAccountCurrencyCode = record[journalAccountCurrency]?.trim(),
            journalDebitAccountCurrency = record[journalDebitOwn],
            journalCreditAccountCurrency = record[journalCreditOwn],
        )
    }

    /**
     * The journal aggregate the projection is supposed to equal, as a derived table.
     *
     * This is the one place `functional_currency_code` **is** grouped on, and the one place a
     * line's own `currency_code` and `amount` are read for every account. A proof runs per period
     * rather than per rollover, so it can afford the heap fetch the grouping costs, and it is where
     * a tenant that somehow held two functional currencies, or an account holding a line in
     * another currency than its own, would surface as a mismatch rather than as a silently
     * merged sum.
     */
    private fun rebuiltSide(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ) = dsl
        .select(
            JOURNAL_LINE.BRANCH_ID,
            DSL.coalesce(JOURNAL_LINE.BRANCH_ID, HEAD_OFFICE_KEY).`as`(BRANCH_KEY),
            JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE,
            JOURNAL_LINE.CURRENCY_CODE.`as`(LINE_CURRENCY),
            JOURNAL_LINE.POSTING_DATE,
            debitSum(),
            creditSum(),
            debitAccountSum(),
            creditAccountSum(),
            DSL.count().`as`(LINES),
        ).from(JOURNAL_LINE)
        .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
        .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
        .and(JOURNAL_LINE.POSTING_DATE.between(fromDate, toDate))
        .groupBy(
            JOURNAL_LINE.BRANCH_ID,
            JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE,
            JOURNAL_LINE.CURRENCY_CODE,
            JOURNAL_LINE.POSTING_DATE,
        ).asTable(DSL.name("journal"))

    /** The projected rows over the same bounded range, as a derived table. */
    private fun storedSide(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ) = dsl
        .select(
            GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID,
            DSL.coalesce(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, HEAD_OFFICE_KEY).`as`(BRANCH_KEY),
            GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE,
            GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE,
            GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL,
            GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL,
            GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE,
            GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY,
            GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY,
            GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT,
        ).from(GL_ACCOUNT_DAILY_BALANCE)
        .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(organisationId))
        .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(accountId))
        .and(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.between(fromDate, toDate))
        .asTable(DSL.name("projected"))

    /**
     * `branch_id = ?` for a named branch, `branch_id IS NULL` for head office.
     *
     * **Never `IS NOT DISTINCT FROM`**, which expresses the same intent in one arm and cannot
     * qualify a btree index. PostgreSQL parses it as a `DistinctExpr` rather than an indexable
     * operator clause, so the branch drops out of the `Index Cond` and is re-checked as a heap
     * filter; every key column after it then stops being an equality-bound prefix, and the
     * `ORDER BY posting_date DESC LIMIT 1` probe that should stop at the first row degrades into a
     * scan and sort of the account's whole cross-branch, cross-currency history. Measured against a
     * 328k-row projection: 4 shared buffers for this form, 820 and a top-N heapsort for the other,
     * with 14,680 rows discarded by the filter. The cost grows with retention — the exact cost
     * `gl_account_daily_balance` exists to remove.
     *
     * The two arms are disjoint and total, because `NULLS NOT DISTINCT` on
     * `uq_gl_account_daily_balance_key` makes a null branch one key rather than many.
     *
     * One honest limit: the head-office arm *is* index-qualifiable, but `IS NULL` is not an
     * equality clause for pathkey purposes, so that arm still sorts the series rather than reading
     * backwards through it. It is bounded by one series' history instead of the account's whole
     * cross-branch history, which is the property the checkpoint depends on.
     */
    private fun latestRow(
        key: BalanceKey,
        dateBound: org.jooq.Condition,
    ): DailyBalanceRow? =
        dsl
            .select(
                GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE,
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL,
                GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE,
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY,
                GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT,
            ).from(GL_ACCOUNT_DAILY_BALANCE)
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(key.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(key.accountId))
            .and(branchMatches(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, key.branchId))
            .and(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE.eq(key.currencyCode))
            .and(dateBound)
            .orderBy(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.desc())
            .limit(1)
            .fetchOne { record: Record ->
                DailyBalanceRow(
                    key = key,
                    postingDate = record[GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE].requireValue(),
                    openingSignedFunctional =
                        record[GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL].requireValue(),
                    debitFunctional =
                        record[GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL].requireValue(),
                    creditFunctional =
                        record[GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL].requireValue(),
                    accountCurrencyCode =
                        record[GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE]
                            .requireValue()
                            .trim(),
                    openingSignedAccountCurrency =
                        record[GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY]
                            .requireValue(),
                    debitAccountCurrency =
                        record[GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY].requireValue(),
                    creditAccountCurrency =
                        record[GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY].requireValue(),
                    lineCount = record[GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT].requireValue(),
                )
            }

    private companion object {
        const val EARLIEST = "earliest"
        const val BRANCH_KEY = "branch_key"

        /**
         * The stand-in for a null `branch_id` in the proof's join key.
         *
         * The nil UUID, and safe as a sentinel because it cannot collide with a real branch: every
         * identifier in this schema is a `uuidv7`, whose leading 48 bits are a millisecond
         * timestamp and so are never all zero.
         */
        val HEAD_OFFICE_KEY: UUID = UUID(0L, 0L)
        const val DEBIT = "debit_functional"
        const val CREDIT = "credit_functional"
        const val DEBIT_ACCOUNT = "debit_account_currency"
        const val CREDIT_ACCOUNT = "credit_account_currency"
        const val LINE_CURRENCY = "line_currency_code"
        const val LINES = "line_count"

        /** The own-currency and functional opening chain, one `lag` per currency. */
        const val OPENING_CHAIN_SQL =
            """
            WITH chained AS (
                SELECT branch_id,
                       currency_code,
                       posting_date,
                       opening_signed_functional,
                       opening_signed_account_currency,
                       COALESCE(
                           pg_catalog.lag(closing_signed_functional) OVER (
                               PARTITION BY branch_id, currency_code
                               ORDER BY posting_date
                           ),
                           -- Scaled like the column it stands in for: a bare 0 comes back at
                           -- scale 0, and BigDecimal.equals is scale-sensitive, so a caller
                           -- comparing a genuine zero opening against this would disagree.
                           0::NUMERIC(23, 6)
                       ) AS expected_opening,
                       COALESCE(
                           pg_catalog.lag(closing_signed_account_currency) OVER (
                               PARTITION BY branch_id, currency_code
                               ORDER BY posting_date
                           ),
                           0::NUMERIC(23, 6)
                       ) AS expected_opening_account_currency
                FROM public.gl_account_daily_balance
                WHERE organisation_id = ?
                  AND gl_account_id = ?
                  AND posting_date <= ?
            )
            SELECT branch_id, currency_code, posting_date,
                   opening_signed_functional, expected_opening,
                   opening_signed_account_currency, expected_opening_account_currency
            FROM chained
            WHERE posting_date >= ?
              AND (opening_signed_functional IS DISTINCT FROM expected_opening
                OR opening_signed_account_currency
                       IS DISTINCT FROM expected_opening_account_currency)
            ORDER BY branch_id, currency_code, posting_date
            """

        /** The own-currency sums, which only a foreign-currency account's build reads. */
        fun accountCurrencySums(foreign: Boolean): List<Field<*>> =
            if (foreign) listOf(debitAccountSum(), creditAccountSum()) else emptyList()

        fun debitAccountSum() =
            DSL
                .coalesce(
                    DSL.sum(JOURNAL_LINE.AMOUNT).filterWhere(JOURNAL_LINE.DIRECTION.eq("DEBIT")),
                    BigDecimal.ZERO,
                ).`as`(DEBIT_ACCOUNT)

        fun creditAccountSum() =
            DSL
                .coalesce(
                    DSL.sum(JOURNAL_LINE.AMOUNT).filterWhere(JOURNAL_LINE.DIRECTION.eq("CREDIT")),
                    BigDecimal.ZERO,
                ).`as`(CREDIT_ACCOUNT)

        fun debitSum() =
            DSL
                .coalesce(
                    DSL.sum(JOURNAL_LINE.FUNCTIONAL_AMOUNT).filterWhere(
                        JOURNAL_LINE.DIRECTION.eq("DEBIT"),
                    ),
                    BigDecimal.ZERO,
                ).`as`(DEBIT)

        fun creditSum() =
            DSL
                .coalesce(
                    DSL.sum(JOURNAL_LINE.FUNCTIONAL_AMOUNT).filterWhere(
                        JOURNAL_LINE.DIRECTION.eq("CREDIT"),
                    ),
                    BigDecimal.ZERO,
                ).`as`(CREDIT)
    }
}
