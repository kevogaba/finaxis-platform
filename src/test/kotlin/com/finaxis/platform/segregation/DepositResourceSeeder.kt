package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants a tenant's member deposit product and its savings product, each with a PENDING version
 * (#587), as rows: a proposal through the service would need a published pack and approved rules,
 * none of which says anything about segregation.
 */
internal class DepositResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The products and versions of [organisation], proposed by [admin] to start on [start]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        mappingSet: UUID,
        start: LocalDate,
    ): Map<ResourceKind, UUID> =
        Kind.entries
            .flatMap { kind ->
                val product = product(organisation, admin, marker, kind)
                val version = version(organisation, admin, kind, product, mappingSet to start)
                listOf(kind.product to product, kind.version to version)
            }.toMap()

    private enum class Kind(
        val family: String,
        val type: String,
        val interest: String,
        val dormancyMonths: Int?,
        val product: ResourceKind,
        val version: ResourceKind,
    ) {
        DEPOSITS(
            "BOSA",
            "MEMBER_DEPOSIT",
            "YEARLY",
            null,
            ResourceKind.BOSA_PRODUCT,
            ResourceKind.BOSA_PRODUCT_VERSION,
        ),
        SAVINGS(
            "FOSA",
            "ORDINARY",
            "NONE",
            MONTHS_TO_DORMANCY,
            ResourceKind.SAVINGS_PRODUCT,
            ResourceKind.SAVINGS_PRODUCT_VERSION,
        ),
    }

    private fun product(
        organisation: UUID,
        admin: UUID,
        marker: String,
        kind: Kind,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(DEPOSIT_PRODUCT)
            .set(DEPOSIT_PRODUCT.ORGANISATION_ID, organisation)
            .set(DEPOSIT_PRODUCT.CODE, "SEG_${kind.family}")
            .set(DEPOSIT_PRODUCT.NAME, marker)
            .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, kind.family)
            .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, kind.type)
            .set(DEPOSIT_PRODUCT.CURRENCY_CODE, "KES")
            .set(DEPOSIT_PRODUCT.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT.CREATED_BY, admin)
            .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
            .set(DEPOSIT_PRODUCT.UPDATED_BY, admin)
            .returning(DEPOSIT_PRODUCT.ID)
            .fetchSingle()
            .id!!
    }

    private fun version(
        organisation: UUID,
        admin: UUID,
        kind: Kind,
        product: UUID,
        terms: Pair<UUID, LocalDate>,
    ): UUID {
        val (mappingSet, start) = terms
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(DEPOSIT_PRODUCT_VERSION)
            .set(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID, organisation)
            .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_FAMILY, kind.family)
            .set(DEPOSIT_PRODUCT_VERSION.PRODUCT_TYPE, kind.type)
            .set(DEPOSIT_PRODUCT_VERSION.VERSION_NUMBER, 1)
            .set(DEPOSIT_PRODUCT_VERSION.STATUS, "PENDING")
            .set(DEPOSIT_PRODUCT_VERSION.DAY_COUNT, "ACTUAL_365")
            .set(DEPOSIT_PRODUCT_VERSION.INTEREST_PAYMENT, kind.interest)
            .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_INTEREST_BALANCE, BigDecimal.ZERO)
            .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_BALANCE, BigDecimal.ZERO)
            .set(DEPOSIT_PRODUCT_VERSION.DORMANCY_MONTHS, kind.dormancyMonths)
            .set(DEPOSIT_PRODUCT_VERSION.MAPPING_SET_ID, mappingSet)
            .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_FROM, start)
            .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_BY, admin)
            .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_AT, now)
            .set(DEPOSIT_PRODUCT_VERSION.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT_VERSION.CREATED_BY, admin)
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_AT, now)
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_BY, admin)
            .returning(DEPOSIT_PRODUCT_VERSION.ID)
            .fetchSingle()
            .id!!
    }

    private companion object {
        const val MONTHS_TO_DORMANCY = 12
    }
}
