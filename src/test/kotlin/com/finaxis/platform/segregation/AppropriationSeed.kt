package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** What a seeded appropriation needs of its tenant: who made it, one account and the year. */
internal data class AppropriationSeed(
    val organisationId: UUID,
    val maker: UUID,
    val accountId: UUID,
    val fiscalYearId: UUID,
    val periodEnd: LocalDate,
)

/**
 * A `DRAFT` surplus appropriation of the seeded year with one line, inserted directly: the
 * service would need a closed year, which no seeded tenant has.
 */
internal fun seedDraftAppropriation(
    dsl: DSLContext,
    seed: AppropriationSeed,
): UUID {
    val now = OffsetDateTime.now()
    val yearEnd = seed.periodEnd.withDayOfYear(seed.periodEnd.lengthOfYear())
    val id =
        requireNotNull(
            dsl
                .insertInto(SURPLUS_APPROPRIATION)
                .set(SURPLUS_APPROPRIATION.ORGANISATION_ID, seed.organisationId)
                .set(SURPLUS_APPROPRIATION.YEAR_END_DATE, yearEnd)
                .set(SURPLUS_APPROPRIATION.FISCAL_YEAR_ID, seed.fiscalYearId)
                .set(SURPLUS_APPROPRIATION.AGM_DATE, yearEnd.plusDays(1))
                .set(SURPLUS_APPROPRIATION.POSTING_DATE, yearEnd.plusDays(2))
                .set(SURPLUS_APPROPRIATION.SURPLUS_SOURCE, "LEDGER")
                .set(SURPLUS_APPROPRIATION.NET_SURPLUS, BigDecimal.ONE)
                .set(SURPLUS_APPROPRIATION.FUNCTIONAL_CURRENCY_CODE, "KES")
                .set(SURPLUS_APPROPRIATION.STATUS, "DRAFT")
                .set(SURPLUS_APPROPRIATION.CREATED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_BY, seed.maker)
                .set(SURPLUS_APPROPRIATION.UPDATED_AT, now)
                .returning(SURPLUS_APPROPRIATION.ID)
                .fetchOne()
                ?.id,
        )
    dsl
        .insertInto(SURPLUS_APPROPRIATION_LINE)
        .set(SURPLUS_APPROPRIATION_LINE.ORGANISATION_ID, seed.organisationId)
        .set(SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID, id)
        .set(SURPLUS_APPROPRIATION_LINE.LINE_NUMBER, 1)
        .set(SURPLUS_APPROPRIATION_LINE.KIND, "RESERVE_TRANSFER")
        .set(SURPLUS_APPROPRIATION_LINE.GL_ACCOUNT_ID, seed.accountId)
        .set(SURPLUS_APPROPRIATION_LINE.AMOUNT, BigDecimal.ONE)
        .set(SURPLUS_APPROPRIATION_LINE.CREATED_AT, now)
        .set(SURPLUS_APPROPRIATION_LINE.UPDATED_AT, now)
        .execute()
    return id
}
