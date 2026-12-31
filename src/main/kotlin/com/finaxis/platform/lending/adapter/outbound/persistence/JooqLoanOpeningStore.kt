package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanOpeningLineRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.opening.LoanOpeningBatch
import com.finaxis.platform.lending.application.opening.LoanOpeningStore
import com.finaxis.platform.lending.application.opening.LoanOpeningTotal
import com.finaxis.platform.lending.application.opening.NewLoanOpeningLine
import com.finaxis.platform.lending.application.opening.OldLoan
import com.finaxis.platform.lending.application.opening.OpeningFees
import com.finaxis.platform.lending.application.opening.OverduePart
import com.finaxis.platform.lending.application.opening.RemainingInstalments
import com.finaxis.platform.lending.application.opening.StatedLoanOpening
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record4
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** `loan_opening_line` (`V148`), always within one tenant. */
@Component
class JooqLoanOpeningStore(
    private val dsl: DSLContext,
) : LoanOpeningStore {
    override fun putLines(
        batch: LoanOpeningBatch,
        numbers: List<String>,
        lines: List<NewLoanOpeningLine>,
        actorId: UUID,
    ) {
        dsl
            .deleteFrom(LOAN_OPENING_LINE)
            .where(linesOf(batch))
            .and(LOAN_OPENING_LINE.LEGACY_NUMBER.`in`(numbers))
            .execute()
        val now = OffsetDateTime.now()
        dsl.batchInsert(lines.map { row(batch, it, actorId, now) }).execute()
    }

    override fun page(
        batch: LoanOpeningBatch,
        page: Int,
        size: Int,
    ): LendingPage<StatedLoanOpening> =
        LendingPage(
            items =
                select(linesOf(batch))
                    .orderBy(LOAN_OPENING_LINE.LEGACY_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::stated),
            totalItems = dsl.fetchCount(LOAN_OPENING_LINE, linesOf(batch)).toLong(),
        )

    override fun next(
        batch: LoanOpeningBatch,
        after: UUID?,
        limit: Int,
    ): List<StatedLoanOpening> =
        select(linesOf(batch).and(after?.let(LOAN_OPENING_LINE.ID::gt) ?: DSL.noCondition()))
            .orderBy(LOAN_OPENING_LINE.ID)
            .limit(limit)
            .fetch(::stated)

    override fun totals(batch: LoanOpeningBatch): List<LoanOpeningTotal> {
        val line = LOAN_OPENING_LINE
        val loans = DSL.count()
        val principal = DSL.sum(line.PRINCIPAL)
        val interest = DSL.sum(line.ACCRUED_INTEREST)
        val owing = DSL.count().filterWhere(line.ACCRUED_INTEREST.gt(BigDecimal.ZERO))
        val fees = DSL.sum(line.FEES_DUE.plus(line.PENALTY_DUE))
        return dsl
            .select(
                line.BRANCH_ID,
                LOAN_PRODUCT.CURRENCY_CODE,
                loans,
                principal,
                interest,
                owing,
                fees,
            ).from(line)
            .join(LOAN_PRODUCT)
            .on(productOfLine())
            .where(linesOf(batch))
            .groupBy(line.BRANCH_ID, LOAN_PRODUCT.CURRENCY_CODE)
            .orderBy(line.BRANCH_ID, LOAN_PRODUCT.CURRENCY_CODE)
            .fetch {
                LoanOpeningTotal(
                    branchId = checkNotNull(it.value1()),
                    currencyCode = checkNotNull(it.value2()),
                    loans = it.value3().toLong(),
                    principal = it.value4(),
                    accruedInterest = it.value5(),
                    owingInterest = it.value6().toLong(),
                    fees = it.value7(),
                )
            }
    }

    override fun fees(batch: LoanOpeningBatch): List<OpeningFees> {
        val line = LOAN_OPENING_LINE
        return dsl
            .select(
                line.BRANCH_ID,
                line.LOAN_PRODUCT_ID,
                DSL.sum(line.FEES_DUE.plus(line.PENALTY_DUE)),
            ).from(line)
            .where(linesOf(batch))
            .groupBy(line.BRANCH_ID, line.LOAN_PRODUCT_ID)
            .orderBy(line.BRANCH_ID, line.LOAN_PRODUCT_ID)
            .fetch {
                OpeningFees(
                    branchId = checkNotNull(it.value1()),
                    loanProductId = checkNotNull(it.value2()),
                    amount = it.value3(),
                )
            }
    }

    override fun membersOf(batch: LoanOpeningBatch): Set<UUID> =
        dsl
            .selectDistinct(LOAN_OPENING_LINE.MEMBER_ID)
            .from(LOAN_OPENING_LINE)
            .where(linesOf(batch))
            .fetchSet { checkNotNull(it.value1()) }

    override fun contradicts(
        batch: LoanOpeningBatch,
        openingDate: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            LOAN_OPENING_LINE,
            linesOf(batch).and(
                LOAN_OPENING_LINE.DISBURSED_ON
                    .ge(openingDate)
                    .or(LOAN_OPENING_LINE.PAST_DUE_SINCE.gt(openingDate))
                    .or(LOAN_OPENING_LINE.NEXT_DUE_ON.le(openingDate)),
            ),
        )

    private fun select(condition: Condition) =
        dsl
            .select(
                LOAN_OPENING_LINE,
                LOAN_PRODUCT.CODE,
                LOAN_PRODUCT.CURRENCY_CODE,
                LOAN_ACCOUNT.ID,
            ).from(LOAN_OPENING_LINE)
            .join(LOAN_PRODUCT)
            .on(productOfLine())
            .leftJoin(LOAN_ACCOUNT)
            .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_OPENING_LINE.ORGANISATION_ID))
            .and(LOAN_ACCOUNT.ID.eq(LOAN_OPENING_LINE.ID))
            .and(LOAN_ACCOUNT.STATUS.ne(LoanStatus.CANCELLED.name))
            .where(condition)

    private fun linesOf(batch: LoanOpeningBatch): Condition =
        LOAN_OPENING_LINE.ORGANISATION_ID
            .eq(batch.organisationId)
            .and(LOAN_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batch.id))

    private fun productOfLine(): Condition =
        LOAN_PRODUCT.ORGANISATION_ID
            .eq(LOAN_OPENING_LINE.ORGANISATION_ID)
            .and(LOAN_PRODUCT.ID.eq(LOAN_OPENING_LINE.LOAN_PRODUCT_ID))

    private fun row(
        batch: LoanOpeningBatch,
        line: NewLoanOpeningLine,
        actorId: UUID,
        now: OffsetDateTime,
    ): LoanOpeningLineRecord {
        val loan = line.loan
        val row = dsl.newRecord(LOAN_OPENING_LINE)
        row.organisationId = batch.organisationId
        row.openingBalanceBatchId = batch.id
        row.memberId = loan.memberId
        row.branchId = line.branchId
        row.loanProductId = loan.loanProductId
        row.legacyNumber = loan.number
        row.disbursedOn = loan.disbursedOn
        row.originalPrincipal = loan.originalPrincipal
        row.principal = loan.owed.principal
        row.accruedInterest = loan.owed.interest
        row.feesDue = loan.owed.fees
        row.penaltyDue = loan.owed.penalty
        row.principalOverdue = loan.overdue.principal
        row.interestOverdue = loan.overdue.interest
        row.pastDueSince = loan.overdue.since
        row.annualRate = loan.annualRate
        row.instalmentsLeft = loan.remaining.count.toShort()
        row.nextDueOn = loan.remaining.nextDueOn
        row.timesRestructured = loan.timesRestructured.toShort()
        row.pledgedAmount = loan.pledged
        row.createdAt = now
        row.createdBy = actorId
        row.updatedAt = now
        row.updatedBy = actorId
        return row
    }

    private fun stated(found: Record4<LoanOpeningLineRecord, String?, String?, UUID?>) =
        StatedLoanOpening(
            id = checkNotNull(found.value1().id),
            loan = loanOf(found.value1()),
            branchId = checkNotNull(found.value1().branchId),
            productCode = checkNotNull(found.value2()),
            currencyCode = checkNotNull(found.value3()),
            opened = found.value4() != null,
        )

    private fun loanOf(row: LoanOpeningLineRecord) =
        OldLoan(
            memberId = checkNotNull(row.memberId),
            loanProductId = checkNotNull(row.loanProductId),
            number = checkNotNull(row.legacyNumber),
            disbursedOn = checkNotNull(row.disbursedOn),
            originalPrincipal = checkNotNull(row.originalPrincipal),
            owed =
                LoanParts(
                    principal = checkNotNull(row.principal),
                    interest = checkNotNull(row.accruedInterest),
                    fees = checkNotNull(row.feesDue),
                    penalty = checkNotNull(row.penaltyDue),
                ),
            overdue =
                OverduePart(
                    principal = checkNotNull(row.principalOverdue),
                    interest = checkNotNull(row.interestOverdue),
                    since = row.pastDueSince,
                ),
            annualRate = checkNotNull(row.annualRate),
            remaining =
                RemainingInstalments(checkNotNull(row.instalmentsLeft).toInt(), row.nextDueOn),
            timesRestructured = checkNotNull(row.timesRestructured).toInt(),
            pledged = checkNotNull(row.pledgedAmount),
        )
}
