package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.product.NewDepositProduct
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.jooq.tables.records.DepositProductRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `deposit_product` (`V126`); every read names the tenant and the family. */
@Component
class JooqDepositProductStore(
    private val dsl: DSLContext,
) : DepositProductStore {
    override fun insert(product: NewDepositProduct): DepositProduct {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(DEPOSIT_PRODUCT)
            .set(DEPOSIT_PRODUCT.ORGANISATION_ID, product.organisationId)
            .set(DEPOSIT_PRODUCT.CODE, product.code)
            .set(DEPOSIT_PRODUCT.NAME, product.name)
            .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, product.family.name)
            .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, product.type.name)
            .set(DEPOSIT_PRODUCT.CURRENCY_CODE, product.currencyCode)
            .set(DEPOSIT_PRODUCT.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT.CREATED_BY, product.createdBy)
            .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
            .set(DEPOSIT_PRODUCT.UPDATED_BY, product.createdBy)
            .returning()
            .fetchSingle(::toProduct)
    }

    override fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean,
    ): DepositProduct? {
        val select =
            dsl
                .selectFrom(DEPOSIT_PRODUCT)
                .where(within(scope))
                .and(DEPOSIT_PRODUCT.ID.eq(id))
        val row = if (forUpdate) select.forUpdate().fetchOne() else select.fetchOne()
        return row?.let(::toProduct)
    }

    override fun findByCode(
        scope: FamilyScope,
        codes: Set<String>,
    ): Map<String, DepositProduct> =
        dsl
            .selectFrom(DEPOSIT_PRODUCT)
            .where(within(scope))
            .and(DEPOSIT_PRODUCT.CODE.`in`(codes))
            .fetch(::toProduct)
            .associateBy { it.code }

    override fun list(
        scope: FamilyScope,
        page: Int,
        size: Int,
    ): DepositPage<DepositProduct> {
        val condition = within(scope)
        return DepositPage(
            items =
                dsl
                    .selectFrom(DEPOSIT_PRODUCT)
                    .where(condition)
                    .orderBy(DEPOSIT_PRODUCT.CODE)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toProduct),
            totalItems = dsl.fetchCount(DEPOSIT_PRODUCT, condition).toLong(),
        )
    }

    private fun within(scope: FamilyScope) =
        DEPOSIT_PRODUCT.ORGANISATION_ID
            .eq(scope.organisationId)
            .and(DEPOSIT_PRODUCT.DEPOSIT_FAMILY.eq(scope.family.name))

    private fun toProduct(row: DepositProductRecord) =
        DepositProduct(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            code = checkNotNull(row.code),
            name = checkNotNull(row.name),
            family = DepositFamily.valueOf(checkNotNull(row.depositFamily)),
            type = DepositProductType.valueOf(checkNotNull(row.productType)),
            currencyCode = checkNotNull(row.currencyCode),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )
}
