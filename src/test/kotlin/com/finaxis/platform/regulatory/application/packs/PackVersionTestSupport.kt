package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import org.jooq.DSLContext
import org.jooq.Record
import java.time.LocalDate
import java.util.UUID

/**
 * Fixtures shared by the pack-version service tests (#509): the parameter set a licence class
 * needs, the audit and configuration-change rows of an act, and a market's business date moved
 * for one block and put back after it.
 */
internal object PackVersionTestSupport {
    /**
     * Every parameter the catalogue requires of every licence class (the identity keys), with the
     * valid values of [CatalogueSamples]. A known class takes its own full set.
     */
    fun everyClassSet(licenceClass: String): List<ProposedParameter> {
        val every =
            CatalogueSamples
                .validVersion(RegulatoryLicenceClasses.TIER3A)
                .filter { parameter ->
                    RegulatoryParameterCatalog
                        .definition(parameter.parameterKey)
                        ?.requiredFor
                        ?.containsAll(RegulatoryLicenceClasses.ALL) == true
                }
        return if (licenceClass in RegulatoryLicenceClasses.ALL) {
            CatalogueSamples.validVersion(licenceClass)
        } else {
            every
        }
    }

    /**
     * Every `audit_event` row of [action] on [resourceId], oldest first, read after commit. Its
     * `metadata` is the row's metadata as text, which a test parses rather than matches.
     */
    fun auditRows(
        dsl: DSLContext,
        action: String,
        resourceId: UUID,
    ): List<Record> =
        dsl
            .fetch(
                "SELECT outcome, severity, reason, organisation_id, " +
                    "metadata_jsonb::text AS metadata FROM public.audit_event " +
                    "WHERE action = ? AND entity_id = ? ORDER BY event_time",
                action,
                resourceId,
            ).toList()

    /** Every configuration change row of [versionId], as it was written. */
    fun changeRecords(
        dsl: DSLContext,
        versionId: UUID,
    ): List<ChangeRecord> =
        dsl
            .fetch(
                "SELECT table_affected, column_affected, change_kind, approved_by " +
                    "FROM public.configuration_change WHERE entity_id = ? ORDER BY occurred_at, id",
                versionId,
            ).map {
                ChangeRecord(
                    table = it.get("table_affected", String::class.java),
                    column = it.get("column_affected", String::class.java),
                    kind = it.get("change_kind", String::class.java),
                    approvedBy = it.get("approved_by", UUID::class.java),
                )
            }

    /**
     * Runs [block] with a tenant of [market] whose business date is [date], then puts that
     * tenant's business date back, so the market's current date (decision I) is what it was.
     */
    fun <T> withBusinessDate(
        tenants: TenantAdminOrganisationFixture,
        ownerDsl: DSLContext,
        market: String,
        date: LocalDate,
        block: () -> T,
    ): T {
        val actor = tenants.createPlatformOperator("business-date")
        val organisationId = tenants.createActiveOrganisation("business-date", actor)
        ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, market)
            .where(ORGANISATION.ID.eq(organisationId))
            .execute()
        val original =
            checkNotNull(
                ownerDsl
                    .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                    .fetchSingle()
                    .value1(),
            )
        setDate(ownerDsl, organisationId, date)
        try {
            return block()
        } finally {
            setDate(ownerDsl, organisationId, original)
        }
    }

    private fun setDate(
        ownerDsl: DSLContext,
        organisationId: UUID,
        date: LocalDate,
    ) {
        ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .execute()
    }
}

/** One configuration change row of a version: its table, column, kind and approver, if any. */
internal data class ChangeRecord(
    val table: String,
    val column: String,
    val kind: String,
    val approvedBy: UUID?,
)
