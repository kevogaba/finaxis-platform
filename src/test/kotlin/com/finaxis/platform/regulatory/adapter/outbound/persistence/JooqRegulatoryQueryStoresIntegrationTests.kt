package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.regulatory.application.query.BindingQueryStore
import com.finaxis.platform.regulatory.application.query.PackFilter
import com.finaxis.platform.regulatory.application.query.PackQueryStore
import com.finaxis.platform.regulatory.application.query.RegulatoryPageRequest
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The read ports of the regulatory REST routes (#513) against PostgreSQL as the application role.
 *
 * Markets `XU` (packs and versions) and `XV` (tenants and bindings), years 2059 and 2060. Packs and
 * tenants are shared by every test of the context, so each assertion narrows to the ids this class
 * wrote. The owner writes the rows the application role may not (packs, tenants, business dates).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryQueryStoresIntegrationTests(
    private val packs: PackQueryStore,
    private val bindings: BindingQueryStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl = database.ownerDsl
    private val fixture = RegulatorySchemaFixture(dsl, ownerDsl)
    private val support = RegulatoryBindingTestSupport(dsl, ownerDsl)

    @Test
    fun `listPacks filters by market and status and pages by code`() {
        val first = support.insertPack(PACK_MARKET)
        val second = support.insertPack(PACK_MARKET)
        val retired = support.insertPack(PACK_MARKET)
        ownerDsl
            .update(REGULATORY_PACK)
            .set(REGULATORY_PACK.STATUS, RegulatoryPackStatus.RETIRED.name)
            .where(REGULATORY_PACK.ID.eq(retired))
            .execute()
        val active = PackFilter(PACK_MARKET, RegulatoryPackStatus.ACTIVE)

        val total = packs.listPacks(active, RegulatoryPageRequest(0, 1)).totalItems
        val collected =
            (0 until total).map { page ->
                packs.listPacks(active, RegulatoryPageRequest(page.toInt(), 1)).items.single()
            }

        val ids = collected.map { it.id }
        assertTrue(ids.containsAll(listOf(first, second)))
        assertTrue(retired !in ids)
        assertTrue(
            collected.all {
                it.marketCode == PACK_MARKET && it.status == RegulatoryPackStatus.ACTIVE
            },
        )
        assertEquals(collected.map { it.packCode }.sorted(), collected.map { it.packCode })
        val retiredOnly =
            packs.listPacks(
                PackFilter(PACK_MARKET, RegulatoryPackStatus.RETIRED),
                RegulatoryPageRequest(0, 100),
            )
        assertTrue(retiredOnly.items.any { it.id == retired })
        assertTrue(retiredOnly.items.none { it.id == first || it.id == second })
    }

    @Test
    fun `listVersions pages newest number first and filters by status`() {
        val pack = support.insertPack(PACK_MARKET)
        fixture.insertVersion(
            pack,
            VersionRow(
                versionNumber = 1,
                effectiveFrom = LocalDate.of(2059, 1, 1),
                effectiveTo = LocalDate.of(2059, 3, 31),
            ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
        )
        val approved =
            fixture.insertVersion(
                pack,
                VersionRow(versionNumber = 2, effectiveFrom = LocalDate.of(2059, 4, 1))
                    .asStatus(RegulatoryPackVersionStatus.APPROVED),
            )
        fixture.insertVersion(
            pack,
            VersionRow(versionNumber = 3, effectiveFrom = LocalDate.of(2059, 5, 1)),
        )

        val firstPage = packs.listVersions(pack, null, RegulatoryPageRequest(0, 2))
        val secondPage = packs.listVersions(pack, null, RegulatoryPageRequest(1, 2))
        val onlyApproved =
            packs.listVersions(
                pack,
                RegulatoryPackVersionStatus.APPROVED,
                RegulatoryPageRequest(0, 10),
            )

        assertEquals(3L, firstPage.totalItems)
        assertEquals(listOf(3, 2), firstPage.items.map { it.versionNumber })
        assertEquals(listOf(1), secondPage.items.map { it.versionNumber })
        assertEquals(3L, secondPage.totalItems)
        assertEquals(listOf(approved), onlyApproved.items.map { it.id })
        assertEquals(1L, onlyApproved.totalItems)
    }

    @Test
    fun `findVersion of another pack is null`() {
        val pack = support.insertPack(PACK_MARKET)
        val other = support.insertPack(PACK_MARKET)
        val version = fixture.insertVersion(pack, VersionRow())

        assertEquals(version, packs.findVersion(pack, version)?.id)
        assertNull(packs.findVersion(other, version))
    }

    @Test
    fun `findPredecessor picks the latest earlier approved or superseded start`() {
        val pack = support.insertPack(PACK_MARKET)
        val first =
            fixture.insertVersion(
                pack,
                VersionRow(
                    versionNumber = 1,
                    effectiveFrom = LocalDate.of(2059, 1, 1),
                    effectiveTo = LocalDate.of(2059, 3, 31),
                ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
            )
        val second =
            fixture.insertVersion(
                pack,
                VersionRow(
                    versionNumber = 2,
                    effectiveFrom = LocalDate.of(2059, 4, 1),
                    effectiveTo = LocalDate.of(2059, 6, 30),
                ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
            )
        val third =
            fixture.insertVersion(
                pack,
                VersionRow(versionNumber = 3, effectiveFrom = LocalDate.of(2059, 7, 1))
                    .asStatus(RegulatoryPackVersionStatus.APPROVED),
            )
        fixture.insertVersion(
            pack,
            VersionRow(versionNumber = 4, effectiveFrom = LocalDate.of(2059, 2, 1)),
        )

        assertEquals(
            second,
            packs.findPredecessor(pack, LocalDate.of(2059, 7, 1), third)?.id,
        )
        assertEquals(
            first,
            packs.findPredecessor(pack, LocalDate.of(2059, 7, 1), second)?.id,
        )
        assertEquals(
            first,
            packs.findPredecessor(pack, LocalDate.of(2059, 2, 15), uuidV7())?.id,
        )
        assertNull(packs.findPredecessor(pack, LocalDate.of(2059, 1, 1), uuidV7()))
    }

    @Test
    fun `listBindings pages newest first, filters by status and carries the pack code`() {
        val tenant = support.insertOrganisation(market = TENANT_MARKET)
        val firstPack = support.insertPack(TENANT_MARKET)
        val secondPack = support.insertPack(TENANT_MARKET)
        val ended =
            support.insertBinding(
                tenant,
                firstPack,
                RegulatoryBindingStatus.ENDED.name,
                LocalDate.of(2059, 1, 1),
                LocalDate.of(2059, 6, 30),
            )
        val active =
            support.insertBinding(
                tenant,
                secondPack,
                RegulatoryBindingStatus.ACTIVE.name,
                LocalDate.of(2059, 7, 1),
            )

        val everything = bindings.listBindings(tenant, null, RegulatoryPageRequest(0, 10))
        val onlyEnded =
            bindings.listBindings(
                tenant,
                RegulatoryBindingStatus.ENDED,
                RegulatoryPageRequest(0, 10),
            )
        val secondPage = bindings.listBindings(tenant, null, RegulatoryPageRequest(1, 1))

        assertEquals(listOf(active, ended), everything.items.map { it.id })
        assertEquals(2L, everything.totalItems)
        assertEquals(listOf(ended), onlyEnded.items.map { it.id })
        assertEquals(packs.findPack(firstPack)?.packCode, onlyEnded.items.single().packCode)
        assertEquals(listOf(ended), secondPage.items.map { it.id })
    }

    @Test
    fun `findBinding of another tenant is null`() {
        val tenant = support.insertOrganisation(market = TENANT_MARKET)
        val other = support.insertOrganisation(market = TENANT_MARKET)
        val pack = support.insertPack(TENANT_MARKET)
        val binding =
            support.insertBinding(
                tenant,
                pack,
                RegulatoryBindingStatus.ACTIVE.name,
                LocalDate.of(2059, 1, 1),
            )

        assertEquals(binding, bindings.findBinding(tenant, binding)?.id)
        assertNull(bindings.findBinding(other, binding))
    }

    @Test
    fun `currentBusinessDate is null for a tenant without one`() {
        val tenant = support.insertOrganisation(market = TENANT_MARKET)
        assertNull(bindings.currentBusinessDate(tenant))

        support.insertBusinessDate(tenant, LocalDate.of(2059, 2, 1))

        assertEquals(LocalDate.of(2059, 2, 1), bindings.currentBusinessDate(tenant))
    }

    @Test
    fun `organisationExists is false for a fresh id and true for a tenant`() {
        val tenant = support.insertOrganisation(market = TENANT_MARKET)

        assertTrue(bindings.organisationExists(tenant))
        assertFalse(bindings.organisationExists(uuidV7()))
    }

    private companion object {
        /** The reserved market of the test packs (never deployed for a tenant). */
        const val PACK_MARKET = "XU"

        /** The reserved market of the test tenants and their bindings. */
        const val TENANT_MARKET = "XV"
    }
}
