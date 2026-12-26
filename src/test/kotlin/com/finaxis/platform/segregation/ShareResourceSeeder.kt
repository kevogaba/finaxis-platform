package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants a tenant's share product and its PENDING version (#553) as rows: a proposal through the
 * service would need a published pack, approved by-laws and four approved rules, none of which
 * says anything about segregation.
 */
internal class ShareResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The product and version of [organisation], proposed by [admin] to start on [start]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        mappingSet: UUID,
        start: LocalDate,
    ): Map<ResourceKind, UUID> {
        val now = OffsetDateTime.now()
        val product =
            dsl
                .insertInto(SHARE_PRODUCT)
                .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
                .set(SHARE_PRODUCT.CODE, "SEG")
                .set(SHARE_PRODUCT.NAME, marker)
                // Voluntary, so a probed proposal needs no by-laws and reaches its mapping set.
                .set(SHARE_PRODUCT.SHARE_CLASS, "VOLUNTARY")
                .set(SHARE_PRODUCT.CURRENCY_CODE, "KES")
                .set(SHARE_PRODUCT.CREATED_AT, now)
                .set(SHARE_PRODUCT.CREATED_BY, admin)
                .set(SHARE_PRODUCT.UPDATED_AT, now)
                .set(SHARE_PRODUCT.UPDATED_BY, admin)
                .returning(SHARE_PRODUCT.ID)
                .fetchSingle()
                .id!!
        val version =
            dsl
                .insertInto(SHARE_PRODUCT_VERSION)
                .set(SHARE_PRODUCT_VERSION.ORGANISATION_ID, organisation)
                .set(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID, product)
                .set(SHARE_PRODUCT_VERSION.VERSION_NUMBER, 1)
                .set(SHARE_PRODUCT_VERSION.STATUS, "PENDING")
                .set(SHARE_PRODUCT_VERSION.PAR_VALUE, BigDecimal("20"))
                .set(SHARE_PRODUCT_VERSION.MINIMUM_PAID, BigDecimal("1000"))
                .set(SHARE_PRODUCT_VERSION.TRANSFERABLE, true)
                .set(SHARE_PRODUCT_VERSION.REFUND_RULE, "NEVER")
                .set(SHARE_PRODUCT_VERSION.SEIZABLE_ON_DEFAULT, false)
                .set(SHARE_PRODUCT_VERSION.MAPPING_SET_ID, mappingSet)
                .set(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM, start)
                .set(SHARE_PRODUCT_VERSION.PROPOSED_BY, admin)
                .set(SHARE_PRODUCT_VERSION.PROPOSED_AT, now)
                .set(SHARE_PRODUCT_VERSION.CREATED_AT, now)
                .set(SHARE_PRODUCT_VERSION.CREATED_BY, admin)
                .set(SHARE_PRODUCT_VERSION.UPDATED_AT, now)
                .set(SHARE_PRODUCT_VERSION.UPDATED_BY, admin)
                .returning(SHARE_PRODUCT_VERSION.ID)
                .fetchSingle()
                .id!!
        return mapOf(
            ResourceKind.SHARE_PRODUCT to product,
            ResourceKind.SHARE_PRODUCT_VERSION to version,
        )
    }
}
