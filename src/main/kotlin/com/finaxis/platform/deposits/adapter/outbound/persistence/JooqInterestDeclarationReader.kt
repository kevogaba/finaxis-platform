package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.declaration.DeclarationFilter
import com.finaxis.platform.deposits.application.declaration.DeclarationTotals
import com.finaxis.platform.deposits.application.declaration.InterestAllocation
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationReader
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.deposits.domain.InterestSource
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Currency
import java.util.UUID

/** What `rebate_declaration` and `rebate_allocation` (`V131`) come to; it takes no lock. */
@Component
class JooqInterestDeclarationReader(
    private val dsl: DSLContext,
) : InterestDeclarationReader {
    override fun page(
        scope: FamilyScope,
        filter: DeclarationFilter,
        page: Int,
        size: Int,
    ): DepositPage<InterestDeclaration> {
        val wanted =
            REBATE_DECLARATION.DEPOSIT_FAMILY
                .eq(scope.family.name)
                .and(
                    filter.productId?.let(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID::eq)
                        ?: DSL.noCondition(),
                ).and(
                    filter.kind?.let { REBATE_DECLARATION.KIND.eq(it.name) }
                        ?: DSL.noCondition(),
                ).and(
                    filter.status?.let { REBATE_DECLARATION.STATUS.eq(it.name) }
                        ?: DSL.noCondition(),
                )
        return DepositPage(
            items =
                dsl
                    .selectDeclarations(scope.organisationId, wanted)
                    .orderBy(REBATE_DECLARATION.DECLARED_AT.desc(), REBATE_DECLARATION.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toDeclaration() },
            totalItems =
                dsl
                    .fetchCount(
                        REBATE_DECLARATION,
                        REBATE_DECLARATION.ORGANISATION_ID.eq(scope.organisationId).and(wanted),
                    ).toLong(),
        )
    }

    override fun allocations(
        declaration: InterestDeclaration,
        owedOnly: Boolean,
        page: Int,
        size: Int,
    ): DepositPage<InterestAllocation> {
        val wanted =
            sharesOf(declaration).and(if (owedOnly) stillOwed() else DSL.noCondition())
        return DepositPage(
            items =
                dsl
                    .select(
                        REBATE_ALLOCATION.asterisk(),
                        DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
                        DEPOSIT_ACCOUNT.MEMBER_ID,
                        DEPOSIT_ACCOUNT.BRANCH_ID,
                    ).from(REBATE_ALLOCATION)
                    .join(DEPOSIT_ACCOUNT)
                    .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(REBATE_ALLOCATION.ORGANISATION_ID))
                    .and(DEPOSIT_ACCOUNT.ID.eq(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID))
                    .where(wanted)
                    .orderBy(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch {
                        InterestAllocation(
                            id = checkNotNull(it[REBATE_ALLOCATION.ID]),
                            depositAccountId =
                                checkNotNull(it[REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID]),
                            accountNumber = checkNotNull(it[DEPOSIT_ACCOUNT.ACCOUNT_NUMBER]),
                            memberId = checkNotNull(it[DEPOSIT_ACCOUNT.MEMBER_ID]),
                            branchId = checkNotNull(it[DEPOSIT_ACCOUNT.BRANCH_ID]),
                            basisAmount = checkNotNull(it[REBATE_ALLOCATION.BASIS_AMOUNT]),
                            gross = checkNotNull(it[REBATE_ALLOCATION.GROSS]),
                            split = it.interestSplit(),
                            postingJournalId = it[REBATE_ALLOCATION.POSTING_JOURNAL_ID],
                            paidOn = it[REBATE_ALLOCATION.PAID_ON],
                            paidRoute =
                                it[REBATE_ALLOCATION.PAID_ROUTE]?.let(InterestRoute::valueOf),
                            paymentJournalId = it[REBATE_ALLOCATION.PAYMENT_JOURNAL_ID],
                        )
                    },
            totalItems = dsl.fetchCount(REBATE_ALLOCATION, wanted).toLong(),
        )
    }

    override fun totals(declaration: InterestDeclaration): DeclarationTotals {
        val net = DSL.coalesce(REBATE_ALLOCATION.NET, REBATE_ALLOCATION.GROSS)
        val row =
            dsl
                .select(
                    DSL.count(),
                    DSL.sum(REBATE_ALLOCATION.GROSS),
                    DSL.sum(REBATE_ALLOCATION.WITHHOLDING_TAX),
                    DSL.sum(net).filterWhere(REBATE_ALLOCATION.PAID_ON.isNotNull),
                    DSL.sum(net).filterWhere(stillOwed()),
                ).from(REBATE_ALLOCATION)
                .where(sharesOf(declaration))
                .fetchSingle()
        val reversed = declaration.status == DeclarationStatus.REVERSED
        return DeclarationTotals(
            accounts = row.value1(),
            gross = row.value2() ?: BigDecimal.ZERO,
            withholdingTax = row.value3() ?: BigDecimal.ZERO,
            paid = row.value4() ?: BigDecimal.ZERO,
            owed = row.value5().takeUnless { reversed } ?: BigDecimal.ZERO,
        )
    }

    override fun taxAt(
        declaration: InterestDeclaration,
        taxPercent: BigDecimal,
    ): BigDecimal {
        val minorUnit =
            Currency.getInstance(declaration.product.currencyCode).defaultFractionDigits
        // A product, not a division: exact in `numeric`, whose ROUND is half up above zero.
        val expected =
            DSL.round(REBATE_ALLOCATION.GROSS.mul(taxPercent.movePointLeft(2)), minorUnit)
        return dsl
            .select(DSL.sum(DSL.coalesce(REBATE_ALLOCATION.WITHHOLDING_TAX, expected)))
            .from(REBATE_ALLOCATION)
            .where(sharesOf(declaration))
            .fetchSingle()
            .value1() ?: BigDecimal.ZERO
    }

    override fun committed(
        organisationId: UUID,
        appropriationId: UUID,
    ): BigDecimal =
        dsl
            .select(DSL.sum(REBATE_DECLARATION.TOTAL_GROSS))
            .from(REBATE_DECLARATION)
            .where(REBATE_DECLARATION.ORGANISATION_ID.eq(organisationId))
            .and(REBATE_DECLARATION.APPROPRIATION_ID.eq(appropriationId))
            .and(REBATE_DECLARATION.STATUS.`in`(COMMITTED))
            .fetchSingle()
            .value1() ?: BigDecimal.ZERO

    override fun unposted(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            REBATE_DECLARATION,
            REBATE_DECLARATION.ORGANISATION_ID
                .eq(organisationId)
                .and(REBATE_DECLARATION.KIND.eq(DeclarationKind.YEAR.name))
                .and(REBATE_DECLARATION.INTEREST_SOURCE.eq(InterestSource.EXPENSE.name))
                .and(REBATE_DECLARATION.STATUS.`in`(UNPOSTED))
                .and(REBATE_DECLARATION.YEAR_END_DATE.between(from, to)),
        )

    private companion object {
        val COMMITTED =
            listOf(
                DeclarationStatus.APPROVED,
                DeclarationStatus.POSTED,
                DeclarationStatus.PAYING,
                DeclarationStatus.PAID,
            ).map { it.name }
        val UNPOSTED =
            listOf(
                DeclarationStatus.DRAFT,
                DeclarationStatus.PENDING,
                DeclarationStatus.APPROVED,
            ).map { it.name }
    }
}
