package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.resolution.TenantPackBindingLookup
import com.finaxis.platform.regulatory.application.resolution.UnboundTenantPackBindingLookup
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The version-in-force reads (#510, decision E) and the binding placeholder's answer, against
 * PostgreSQL as the application role. Market `XM`, year 2048, regulators `R510M` plus a counter.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryPackVersionInForceIntegrationTests(
    private val store: RegulatoryPackVersionStore,
    private val bindings: TenantPackBindingLookup,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)

    @Test
    fun `findInForce is null before the first version starts`() {
        val packId = newPack()
        fixture.insertVersion(
            packId,
            VersionRow(effectiveFrom = LocalDate.of(2048, 3, 1))
                .asStatus(RegulatoryPackVersionStatus.APPROVED),
        )

        assertNull(store.findInForce(packId, LocalDate.of(2048, 2, 29)))
    }

    @Test
    fun `findInForce hands over from a superseded version to its successor on the boundary`() {
        val packId = newPack()
        val first =
            fixture.insertVersion(
                packId,
                VersionRow(
                    versionNumber = 1,
                    effectiveFrom = LocalDate.of(2048, 3, 1),
                    effectiveTo = LocalDate.of(2048, 6, 30),
                ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
            )
        val second =
            fixture.insertVersion(
                packId,
                VersionRow(
                    versionNumber = 2,
                    effectiveFrom = LocalDate.of(2048, 7, 1),
                ).asStatus(RegulatoryPackVersionStatus.APPROVED),
            )

        assertEquals(first, store.findInForce(packId, LocalDate.of(2048, 3, 1))?.id)
        assertEquals(first, store.findInForce(packId, LocalDate.of(2048, 6, 30))?.id)
        assertEquals(second, store.findInForce(packId, LocalDate.of(2048, 7, 1))?.id)
        assertEquals(second, store.findInForce(packId, LocalDate.of(2099, 12, 31))?.id)
    }

    @Test
    fun `findInForce ignores draft, pending, rejected and cancelled versions`() {
        val statuses =
            listOf(
                RegulatoryPackVersionStatus.DRAFT,
                RegulatoryPackVersionStatus.PENDING_APPROVAL,
                RegulatoryPackVersionStatus.REJECTED,
                RegulatoryPackVersionStatus.CANCELLED,
            )
        statuses.forEach { status ->
            // One pack per status: at most one version per pack may be in preparation.
            val packId = newPack()
            fixture.insertVersion(
                packId,
                VersionRow(effectiveFrom = LocalDate.of(2048, 1, 1)).asStatus(status),
            )

            assertNull(store.findInForce(packId, LocalDate.of(2048, 1, 1)), status.name)
            assertNull(store.findInForce(packId, LocalDate.of(2050, 1, 1)), status.name)
        }
    }

    @Test
    fun `findInForce does not cross packs`() {
        val other = newPack()
        fixture.insertVersion(
            other,
            VersionRow(effectiveFrom = LocalDate.of(2048, 1, 1))
                .asStatus(RegulatoryPackVersionStatus.APPROVED),
        )
        val packId = newPack()

        assertNull(store.findInForce(packId, LocalDate.of(2048, 6, 1)))
    }

    @Test
    fun `listInForce pages in id order and returns only approved and superseded versions`() {
        val packs = List(3) { newPack() }
        val approved = mutableListOf<UUID>()
        val excluded = mutableListOf<UUID>()
        packs.forEach { packId ->
            approved +=
                fixture.insertVersion(
                    packId,
                    VersionRow(
                        versionNumber = 1,
                        effectiveFrom = LocalDate.of(2048, 1, 1),
                        effectiveTo = LocalDate.of(2048, 2, 1),
                    ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
                )
            approved +=
                fixture.insertVersion(
                    packId,
                    VersionRow(
                        versionNumber = 2,
                        effectiveFrom = LocalDate.of(2048, 3, 1),
                    ).asStatus(RegulatoryPackVersionStatus.APPROVED),
                )
            excluded +=
                fixture.insertVersion(
                    packId,
                    VersionRow(
                        versionNumber = 3,
                        effectiveFrom = LocalDate.of(2048, 4, 1),
                    ).asStatus(RegulatoryPackVersionStatus.DRAFT),
                )
        }

        val seen = mutableListOf<UUID>()
        var cursor: UUID? = null
        var pages = 0
        do {
            val page = store.listInForce(cursor, limit = 2)
            // Every row of a page sorts after the cursor it was read from. A regression to `>=`
            // repeats the cursor row, and this fails at once instead of looping on full pages.
            val from = cursor?.toString()
            assertTrue(from == null || page.all { it.id.toString() > from }, "page $pages repeats")
            seen += page.map { it.id }
            cursor = page.lastOrNull()?.id
            pages += 1
            assertTrue(pages <= MAX_PAGES, "paging did not end within $MAX_PAGES pages")
        } while (page.size == 2)

        // PostgreSQL orders uuid bytes, which is the lower-case hex text order; java.util.UUID's
        // compareTo is signed, so compare the text.
        val mine = seen.filter { it in approved || it in excluded }.map(UUID::toString)
        assertEquals(approved.map(UUID::toString).sorted(), mine)
        assertTrue(excluded.none { it in seen })
        assertEquals(seen.map(UUID::toString).sorted(), seen.map(UUID::toString))
    }

    @Test
    fun `listInForce refuses a limit outside one to one thousand and accepts both bounds`() {
        assertFailsWith<IllegalArgumentException> { store.listInForce(null, limit = 0) }
        assertFailsWith<IllegalArgumentException> { store.listInForce(null, limit = 1001) }
        assertTrue(store.listInForce(null, limit = 1).size <= 1)
        assertTrue(store.listInForce(null, limit = 1000).size <= 1000)
    }

    @Test
    fun `the context's binding lookup reports no binding`() {
        assertIs<UnboundTenantPackBindingLookup>(bindings)
        assertNull(bindings.boundPackId(uuidV7(), LocalDate.of(2048, 1, 1)))
    }

    private fun newPack(): UUID {
        val n = counter.incrementAndGet()
        return fixture.insertPackRow(
            PackDraft(marketCode = MARKET, regulator = "R510M$n", licenceClass = "P10M"),
        )
    }

    private companion object {
        const val MARKET = "XM"

        /** A paging walk over a shared table ends long before this; more means it is looping. */
        const val MAX_PAGES = 10_000
        val counter = AtomicInteger()
    }
}
