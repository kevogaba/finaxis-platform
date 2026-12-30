package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.product.ProductInForce
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.DepositVersionStatus
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.TierMethod
import com.finaxis.platform.jooq.tables.records.DepositProductVersionRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * `deposit_product_version` (`V126`), read with its product's currency, and always within one
 * tenant and family.
 */
@Component
class JooqDepositProductVersionStore(
    private val dsl: DSLContext,
) : DepositProductVersionStore {
    override fun insert(
        product: DepositProduct,
        terms: DepositTerms,
        proposedBy: UUID,
    ): DepositProductVersion {
        val now = DSL.currentOffsetDateTime()
        val row =
            dsl
                .insertInto(DEPOSIT_PRODUCT_VERSION)
                .set(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID, product.organisationId)
                .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID, product.id)
                .set(DEPOSIT_PRODUCT_VERSION.VERSION_NUMBER, nextNumber(product))
                .set(DEPOSIT_PRODUCT_VERSION.STATUS, DepositVersionStatus.PENDING.name)
                .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_FAMILY, product.family.name)
                .set(DEPOSIT_PRODUCT_VERSION.PRODUCT_TYPE, product.type.name)
                .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_FROM, terms.effectiveFrom)
                .set(DEPOSIT_PRODUCT_VERSION.MAPPING_SET_ID, terms.mappingSetId)
                .set(DEPOSIT_PRODUCT_VERSION.DAY_COUNT, terms.dayCount.name)
                .set(DEPOSIT_PRODUCT_VERSION.INTEREST_PAYMENT, terms.interestPayment.name)
                .set(
                    DEPOSIT_PRODUCT_VERSION.RATE_TIERS,
                    DepositTermsJson.encodeTiers(terms.rateTiers),
                ).set(DEPOSIT_PRODUCT_VERSION.TIER_METHOD, terms.tierMethod?.name)
                .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_INTEREST_BALANCE, terms.minimumInterestBalance)
                .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_BALANCE, terms.minimumBalance)
                .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWAL_LIMIT_COUNT, terms.withdrawalLimitCount)
                .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWALS_FROM, terms.withdrawalsFrom?.toShort())
                .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWALS_TO, terms.withdrawalsTo?.toShort())
                .set(DEPOSIT_PRODUCT_VERSION.CHARGES, DepositTermsJson.encodeCharges(terms.charges))
                .set(DEPOSIT_PRODUCT_VERSION.DORMANCY_MONTHS, terms.dormancyMonths)
                .set(DEPOSIT_PRODUCT_VERSION.TERM_MONTHS_MIN, terms.termMonthsMin)
                .set(DEPOSIT_PRODUCT_VERSION.TERM_MONTHS_MAX, terms.termMonthsMax)
                .set(DEPOSIT_PRODUCT_VERSION.CALL_NOTICE_DAYS, terms.callNoticeDays)
                .set(DEPOSIT_PRODUCT_VERSION.EARLY_INTEREST_PERCENT, terms.earlyInterestPercent)
                .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_BY, proposedBy)
                .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_AT, now)
                .set(DEPOSIT_PRODUCT_VERSION.CREATED_AT, now)
                .set(DEPOSIT_PRODUCT_VERSION.CREATED_BY, proposedBy)
                .set(DEPOSIT_PRODUCT_VERSION.UPDATED_AT, now)
                .set(DEPOSIT_PRODUCT_VERSION.UPDATED_BY, proposedBy)
                .returning()
                .fetchSingle()
        return toVersion(row, product.currencyCode)
    }

    override fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean,
    ): DepositProductVersion? = fetchOne(scope, DEPOSIT_PRODUCT_VERSION.ID.eq(id), forUpdate)

    override fun approved(
        scope: FamilyScope,
        productId: UUID,
        forUpdate: Boolean,
    ): DepositProductVersion? =
        fetchOne(
            scope,
            DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID
                .eq(productId)
                .and(DEPOSIT_PRODUCT_VERSION.STATUS.eq(DepositVersionStatus.APPROVED.name)),
            forUpdate,
        )

    override fun inForce(
        scope: FamilyScope,
        productId: UUID,
        date: LocalDate,
    ): DepositProductVersion? =
        fetchOne(
            scope,
            DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(productId).and(governs(date)),
            forUpdate = false,
        )

    override fun allInForce(
        organisationId: UUID,
        date: LocalDate,
    ): List<ProductInForce> {
        val earlier = DEPOSIT_PRODUCT_VERSION.`as`("earlier")
        val first =
            DSL
                .select(DSL.min(earlier.EFFECTIVE_FROM))
                .from(earlier)
                .where(earlier.ORGANISATION_ID.eq(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID))
                .and(earlier.DEPOSIT_PRODUCT_ID.eq(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID))
                .and(earlier.STATUS.`in`(APPLIED))
                .asField<LocalDate>()
        return dsl
            .select(
                DEPOSIT_PRODUCT_VERSION,
                DEPOSIT_PRODUCT.CURRENCY_CODE,
                DEPOSIT_PRODUCT.NAME,
                first,
            ).from(DEPOSIT_PRODUCT_VERSION)
            .join(DEPOSIT_PRODUCT)
            .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID))
            .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID))
            .where(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(governs(date))
            .orderBy(DEPOSIT_PRODUCT.CREATED_AT, DEPOSIT_PRODUCT.ID)
            .fetch {
                ProductInForce(
                    toVersion(it.value1(), checkNotNull(it.value2())),
                    checkNotNull(it.value3()),
                    checkNotNull(it.value4()),
                )
            }
    }

    override fun decide(
        version: DepositProductVersion,
        to: DepositVersionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(DEPOSIT_PRODUCT_VERSION)
            .set(DEPOSIT_PRODUCT_VERSION.STATUS, to.name)
            .set(DEPOSIT_PRODUCT_VERSION.DECIDED_BY, actorId)
            .set(
                DEPOSIT_PRODUCT_VERSION.SELF_APPROVED,
                DSL.condition(to == DepositVersionStatus.APPROVED).and(
                    DEPOSIT_PRODUCT_VERSION.PROPOSED_BY.eq(actorId),
                ),
            ).set(DEPOSIT_PRODUCT_VERSION.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_PRODUCT_VERSION.DECISION_REASON, reason)
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(DEPOSIT_PRODUCT_VERSION.ROW_VERSION, DEPOSIT_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID.eq(version.organisationId))
            .and(DEPOSIT_PRODUCT_VERSION.ID.eq(version.id))
            .and(DEPOSIT_PRODUCT_VERSION.STATUS.eq(DepositVersionStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        version: DepositProductVersion,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(DEPOSIT_PRODUCT_VERSION)
            .set(DEPOSIT_PRODUCT_VERSION.STATUS, DepositVersionStatus.SUPERSEDED.name)
            .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_TO, effectiveTo)
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(DEPOSIT_PRODUCT_VERSION.ROW_VERSION, DEPOSIT_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID.eq(version.organisationId))
            .and(DEPOSIT_PRODUCT_VERSION.ID.eq(version.id))
            .and(DEPOSIT_PRODUCT_VERSION.STATUS.eq(DepositVersionStatus.APPROVED.name))
            .execute() == 1

    override fun list(
        scope: FamilyScope,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositProductVersion> {
        val ofProduct = DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(productId)
        return DepositPage(
            items =
                select(scope, ofProduct)
                    .orderBy(DEPOSIT_PRODUCT_VERSION.VERSION_NUMBER.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toVersion(it.value1(), checkNotNull(it.value2())) },
            totalItems =
                dsl
                    .fetchCount(
                        DEPOSIT_PRODUCT_VERSION,
                        within(scope).and(ofProduct),
                    ).toLong(),
        )
    }

    private fun nextNumber(product: DepositProduct): Int =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.max(DEPOSIT_PRODUCT_VERSION.VERSION_NUMBER), 0).plus(1))
                .from(DEPOSIT_PRODUCT_VERSION)
                .where(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID.eq(product.organisationId))
                .and(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(product.id))
                .fetchSingle()
                .value1(),
        )

    /** The version, in force or superseded, whose window holds [date]. */
    private fun governs(date: LocalDate): Condition =
        DEPOSIT_PRODUCT_VERSION.STATUS
            .`in`(APPLIED)
            .and(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_FROM.le(date))
            .and(
                DEPOSIT_PRODUCT_VERSION.EFFECTIVE_TO.isNull
                    .or(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_TO.ge(date)),
            )

    private fun within(scope: FamilyScope): Condition =
        DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID
            .eq(scope.organisationId)
            .and(DEPOSIT_PRODUCT_VERSION.DEPOSIT_FAMILY.eq(scope.family.name))

    private fun select(
        scope: FamilyScope,
        condition: Condition,
    ) = dsl
        .select(DEPOSIT_PRODUCT_VERSION, DEPOSIT_PRODUCT.CURRENCY_CODE)
        .from(DEPOSIT_PRODUCT_VERSION)
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID))
        .where(within(scope))
        .and(condition)

    private fun fetchOne(
        scope: FamilyScope,
        condition: Condition,
        forUpdate: Boolean,
    ): DepositProductVersion? {
        val select = select(scope, condition)
        val row =
            if (forUpdate) {
                select.forUpdate().of(DEPOSIT_PRODUCT_VERSION).fetchOne()
            } else {
                select.fetchOne()
            }
        return row?.let { toVersion(it.value1(), checkNotNull(it.value2())) }
    }

    private fun toVersion(
        row: DepositProductVersionRecord,
        currencyCode: String,
    ) = DepositProductVersion(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        depositProductId = checkNotNull(row.depositProductId),
        family = DepositFamily.valueOf(checkNotNull(row.depositFamily)),
        type = DepositProductType.valueOf(checkNotNull(row.productType)),
        currencyCode = currencyCode,
        versionNumber = checkNotNull(row.versionNumber),
        status = DepositVersionStatus.valueOf(checkNotNull(row.status)),
        terms = termsOf(row),
        effectiveTo = row.effectiveTo,
        proposedBy = checkNotNull(row.proposedBy),
        proposedAt = checkNotNull(row.proposedAt).toInstant(),
        decidedBy = row.decidedBy,
        decidedAt = row.decidedAt?.toInstant(),
        decisionReason = row.decisionReason,
        rowVersion = checkNotNull(row.rowVersion),
    )

    private fun termsOf(row: DepositProductVersionRecord) =
        DepositTerms(
            effectiveFrom = checkNotNull(row.effectiveFrom),
            dayCount = DayCount.valueOf(checkNotNull(row.dayCount)),
            interestPayment = InterestPayment.valueOf(checkNotNull(row.interestPayment)),
            mappingSetId = checkNotNull(row.mappingSetId),
            rateTiers = DepositTermsJson.decodeTiers(row.rateTiers),
            tierMethod = row.tierMethod?.let(TierMethod::valueOf),
            minimumInterestBalance = checkNotNull(row.minimumInterestBalance),
            minimumBalance = checkNotNull(row.minimumBalance),
            withdrawalLimitCount = row.withdrawalLimitCount,
            withdrawalsFrom = row.withdrawalsFrom?.toInt(),
            withdrawalsTo = row.withdrawalsTo?.toInt(),
            charges = DepositTermsJson.decodeCharges(row.charges),
            dormancyMonths = row.dormancyMonths,
            termMonthsMin = row.termMonthsMin,
            termMonthsMax = row.termMonthsMax,
            callNoticeDays = row.callNoticeDays,
            earlyInterestPercent = row.earlyInterestPercent,
        )

    private companion object {
        val APPLIED =
            listOf(DepositVersionStatus.APPROVED.name, DepositVersionStatus.SUPERSEDED.name)
    }
}
