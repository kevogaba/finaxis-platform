package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.deposits.application.opening.AccountToOpen
import com.finaxis.platform.deposits.application.opening.DepositOpeningStore
import com.finaxis.platform.deposits.application.opening.DepositOpeningTotal
import com.finaxis.platform.deposits.application.opening.NewOpeningLine
import com.finaxis.platform.deposits.application.opening.OpeningLineKey
import com.finaxis.platform.deposits.application.opening.OpeningTerm
import com.finaxis.platform.deposits.application.opening.StatedDepositOpening
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.TermInstruction
import com.finaxis.platform.jooq.tables.records.DepositOpeningLineRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The opening detail (`V129`); what a batch makes of it is [DepositOpeningMovements]'. */
@Component
class JooqDepositOpeningStore(
    private val dsl: DSLContext,
) : DepositOpeningStore {
    override fun putLines(
        scope: FamilyScope,
        batchId: UUID,
        keys: List<OpeningLineKey>,
        lines: List<NewOpeningLine>,
        actorId: UUID,
    ) {
        val stated = openingLinesOf(scope, batchId)
        dsl
            .batch(keys.map { dsl.deleteFrom(DEPOSIT_OPENING_LINE).where(stated).and(it.names()) })
            .execute()
        dsl.batch(lines.map { insert(scope, batchId, it, actorId) }).execute()
    }

    override fun page(
        scope: FamilyScope,
        batchId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StatedDepositOpening> {
        val stated = openingLinesOf(scope, batchId)
        val items =
            dsl
                .select(
                    DEPOSIT_OPENING_LINE,
                    DEPOSIT_PRODUCT.CODE,
                    DEPOSIT_PRODUCT.CURRENCY_CODE,
                    DEPOSIT_ACCOUNT.ID,
                    DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
                ).from(DEPOSIT_OPENING_LINE)
                .join(DEPOSIT_PRODUCT)
                .on(productOfLine())
                .leftJoin(DEPOSIT_ACCOUNT)
                .on(accountOfLine())
                .where(stated)
                .orderBy(
                    DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM,
                    DEPOSIT_OPENING_LINE.LINE_REFERENCE,
                    DEPOSIT_OPENING_LINE.ID,
                ).limit(size)
                .offset(page.toLong() * size)
                .fetch {
                    val line = it.value1()
                    StatedDepositOpening(
                        id = checkNotNull(line.id),
                        memberId = checkNotNull(line.memberId),
                        depositProductId = checkNotNull(line.depositProductId),
                        productCode = checkNotNull(it.value2()),
                        branchId = checkNotNull(line.branchId),
                        currencyCode = checkNotNull(it.value3()),
                        lineReference = line.lineReference,
                        amount = checkNotNull(line.amount),
                        monthlyAmount = line.monthlyAmount,
                        lastActivityOn = line.lastActivityOn,
                        accruedInterest = line.accruedInterest,
                        term = line.term(),
                        depositAccountId = it.value4(),
                        accountNumber = it.value5(),
                    )
                }
        return DepositPage(items, dsl.fetchCount(DEPOSIT_OPENING_LINE, stated).toLong())
    }

    override fun totals(
        scope: FamilyScope,
        batchId: UUID,
    ): List<DepositOpeningTotal> {
        val amount = DSL.sum(DEPOSIT_OPENING_LINE.AMOUNT)
        val accounts = DSL.count()
        val interest = DSL.coalesce(DSL.sum(DEPOSIT_OPENING_LINE.ACCRUED_INTEREST), BigDecimal.ZERO)
        val owed = DSL.count(DEPOSIT_OPENING_LINE.ACCRUED_INTEREST)
        return dsl
            .select(
                DEPOSIT_OPENING_LINE.BRANCH_ID,
                DEPOSIT_PRODUCT.CURRENCY_CODE,
                amount,
                accounts,
                interest,
                owed,
            ).from(DEPOSIT_OPENING_LINE)
            .join(DEPOSIT_PRODUCT)
            .on(productOfLine())
            .where(openingLinesOf(scope, batchId))
            .groupBy(DEPOSIT_OPENING_LINE.BRANCH_ID, DEPOSIT_PRODUCT.CURRENCY_CODE)
            .orderBy(DEPOSIT_OPENING_LINE.BRANCH_ID, DEPOSIT_PRODUCT.CURRENCY_CODE)
            .fetch {
                DepositOpeningTotal(
                    branchId = checkNotNull(it.value1()),
                    currencyCode = checkNotNull(it.value2()),
                    amount = it.value3(),
                    accounts = it.value4().toLong(),
                    accruedInterest = checkNotNull(it.value5()),
                    owedInterest = it.value6().toLong(),
                )
            }
    }

    override fun accountsOf(
        scope: FamilyScope,
        memberIds: Set<UUID>,
    ): List<AccountToOpen> =
        dsl
            .select(
                DEPOSIT_ACCOUNT.MEMBER_ID,
                DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID,
                DEPOSIT_ACCOUNT.BRANCH_ID,
                DEPOSIT_ACCOUNT.STATUS,
            ).from(DEPOSIT_ACCOUNT)
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(scope.organisationId))
            .and(scope.ofFamily())
            .and(DEPOSIT_ACCOUNT.MEMBER_ID.`in`(memberIds))
            .fetch {
                AccountToOpen(
                    memberId = checkNotNull(it.value1()),
                    depositProductId = checkNotNull(it.value2()),
                    branchId = checkNotNull(it.value3()),
                    status = DepositAccountStatus.valueOf(checkNotNull(it.value4())),
                )
            }

    override fun membersOf(
        scope: FamilyScope,
        batchId: UUID,
    ): Set<UUID> =
        dsl
            .selectDistinct(DEPOSIT_OPENING_LINE.MEMBER_ID)
            .from(DEPOSIT_OPENING_LINE)
            .where(openingLinesOf(scope, batchId))
            .fetchSet { checkNotNull(it.value1()) }

    override fun contradicts(
        scope: FamilyScope,
        batchId: UUID,
        openingDate: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            DEPOSIT_OPENING_LINE,
            openingLinesOf(scope, batchId)
                .and(
                    DEPOSIT_OPENING_LINE.LAST_ACTIVITY_ON
                        .gt(openingDate)
                        .or(DEPOSIT_OPENING_LINE.TERM_PLACED_ON.gt(openingDate))
                        .or(DEPOSIT_OPENING_LINE.TERM_MATURES_ON.le(openingDate)),
                ),
        )

    override fun open(
        scope: FamilyScope,
        posting: OpeningDetailPosting,
        monthlyFrom: LocalDate,
    ): Int = DepositOpeningMovements(dsl, scope, posting).open(monthlyFrom)

    override fun stillHeld(
        scope: FamilyScope,
        batchId: UUID,
    ): Boolean = dsl.openingStillHeld(scope, batchId)

    override fun reverse(
        scope: FamilyScope,
        posting: OpeningDetailPosting,
    ): Int = DepositOpeningMovements(dsl, scope, posting).reverse()

    private fun insert(
        scope: FamilyScope,
        batchId: UUID,
        line: NewOpeningLine,
        actorId: UUID,
    ) = dsl
        .insertInto(DEPOSIT_OPENING_LINE)
        .set(DEPOSIT_OPENING_LINE.ORGANISATION_ID, scope.organisationId)
        .set(DEPOSIT_OPENING_LINE.OPENING_BALANCE_BATCH_ID, batchId)
        .set(DEPOSIT_OPENING_LINE.MEMBER_ID, line.memberId)
        .set(DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID, line.depositProductId)
        .set(DEPOSIT_OPENING_LINE.DEPOSIT_FAMILY, scope.family.name)
        .set(DEPOSIT_OPENING_LINE.BRANCH_ID, line.branchId)
        .set(DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM, line.numberStem)
        .set(DEPOSIT_OPENING_LINE.LINE_REFERENCE, line.lineReference)
        .set(DEPOSIT_OPENING_LINE.AMOUNT, line.amount)
        .set(DEPOSIT_OPENING_LINE.MONTHLY_AMOUNT, line.monthlyAmount)
        .set(DEPOSIT_OPENING_LINE.LAST_ACTIVITY_ON, line.lastActivityOn)
        .set(DEPOSIT_OPENING_LINE.ACCRUED_INTEREST, line.accruedInterest)
        .set(DEPOSIT_OPENING_LINE.TERM_PRODUCT_VERSION_ID, line.termVersionId)
        .set(DEPOSIT_OPENING_LINE.TERM_RATE_PERCENT, line.term?.ratePercent)
        .set(DEPOSIT_OPENING_LINE.TERM_PLACED_ON, line.term?.placedOn)
        .set(DEPOSIT_OPENING_LINE.TERM_MATURES_ON, line.term?.maturesOn)
        .set(DEPOSIT_OPENING_LINE.TERM_INSTRUCTION, line.term?.instruction?.name)
        .set(DEPOSIT_OPENING_LINE.CREATED_AT, DSL.currentOffsetDateTime())
        .set(DEPOSIT_OPENING_LINE.CREATED_BY, actorId)
        .set(DEPOSIT_OPENING_LINE.UPDATED_AT, DSL.currentOffsetDateTime())
        .set(DEPOSIT_OPENING_LINE.UPDATED_BY, actorId)

    private fun DepositOpeningLineRecord.term(): OpeningTerm? =
        termPlacedOn?.let {
            OpeningTerm(
                checkNotNull(termRatePercent),
                it,
                termMaturesOn,
                termInstruction?.let(TermInstruction::valueOf),
            )
        }

    private fun OpeningLineKey.names(): Condition =
        DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID.eq(depositProductId).and(
            lineReference?.let(DEPOSIT_OPENING_LINE.LINE_REFERENCE::eq)
                ?: DEPOSIT_OPENING_LINE.MEMBER_ID.eq(memberId),
        )

    private fun productOfLine(): Condition =
        DEPOSIT_PRODUCT.ORGANISATION_ID
            .eq(DEPOSIT_OPENING_LINE.ORGANISATION_ID)
            .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID))
}
