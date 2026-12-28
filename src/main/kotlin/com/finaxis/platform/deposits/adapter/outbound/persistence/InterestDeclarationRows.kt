package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.declaration.DeclarationDecision
import com.finaxis.platform.deposits.application.declaration.DeclarationReversal
import com.finaxis.platform.deposits.application.declaration.DeclaredProduct
import com.finaxis.platform.deposits.application.declaration.DeclaredTerms
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestSplit
import com.finaxis.platform.deposits.application.declaration.InterestTax
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.YearlyBasis
import com.finaxis.platform.jooq.tables.records.RebateDeclarationRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.util.UUID

/** Declarations with their product, scoped to one tenant. */
internal fun DSLContext.selectDeclarations(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        REBATE_DECLARATION,
        DEPOSIT_PRODUCT.CODE,
        DEPOSIT_PRODUCT.PRODUCT_TYPE,
        DEPOSIT_PRODUCT.CURRENCY_CODE,
    ).from(REBATE_DECLARATION)
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(REBATE_DECLARATION.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID))
        .where(REBATE_DECLARATION.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The declaration a row of [selectDeclarations] holds. */
internal fun Record.toDeclaration(): InterestDeclaration {
    val row = checkNotNull(get(0, RebateDeclarationRecord::class.java))
    return InterestDeclaration(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        product =
            DeclaredProduct(
                id = checkNotNull(row.depositProductId),
                family = DepositFamily.valueOf(checkNotNull(row.depositFamily)),
                type = DepositProductType.valueOf(checkNotNull(get(DEPOSIT_PRODUCT.PRODUCT_TYPE))),
                code = checkNotNull(get(DEPOSIT_PRODUCT.CODE)),
                currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
            ),
        terms = row.terms(),
        status = DeclarationStatus.valueOf(checkNotNull(row.status)),
        totalGross = row.totalGross,
        meetingDocumentId = row.meetingDocumentId,
        tax =
            row.withholdingTaxPercent?.let { InterestTax(it, checkNotNull(row.packVersionId)) },
        declaredBy = checkNotNull(row.declaredBy),
        declaredAt = checkNotNull(row.declaredAt).toInstant(),
        decision =
            row.decidedBy?.let {
                DeclarationDecision(
                    by = it,
                    at = checkNotNull(row.decidedAt).toInstant(),
                    reason = row.decisionReason,
                    selfApproved = checkNotNull(row.selfApproved),
                )
            },
        reversal =
            row.reversedBy?.let {
                DeclarationReversal(
                    by = it,
                    at = checkNotNull(row.reversedAt).toInstant(),
                    on = checkNotNull(row.reversedOn),
                    reason = checkNotNull(row.reversalReason),
                )
            },
    )
}

private fun RebateDeclarationRecord.terms(): DeclaredTerms {
    val rate = checkNotNull(ratePercent)
    return when (DeclarationKind.valueOf(checkNotNull(kind))) {
        DeclarationKind.YEAR -> {
            DeclaredTerms.Year(
                ratePercent = rate,
                fiscalYearId = checkNotNull(fiscalYearId),
                startDate = checkNotNull(yearStartDate),
                endDate = checkNotNull(yearEndDate),
                basis = YearlyBasis.valueOf(checkNotNull(basis)),
                appropriationId = appropriationId,
            )
        }

        DeclarationKind.INTERIM -> {
            DeclaredTerms.Interim(rate, checkNotNull(effectiveFrom))
        }
    }
}

/** Restricts shares to those of [declaration]. */
internal fun sharesOf(declaration: InterestDeclaration): Condition =
    REBATE_ALLOCATION.ORGANISATION_ID
        .eq(declaration.organisationId)
        .and(REBATE_ALLOCATION.REBATE_DECLARATION_ID.eq(declaration.id))

/** Restricts shares to those that are posted and neither paid nor eaten up by the tax. */
internal fun stillOwed(): Condition =
    REBATE_ALLOCATION.POSTING_JOURNAL_ID.isNotNull
        .and(REBATE_ALLOCATION.PAID_ON.isNull)
        .and(DSL.coalesce(REBATE_ALLOCATION.NET, REBATE_ALLOCATION.GROSS).gt(BigDecimal.ZERO))

/** What the row's gross became when it was taxed, if it was. */
internal fun Record.interestSplit(): InterestSplit? =
    get(REBATE_ALLOCATION.NET)?.let {
        InterestSplit(checkNotNull(get(REBATE_ALLOCATION.WITHHOLDING_TAX)), it)
    }
