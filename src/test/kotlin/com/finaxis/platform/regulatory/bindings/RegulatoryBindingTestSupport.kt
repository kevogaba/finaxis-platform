package com.finaxis.platform.regulatory.bindings

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Rows for the regulatory binding tests (#512): a tenant of the reserved market [MARKET], a pack
 * of that market and a `business_date` row for the tenant.
 *
 * The organisation and its business date are written as the owner, because the application role
 * does not create tenants here; the pack goes through [RegulatorySchemaFixture.insertPackRow].
 * Every organisation has a tenant code of its own, so tests never share a tenant. Committed rows
 * use only the reserved markets (`XO` by default; `XP`, `XQ`, `XR`, `XS` for later tasks) and the
 * reserved years, as the plan requires.
 *
 * [dsl] is the application's connection and [ownerDsl] the owner's.
 */
class RegulatoryBindingTestSupport(
    private val dsl: DSLContext,
    private val ownerDsl: DSLContext,
) {
    /**
     * Writes a tenant of [market] (`XO` unless told otherwise) as the owner, in [status] (`DRAFT`
     * unless told otherwise); returns its id.
     */
    fun insertOrganisation(
        market: String = MARKET,
        status: String = "DRAFT",
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        ownerDsl
            .insertInto(ORGANISATION)
            .set(ORGANISATION.ID, id)
            .set(ORGANISATION.TENANT_CODE, "org-$id")
            .set(ORGANISATION.DISPLAY_NAME, "Binding test tenant")
            .set(ORGANISATION.COUNTRY_CODE, market)
            .set(ORGANISATION.BASE_CURRENCY_CODE, "KES")
            .set(ORGANISATION.TIMEZONE, "Africa/Nairobi")
            .set(ORGANISATION.STATUS, status)
            .set(ORGANISATION.CREATED_AT, now)
            .set(ORGANISATION.UPDATED_AT, now)
            .execute()
        return id
    }

    /** Writes the `business_date` row of [organisationId], current on [date], as the owner. */
    fun insertBusinessDate(
        organisationId: UUID,
        date: LocalDate,
    ) {
        ownerDsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .execute()
    }

    /**
     * Writes a binding row of [organisationId] to [packId] in [status], as the owner (the
     * application role writes no binding in a test); returns its id. The requester and the approver
     * are fresh actors, so the second-actor rule holds. A status other than `PENDING_APPROVAL`
     * records a decision. [effectiveFrom] and [effectiveTo] are the window: an `ENDED` row needs
     * its end. Actor columns carry no foreign key (ERD), so the actors need no rows.
     */
    fun insertBinding(
        organisationId: UUID,
        packId: UUID,
        status: String,
        effectiveFrom: LocalDate?,
        effectiveTo: LocalDate? = null,
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        val pending = status == PENDING
        ownerDsl
            .insertInto(ORGANISATION_REGULATORY_BINDING)
            .set(ORGANISATION_REGULATORY_BINDING.ID, id)
            .set(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID, organisationId)
            .set(ORGANISATION_REGULATORY_BINDING.PACK_ID, packId)
            .set(ORGANISATION_REGULATORY_BINDING.STATUS, status)
            .set(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM, effectiveFrom)
            .set(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO, effectiveTo)
            .set(ORGANISATION_REGULATORY_BINDING.REQUESTED_BY, uuidV7())
            .set(ORGANISATION_REGULATORY_BINDING.REQUESTED_AT, now)
            .set(ORGANISATION_REGULATORY_BINDING.APPROVED_BY, if (pending) null else uuidV7())
            .set(ORGANISATION_REGULATORY_BINDING.DECIDED_AT, if (pending) null else now)
            .set(ORGANISATION_REGULATORY_BINDING.CREATED_AT, now)
            .set(ORGANISATION_REGULATORY_BINDING.UPDATED_AT, now)
            .execute()
        return id
    }

    /**
     * Writes an `ACTIVE` pack of [market] (`XO` unless told otherwise) with a fresh licence class
     * as the owner; returns its id.
     */
    fun insertPack(market: String = MARKET): UUID {
        val licenceClass = "L" + uuidV7().toString().takeLast(12).uppercase()
        return RegulatorySchemaFixture(dsl, ownerDsl).insertPackRow(
            RegulatorySchemaFixture.PackDraft(
                marketCode = market,
                regulator = REGULATOR,
                licenceClass = licenceClass,
            ),
        )
    }

    companion object {
        /** The reserved market of every binding test tenant and pack (never deployed). */
        const val MARKET = "XO"

        /** The regulator part of the packs this support writes. */
        const val REGULATOR = "R512S"

        /** The status of a binding awaiting its checker. */
        const val PENDING = "PENDING_APPROVAL"
    }
}
