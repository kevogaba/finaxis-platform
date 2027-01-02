package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.product.LoanProductName
import com.finaxis.platform.lending.application.product.LoanProductNames
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads what the products of a page of records are called, in one query. */
@Component
class JooqLoanProductNames(
    private val dsl: DSLContext,
) : LoanProductNames {
    override fun ofVersions(
        organisationId: UUID,
        versionIds: Set<UUID>,
    ): Map<UUID, LoanProductName> =
        if (versionIds.isEmpty()) {
            emptyMap()
        } else {
            dsl
                .select(LOAN_PRODUCT_VERSION.ID, LOAN_PRODUCT.ID, LOAN_PRODUCT.NAME)
                .from(LOAN_PRODUCT_VERSION)
                .join(LOAN_PRODUCT)
                .on(LOAN_PRODUCT.ORGANISATION_ID.eq(LOAN_PRODUCT_VERSION.ORGANISATION_ID))
                .and(LOAN_PRODUCT.ID.eq(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID))
                .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_PRODUCT_VERSION.ID.`in`(versionIds))
                .fetch()
                .associate { (version, product, name) ->
                    checkNotNull(version) to
                        LoanProductName(checkNotNull(product), checkNotNull(name))
                }
        }
}
