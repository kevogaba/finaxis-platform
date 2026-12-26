package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ShareProductRecord
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.product.NewShareProduct
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.domain.ShareClass
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `share_product` (`V101`); every statement names the tenant. */
@Component
class JooqShareProductStore(
    private val dsl: DSLContext,
) : ShareProductStore {
    override fun insert(product: NewShareProduct): ShareProduct {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(SHARE_PRODUCT)
            .set(SHARE_PRODUCT.ORGANISATION_ID, product.organisationId)
            .set(SHARE_PRODUCT.CODE, product.code)
            .set(SHARE_PRODUCT.NAME, product.name)
            .set(SHARE_PRODUCT.SHARE_CLASS, product.shareClass.name)
            .set(SHARE_PRODUCT.CURRENCY_CODE, product.currencyCode)
            .set(SHARE_PRODUCT.CREATED_AT, now)
            .set(SHARE_PRODUCT.CREATED_BY, product.createdBy)
            .set(SHARE_PRODUCT.UPDATED_AT, now)
            .set(SHARE_PRODUCT.UPDATED_BY, product.createdBy)
            .returning()
            .fetchSingle(::toProduct)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): ShareProduct? {
        val select =
            dsl
                .selectFrom(SHARE_PRODUCT)
                .where(SHARE_PRODUCT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_PRODUCT.ID.eq(id))
        val row = if (forUpdate) select.forUpdate().fetchOne() else select.fetchOne()
        return row?.let(::toProduct)
    }

    override fun findByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, ShareProduct> =
        dsl
            .selectFrom(SHARE_PRODUCT)
            .where(SHARE_PRODUCT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_PRODUCT.CODE.`in`(codes))
            .fetch(::toProduct)
            .associateBy { it.code }

    override fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareProduct> {
        val condition = SHARE_PRODUCT.ORGANISATION_ID.eq(organisationId)
        return SharePage(
            items =
                dsl
                    .selectFrom(SHARE_PRODUCT)
                    .where(condition)
                    .orderBy(SHARE_PRODUCT.CODE)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toProduct),
            totalItems = dsl.fetchCount(SHARE_PRODUCT, condition).toLong(),
        )
    }

    private fun toProduct(row: ShareProductRecord) =
        ShareProduct(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            code = checkNotNull(row.code),
            name = checkNotNull(row.name),
            shareClass = ShareClass.valueOf(checkNotNull(row.shareClass)),
            currencyCode = checkNotNull(row.currencyCode),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )
}
