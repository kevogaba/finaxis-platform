package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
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
     * Runs [block] with a fixture tenant whose ACTIVE binding names the pack [packId], whose
     * country is the pack's market and whose business date is [date], so the pack's current date
     * (#512 decision P) is [date] for the block. Everything it moved is put back afterwards: the
     * country, the business date and the binding's pack.
     *
     * Every tenant [TenantAdminOrganisationFixture] approves is bound to the seeded Kenyan pack
     * through the real approval (#512), so there is always a binding to move; a tenant without
     * one is a fixture defect and fails the test rather than being given a binding here.
     */
    fun <T> withBusinessDate(
        tenants: TenantAdminOrganisationFixture,
        ownerDsl: DSLContext,
        packId: UUID,
        date: LocalDate,
        block: () -> T,
    ): T {
        val market =
            ownerDsl
                .select(REGULATORY_PACK.MARKET_CODE)
                .from(REGULATORY_PACK)
                .where(REGULATORY_PACK.ID.eq(packId))
                .fetchSingle()
                .value1()
        val actor = tenants.createPlatformOperator("business-date")
        val organisationId = tenants.createActiveOrganisation("business-date", actor)
        // The originals are read before anything is written, so the finally block can restore them.
        val originalCountry = countryOf(ownerDsl, organisationId)
        val originalDate = currentDateOf(ownerDsl, organisationId)
        var binding: TenantBinding? = null
        try {
            val bound = activeBinding(ownerDsl, organisationId)
            binding = bound
            ownerDsl
                .update(ORGANISATION)
                .set(ORGANISATION.COUNTRY_CODE, market)
                .where(ORGANISATION.ID.eq(organisationId))
                .execute()
            ownerDsl
                .update(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.PACK_ID, packId)
                .where(ORGANISATION_REGULATORY_BINDING.ID.eq(bound.id))
                .execute()
            setDate(ownerDsl, organisationId, date)
            return block()
        } finally {
            // Every restore is unconditional: one that finds nothing changed writes the same value.
            binding?.let { restorePack(ownerDsl, it) }
            ownerDsl
                .update(ORGANISATION)
                .set(ORGANISATION.COUNTRY_CODE, originalCountry)
                .where(ORGANISATION.ID.eq(organisationId))
                .execute()
            setDate(ownerDsl, organisationId, originalDate)
        }
    }

    /** Moves the binding [withBusinessDate] changed back to the pack it named before. */
    private fun restorePack(
        ownerDsl: DSLContext,
        binding: TenantBinding,
    ) {
        ownerDsl
            .update(ORGANISATION_REGULATORY_BINDING)
            .set(ORGANISATION_REGULATORY_BINDING.PACK_ID, binding.originalPackId)
            .where(ORGANISATION_REGULATORY_BINDING.ID.eq(binding.id))
            .execute()
    }

    /** The tenant's ACTIVE binding, which [withBusinessDate] moves and then restores. */
    private fun activeBinding(
        ownerDsl: DSLContext,
        organisationId: UUID,
    ): TenantBinding {
        val existing =
            ownerDsl
                .select(
                    ORGANISATION_REGULATORY_BINDING.ID,
                    ORGANISATION_REGULATORY_BINDING.PACK_ID,
                ).from(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
                .and(
                    ORGANISATION_REGULATORY_BINDING.STATUS.eq(
                        RegulatoryBindingStatus.ACTIVE.name,
                    ),
                ).fetchOne()
        val row = checkNotNull(existing) { "The fixture tenant has no ACTIVE binding to move" }
        return TenantBinding(
            id = checkNotNull(row.value1()),
            originalPackId = checkNotNull(row.value2()),
        )
    }

    private fun countryOf(
        ownerDsl: DSLContext,
        organisationId: UUID,
    ): String =
        checkNotNull(
            ownerDsl
                .select(ORGANISATION.COUNTRY_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchSingle()
                .value1(),
        )

    private fun currentDateOf(
        ownerDsl: DSLContext,
        organisationId: UUID,
    ): LocalDate =
        checkNotNull(
            ownerDsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .fetchSingle()
                .value1(),
        )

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

    /** The binding [withBusinessDate] moves: its id and the pack it named before the move. */
    private class TenantBinding(
        val id: UUID,
        val originalPackId: UUID,
    )
}

/** One configuration change row of a version: its table, column, kind and approver, if any. */
internal data class ChangeRecord(
    val table: String,
    val column: String,
    val kind: String,
    val approvedBy: UUID?,
)
