package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.application.deployment.DeploymentTenantStore
import com.finaxis.platform.regulatory.application.deployment.TenantGroup
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The jOOQ adapter behind [DeploymentTenantStore] (#514). Every query excludes the `PLATFORM`
 * organisation, and none selects a name, a code, a registration number or any other tenant text:
 * counts by country and status, and ids.
 *
 * An unbound tenant is one in the given statuses with no `organisation_regulatory_binding` row in
 * `ACTIVE` or `ENDED` whose `[effective_from, effective_to]` (inclusive, open when `effective_to`
 * is null) contains the tenant's current business date. A tenant with no `business_date` row has
 * a null date, which no binding contains, so it is unbound.
 *
 * Reads only, in autocommit: each statement is one snapshot, and nothing here locks a row.
 */
@Component
class JooqDeploymentTenantStore(
    private val dsl: DSLContext,
) : DeploymentTenantStore {
    override fun countOutside(markets: Set<String>): List<TenantGroup> =
        dsl
            .select(ORGANISATION.COUNTRY_CODE, ORGANISATION.STATUS, DSL.count())
            .from(ORGANISATION)
            .where(notPlatform())
            .and(ORGANISATION.COUNTRY_CODE.notIn(markets))
            .groupBy(ORGANISATION.COUNTRY_CODE, ORGANISATION.STATUS)
            .orderBy(ORGANISATION.COUNTRY_CODE, ORGANISATION.STATUS)
            .fetch {
                TenantGroup(
                    countryCode = it.value1().required(),
                    status = it.value2().required(),
                    count = it.value3().toLong(),
                )
            }

    override fun sampleOutside(
        markets: Set<String>,
        statuses: Set<String>,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(notPlatform())
            .and(ORGANISATION.COUNTRY_CODE.notIn(markets))
            .and(ORGANISATION.STATUS.`in`(statuses))
            .orderBy(ORGANISATION.ID)
            .limit(limit)
            .fetch { it.value1().required() }

    override fun countUnbound(statuses: Set<String>): Long =
        dsl
            .selectCount()
            .from(ORGANISATION)
            .leftJoin(BUSINESS_DATE)
            .on(BUSINESS_DATE.ORGANISATION_ID.eq(ORGANISATION.ID))
            .where(unboundCondition(statuses))
            .fetchOne(0, Long::class.java) ?: 0L

    override fun sampleUnbound(
        statuses: Set<String>,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .leftJoin(BUSINESS_DATE)
            .on(BUSINESS_DATE.ORGANISATION_ID.eq(ORGANISATION.ID))
            .where(unboundCondition(statuses))
            .orderBy(ORGANISATION.ID)
            .limit(limit)
            .fetch { it.value1().required() }

    private fun notPlatform(): Condition = ORGANISATION.ID.ne(PlatformOrganisation.ID)

    private fun unboundCondition(statuses: Set<String>): Condition =
        notPlatform()
            .and(ORGANISATION.STATUS.`in`(statuses))
            .and(
                DSL.notExists(
                    DSL
                        .selectOne()
                        .from(ORGANISATION_REGULATORY_BINDING)
                        .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(ORGANISATION.ID))
                        .and(ORGANISATION_REGULATORY_BINDING.STATUS.`in`(IN_FORCE))
                        .and(BUSINESS_DATE.CURRENT_BUSINESS_DATE.isNotNull)
                        .and(
                            ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM
                                .le(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
                        ).and(
                            ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO
                                .isNull
                                .or(
                                    ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO
                                        .ge(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
                                ),
                        ),
                ),
            )

    private companion object {
        /** The binding statuses that bind a tenant on a date (ERD #512, decision H). */
        val IN_FORCE: List<String> = listOf("ACTIVE", "ENDED")
    }
}

/** The message of a read that the schema's NOT NULL columns should have answered. */
private const val NOT_NULL = "deployment query returned a null from a NOT NULL column"

/** The value of a NOT NULL column of a query this store reads; never null on the schema. */
private fun <T : Any> T?.required(): T = checkNotNull(this) { NOT_NULL }
