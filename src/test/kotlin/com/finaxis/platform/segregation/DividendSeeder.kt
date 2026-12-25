package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_PRODUCT_RATE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants a tenant's DRAFT dividend with one rate and one allocation (#559) as rows, for the reason
 * [ShareResourceSeeder] gives. The by-laws version has no foreign key, so any id will do.
 */
internal class DividendSeeder(
    private val dsl: DSLContext,
) {
    /** The dividend of [appropriation] at one rate for [product], which pays [account]. */
    fun seed(
        holder: ShareAccountSeeder.Holder,
        appropriation: UUID,
        product: UUID,
        account: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        val declaration =
            dsl
                .insertInto(DIVIDEND_DECLARATION)
                .set(DIVIDEND_DECLARATION.ORGANISATION_ID, holder.organisation)
                .set(DIVIDEND_DECLARATION.APPROPRIATION_ID, appropriation)
                .set(DIVIDEND_DECLARATION.TOTAL_DECLARED, BigDecimal.ONE)
                .set(DIVIDEND_DECLARATION.BASIS, "YEAR_END_BALANCE")
                .set(DIVIDEND_DECLARATION.ELIGIBILITY, "HOLDER_AT_YEAR_END")
                .set(DIVIDEND_DECLARATION.REQUESTED_RUN, 1)
                .set(DIVIDEND_DECLARATION.COMPUTATION_RUN, 1)
                .set(DIVIDEND_DECLARATION.BYLAW_VERSION_ID, UUID.fromString(BYLAWS))
                .set(DIVIDEND_DECLARATION.STATUS, "DRAFT")
                .set(DIVIDEND_DECLARATION.CREATED_AT, now)
                .set(DIVIDEND_DECLARATION.CREATED_BY, holder.admin)
                .set(DIVIDEND_DECLARATION.UPDATED_AT, now)
                .returning(DIVIDEND_DECLARATION.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(DIVIDEND_PRODUCT_RATE)
            .set(DIVIDEND_PRODUCT_RATE.ORGANISATION_ID, holder.organisation)
            .set(DIVIDEND_PRODUCT_RATE.DIVIDEND_DECLARATION_ID, declaration)
            .set(DIVIDEND_PRODUCT_RATE.SHARE_PRODUCT_ID, product)
            .set(DIVIDEND_PRODUCT_RATE.RATE_PERCENT, BigDecimal.TEN)
            .set(DIVIDEND_PRODUCT_RATE.CREATED_AT, now)
            .set(DIVIDEND_PRODUCT_RATE.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(DIVIDEND_ALLOCATION)
            .set(DIVIDEND_ALLOCATION.ORGANISATION_ID, holder.organisation)
            .set(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID, declaration)
            .set(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID, account)
            .set(DIVIDEND_ALLOCATION.COMPUTATION_RUN, 1)
            .set(DIVIDEND_ALLOCATION.BASIS_AMOUNT, BigDecimal.TEN)
            .set(DIVIDEND_ALLOCATION.GROSS, BigDecimal.ONE)
            .set(DIVIDEND_ALLOCATION.STATUS, "COMPUTED")
            .set(DIVIDEND_ALLOCATION.CREATED_AT, now)
            .set(DIVIDEND_ALLOCATION.UPDATED_AT, now)
            .execute()
        return declaration
    }

    private companion object {
        const val BYLAWS = "00000000-0000-0000-0559-000000000001"
    }
}
