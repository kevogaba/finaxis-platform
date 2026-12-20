package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.InvalidPageRequestException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionErrors
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `@GatedRead` pack and version reads of the platform (#513, rows 1-5, decision G) against
 * PostgreSQL. Market `XU`, years 2059 and 2060. Each test writes its own packs (fresh licence
 * classes) and asserts on their ids only, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackQueryServiceIntegrationTests(
    private val queries: RegulatoryPackQueryService,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val support = RegulatoryQueryTestSupport(dsl, proposals, decisions)

    @Test
    fun `a caller without the view is refused before any read`() {
        val outsider = support.bareUser("pack-outsider")
        val pack = support.freshPack(MARKET)
        val unknown = uuidV7()

        assertEquals(
            VIEW,
            permissionRefusal {
                queries.listPacks(RegulatoryActor(outsider), FILTER, 0, 25)
            },
        )
        assertEquals(VIEW, permissionRefusal { queries.pack(RegulatoryActor(outsider), unknown) })
        assertEquals(
            VIEW,
            permissionRefusal {
                queries.versions(RegulatoryActor(outsider), unknown, null, 0, 25)
            },
        )
        assertEquals(
            VIEW,
            permissionRefusal {
                queries.version(RegulatoryActor(outsider), unknown, unknown)
            },
        )
        assertEquals(
            VIEW,
            permissionRefusal {
                queries.diff(RegulatoryActor(outsider), pack.id, unknown, null)
            },
        )
    }

    @Test
    fun `listPacks and versions page`() {
        val maker = tenants.createPlatformOperator("pack-page-maker")
        val checker = tenants.createPlatformOperator("pack-page-checker")
        val pack = support.freshPack(MARKET)
        val first = support.approved(maker, checker, pack, JAN_2059)
        val second = support.draft(maker, pack, JAN_2060)

        val newest =
            withRequestContext { queries.versions(RegulatoryActor(maker), pack.id, null, 0, 1) }
        val older =
            withRequestContext { queries.versions(RegulatoryActor(maker), pack.id, null, 1, 1) }
        val approved =
            withRequestContext {
                queries.versions(
                    RegulatoryActor(maker),
                    pack.id,
                    RegulatoryPackVersionStatus.APPROVED,
                    0,
                    10,
                )
            }
        val listed =
            withRequestContext {
                queries.listPacks(
                    RegulatoryActor(maker),
                    PackFilter(MARKET, RegulatoryPackStatus.ACTIVE),
                    0,
                    1,
                )
            }

        assertEquals(2L, newest.totalItems)
        assertEquals(listOf(second.id), newest.items.map { it.id })
        assertEquals(listOf(first.id), older.items.map { it.id })
        assertEquals(listOf(first.id), approved.items.map { it.id })
        assertEquals(1, listed.items.size)
        assertEquals(
            pack.packCode,
            withRequestContext {
                queries.pack(RegulatoryActor(maker), pack.id)
            }.packCode,
        )
        assertFailsWith<InvalidPageRequestException> {
            withRequestContext { queries.listPacks(RegulatoryActor(maker), FILTER, 0, 0) }
        }
    }

    @Test
    fun `an unknown pack and a version of another pack are not found`() {
        val maker = tenants.createPlatformOperator("pack-scope-maker")
        val mine = support.freshPack(MARKET)
        val theirs = support.freshPack(MARKET)
        val version = support.draft(maker, mine, JAN_2059)

        assertEquals(PACK_NOT_FOUND, refusalCode { queries.pack(RegulatoryActor(maker), uuidV7()) })
        assertEquals(
            PACK_VERSION_NOT_FOUND,
            refusalCode { queries.version(RegulatoryActor(maker), theirs.id, version.id) },
        )
    }

    @Test
    fun `version returns the parameters of its current revision`() {
        val maker = tenants.createPlatformOperator("pack-revision-maker")
        val pack = support.freshPack(MARKET)
        val parameters = support.parametersOf(pack)
        val proposed = support.draft(maker, pack, JAN_2059, parameters)
        val amended =
            support.amend(
                maker,
                pack,
                proposed.id,
                support.withDefaultLanguage(parameters, "sw"),
            )

        val detail =
            withRequestContext { queries.version(RegulatoryActor(maker), pack.id, amended.id) }

        assertEquals(2, detail.version.parameterRevision)
        assertEquals(pack.id, detail.pack.id)
        assertEquals(
            "\"sw\"",
            detail.parameters.single { it.parameterKey == DEFAULT_LANGUAGE }.valueJson,
        )
    }

    @Test
    fun `diff against the predecessor shows the changed key with both sides`() {
        val maker = tenants.createPlatformOperator("pack-diff-maker")
        val checker = tenants.createPlatformOperator("pack-diff-checker")
        val pack = support.freshPack(MARKET)
        val parameters = support.parametersOf(pack)
        val predecessor = support.approved(maker, checker, pack, JAN_2059, parameters)
        val successor =
            support.draft(maker, pack, JAN_2060, support.withDefaultLanguage(parameters, "sw"))

        val diff =
            withRequestContext { queries.diff(RegulatoryActor(maker), pack.id, successor.id, null) }

        assertEquals(predecessor.id, diff.againstVersionId)
        val changed = diff.differences.single()
        assertEquals(DEFAULT_LANGUAGE, changed.parameterKey)
        assertEquals(ParameterChangeKind.CHANGED, changed.kind)
        assertEquals("\"en\"", changed.before?.canonicalValueJson)
        assertEquals("\"sw\"", changed.after?.canonicalValueJson)
    }

    @Test
    fun `diff of a first version is all ADDED with no baseline`() {
        val maker = tenants.createPlatformOperator("pack-first-maker")
        val pack = support.freshPack(MARKET)
        val parameters = support.parametersOf(pack)
        val first = support.draft(maker, pack, JAN_2059, parameters)

        val diff =
            withRequestContext { queries.diff(RegulatoryActor(maker), pack.id, first.id, null) }

        assertNull(diff.againstVersionId)
        assertEquals(parameters.size, diff.differences.size)
        assertTrue(
            diff.differences.all {
                it.kind == ParameterChangeKind.ADDED && it.before == null && it.after != null
            },
        )
    }

    @Test
    fun `diff against another pack's version is not found`() {
        val maker = tenants.createPlatformOperator("pack-cross-maker")
        val mine = support.freshPack(MARKET)
        val theirs = support.freshPack(MARKET)
        val mineVersion = support.draft(maker, mine, JAN_2059)
        val theirsVersion = support.draft(maker, theirs, JAN_2059)

        val code =
            refusalCode {
                queries.diff(
                    RegulatoryActor(maker),
                    theirs.id,
                    theirsVersion.id,
                    againstId = mineVersion.id,
                )
            }

        assertEquals(PACK_VERSION_NOT_FOUND, code)
    }

    @Test
    fun `diff against itself is empty`() {
        val maker = tenants.createPlatformOperator("pack-self-maker")
        val pack = support.freshPack(MARKET)
        val version = support.draft(maker, pack, JAN_2059)

        val diff =
            withRequestContext {
                queries.diff(RegulatoryActor(maker), pack.id, version.id, againstId = version.id)
            }

        assertEquals(version.id, diff.againstVersionId)
        assertTrue(diff.differences.isEmpty())
    }

    /** The permission code a refused act names; the act must be refused, not answered. */
    private fun permissionRefusal(act: () -> Any): String =
        withRequestContext { assertFailsWith<MissingPermissionException>(block = { act() }) }
            .permissionCode

    /** The stable code of an application refusal. */
    private fun refusalCode(act: () -> Any): String =
        withRequestContext { assertFailsWith<ApplicationException>(block = { act() }) }.code

    private companion object {
        /** The reserved market of every pack this class writes. */
        const val MARKET = "XU"

        const val VIEW = "regulatory_pack.view"
        const val DEFAULT_LANGUAGE = "default_language"
        const val PACK_NOT_FOUND = RegulatoryPackVersionErrors.PACK_NOT_FOUND
        const val PACK_VERSION_NOT_FOUND = RegulatoryPackVersionErrors.PACK_VERSION_NOT_FOUND
        val JAN_2059: LocalDate = LocalDate.of(2059, 1, 1)
        val JAN_2060: LocalDate = LocalDate.of(2060, 1, 1)
        val FILTER = PackFilter(MARKET, null)
    }
}
