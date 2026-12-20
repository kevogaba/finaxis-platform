package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.regulatory.application.bindings.BindingTenant
import com.finaxis.platform.regulatory.application.bindings.BindingTenantFacts
import org.jooq.DSLContext
import org.jooq.Record
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The jOOQ adapter behind [BindingTenantFacts] (#512). It follows the plan's lock order
 * (Assumption 6): the organisation first, `business_date` last. It reads the tenant's
 * `organisation` row and its `business_date` row, each locked `FOR SHARE` for the caller's
 * transaction. Both reads assert that a transaction is active, because a share lock on an
 * autocommit connection is released as soon as its statement returns.
 */
@Component
class JooqBindingTenantFacts(
    private val dsl: DSLContext,
) : BindingTenantFacts {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockShared(organisationId: UUID): BindingTenant? {
        requireActiveTransaction("Locking a binding tenant for share")
        return dsl
            .select(ORGANISATION.ID, ORGANISATION.COUNTRY_CODE, ORGANISATION.STATUS)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .forShare()
            .fetchOne()
            ?.let(::toTenant)
    }

    /** Unlocked, so it runs in a read-only transaction too (the tenant detail's pack code). */
    @Transactional(readOnly = true)
    override fun find(organisationId: UUID): BindingTenant? =
        dsl
            .select(ORGANISATION.ID, ORGANISATION.COUNTRY_CODE, ORGANISATION.STATUS)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne()
            ?.let(::toTenant)

    private fun toTenant(record: Record): BindingTenant =
        BindingTenant(
            organisationId = checkNotNull(record.get(ORGANISATION.ID)) { NOT_NULL },
            countryCode = checkNotNull(record.get(ORGANISATION.COUNTRY_CODE)) { NOT_NULL },
            status = checkNotNull(record.get(ORGANISATION.STATUS)) { NOT_NULL },
        )

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockBusinessDate(organisationId: UUID): LocalDate? {
        requireActiveTransaction("Locking a binding tenant's business date for share")
        return dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .forShare()
            .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
    }

    private companion object {
        /** The message of a read that the schema's NOT NULL columns should have answered. */
        const val NOT_NULL = "organisation row lacks a required column"
    }
}
