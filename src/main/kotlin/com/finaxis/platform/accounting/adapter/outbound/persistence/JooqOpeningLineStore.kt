package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.opening.OpeningLineStore
import com.finaxis.platform.accounting.application.opening.OpeningTotals
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.tables.records.OpeningBalanceLineRecord
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_LINE
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The jOOQ store of an opening batch's lines (#520, ADR 0061 D4). A line is written whole, with
 * its rate and functional amount (R6); [replace] rewrites the draft's set in one transaction.
 */
@Repository
class JooqOpeningLineStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : OpeningLineStore {
    override fun linesOf(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningLine> =
        dsl
            .selectFrom(OPENING_BALANCE_LINE)
            .where(OPENING_BALANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(OPENING_BALANCE_LINE.BATCH_ID.eq(batchId))
            .orderBy(OPENING_BALANCE_LINE.LINE_NUMBER.asc())
            .fetch()
            .map(::toLine)

    override fun page(
        organisationId: UUID,
        batchId: UUID,
        offset: Long,
        limit: Int,
    ): List<OpeningLine> =
        dsl
            .selectFrom(OPENING_BALANCE_LINE)
            .where(OPENING_BALANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(OPENING_BALANCE_LINE.BATCH_ID.eq(batchId))
            .orderBy(OPENING_BALANCE_LINE.LINE_NUMBER.asc())
            .offset(offset)
            .limit(limit)
            .fetch()
            .map(::toLine)

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningTotals {
        val debit =
            DSL.sum(
                DSL
                    .`when`(
                        OPENING_BALANCE_LINE.DIRECTION.eq(PostingSide.DEBIT.name),
                        OPENING_BALANCE_LINE.FUNCTIONAL_AMOUNT,
                    ).otherwise(BigDecimal.ZERO),
            )
        val credit =
            DSL.sum(
                DSL
                    .`when`(
                        OPENING_BALANCE_LINE.DIRECTION.eq(PostingSide.CREDIT.name),
                        OPENING_BALANCE_LINE.FUNCTIONAL_AMOUNT,
                    ).otherwise(BigDecimal.ZERO),
            )
        val record =
            dsl
                .select(DSL.count(), debit, credit)
                .from(OPENING_BALANCE_LINE)
                .where(OPENING_BALANCE_LINE.ORGANISATION_ID.eq(organisationId))
                .and(OPENING_BALANCE_LINE.BATCH_ID.eq(batchId))
                .fetchOne()
        val row = requireNotNull(record) { "an aggregate returns one row" }
        return OpeningTotals(
            lineCount = row.value1().toLong(),
            totalDebit = row.value2() ?: BigDecimal.ZERO,
            totalCredit = row.value3() ?: BigDecimal.ZERO,
        )
    }

    override fun replace(
        organisationId: UUID,
        batchId: UUID,
        lines: List<OpeningLine>,
        actorId: UUID,
    ) {
        dsl
            .deleteFrom(OPENING_BALANCE_LINE)
            .where(OPENING_BALANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(OPENING_BALANCE_LINE.BATCH_ID.eq(batchId))
            .execute()
        val now = OffsetDateTime.now(clock)
        lines.chunked(INSERT_BATCH).forEach { chunk ->
            val step =
                chunk.fold(dsl.insertInto(OPENING_BALANCE_LINE, COLUMNS)) { acc, line ->
                    acc.values(
                        organisationId,
                        batchId,
                        line.lineNumber,
                        line.branchId,
                        line.accountId,
                        line.currencyCode,
                        line.side.name,
                        line.amount,
                        line.functionalPerUnitRate,
                        line.functionalAmount,
                        line.subledgerItemCount,
                        now,
                        actorId,
                        now,
                        actorId,
                    )
                }
            step.execute()
        }
    }

    private fun toLine(row: OpeningBalanceLineRecord): OpeningLine =
        OpeningLine(
            lineNumber = row.lineNumber.requireValue(),
            branchId = row.branchId,
            accountId = row.glAccountId.requireValue(),
            side = PostingSide.valueOf(row.direction.requireValue()),
            amount = row.amount.requireValue(),
            currencyCode = row.currencyCode.requireValue().trim(),
            functionalPerUnitRate = row.exchangeRate.requireValue(),
            functionalAmount = row.functionalAmount.requireValue(),
            subledgerItemCount = row.subledgerItemCount,
        )

    private companion object {
        /** The columns of a multi-row insert, in the order its values are given. */
        val COLUMNS: List<Field<*>> =
            listOf(
                OPENING_BALANCE_LINE.ORGANISATION_ID,
                OPENING_BALANCE_LINE.BATCH_ID,
                OPENING_BALANCE_LINE.LINE_NUMBER,
                OPENING_BALANCE_LINE.BRANCH_ID,
                OPENING_BALANCE_LINE.GL_ACCOUNT_ID,
                OPENING_BALANCE_LINE.CURRENCY_CODE,
                OPENING_BALANCE_LINE.DIRECTION,
                OPENING_BALANCE_LINE.AMOUNT,
                OPENING_BALANCE_LINE.EXCHANGE_RATE,
                OPENING_BALANCE_LINE.FUNCTIONAL_AMOUNT,
                OPENING_BALANCE_LINE.SUBLEDGER_ITEM_COUNT,
                OPENING_BALANCE_LINE.CREATED_AT,
                OPENING_BALANCE_LINE.CREATED_BY,
                OPENING_BALANCE_LINE.UPDATED_AT,
                OPENING_BALANCE_LINE.UPDATED_BY,
            )

        /** Lines per multi-row insert (ADR 0061 D4). */
        const val INSERT_BATCH = 500
    }
}
