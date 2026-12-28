package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the platform pack read routes (#513, ADR 0060 W1, W2; rows 1-5): the list
 * pages and filters, the detail, the versions newest first, a version with its parameters, the
 * diff against the predecessor and against an explicit baseline, the 404 for a version of another
 * pack, the three refusals (no authority, no grant, a tenant caller), and the seeded Tanzanian
 * pack.
 *
 * Market `XU` (years 2059 and 2060). Each test writes its own packs with fresh licence classes and
 * asserts on their ids and codes only, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PlatformRegulatoryPackApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        proposals: PackVersionProposalService,
        decisions: PackVersionDecisionService,
        database: IsolatedPostgresDatabase,
    ) {
        private val ownerDsl: DSLContext = database.ownerDsl
        private val fixture =
            TenantAdminOrganisationFixture(organisationProvisioningService, ownerDsl)
        private val support = RegulatoryApiTestSupport(ownerDsl, apiJsonCodec, fixture)
        private val queryFixtures = RegulatoryQueryTestSupport(ownerDsl, proposals, decisions)

        @Test
        fun `lists packs filtered by market and pages`() {
            val operator = support.seedPlatformPerson("pack-list")
            val token = support.platformToken(operator, VIEW)
            val first = queryFixtures.freshPack(MARKET)
            val second = queryFixtures.freshPack(MARKET)

            val page = fetch(token, "$PACKS?market_code=$MARKET&size=100")
            val codes = page.items().map { it.text("pack_code") }
            assertTrue(first.packCode in codes, codes.toString())
            assertTrue(second.packCode in codes, codes.toString())
            assertTrue(page.items().all { it.text("market_code") == MARKET })
            assertEquals(100, page.path("page").path("size").asInt())
            assertEquals(0, page.path("page").path("number").asInt())

            val secondPage = fetch(token, "$PACKS?market_code=$MARKET&size=1&page=1")
            assertEquals(1, secondPage.items().size)
            assertEquals(1, secondPage.path("page").path("number").asInt())
            assertTrue(secondPage.path("page").path("has_previous").asBoolean())

            fetch(token, "$PACKS?market_code=$MARKET&size=101", expected = 400)
        }

        @Test
        fun `a market filter that is not two upper-case letters, or an unknown status, is a 400`() {
            val operator = support.seedPlatformPerson("pack-filter")
            val token = support.platformToken(operator, VIEW)

            for (query in listOf("market_code=ke", "market_code=KEN", "market_code=")) {
                val refused = fetch(token, "$PACKS?$query", expected = 400)
                assertEquals("invalid_parameter", refused.text("code"), query)
            }
            val badStatus = fetch(token, "$PACKS?status=BOGUS", expected = 400)
            assertEquals("invalid_parameter", badStatus.text("code"))
        }

        @Test
        fun `pack detail in snake_case, and an unknown pack is a 404`() {
            val operator = support.seedPlatformPerson("pack-detail")
            val token = support.platformToken(operator, VIEW)
            val pack = queryFixtures.freshPack(MARKET)

            val detail = fetch(token, "$PACKS/${pack.id}")
            assertEquals(pack.packCode, detail.text("pack_code"))
            assertEquals(MARKET, detail.text("market_code"))
            assertEquals(pack.licenceClass, detail.text("licence_class"))
            assertEquals("ACTIVE", detail.text("status"))

            val unknown = fetch(token, "$PACKS/${uuidV7()}", expected = 404)
            assertEquals("regulatory.pack_not_found", unknown.text("code"))
        }

        @Test
        fun `versions newest first, a version with its parameters, a diff of its predecessor`() {
            val maker = support.seedPlatformPerson("ver-maker")
            val checker = support.seedPlatformPerson("ver-checker")
            val token = support.platformToken(maker, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val parameters = queryFixtures.parametersOf(pack)
            val first = queryFixtures.approved(maker, checker, pack, JAN_2059, parameters)
            val second =
                queryFixtures.draft(
                    maker,
                    pack,
                    JAN_2060,
                    queryFixtures.withDefaultLanguage(parameters, "sw"),
                )

            val versions = fetch(token, "$PACKS/${pack.id}/versions")
            assertEquals(2L, versions.path("page").path("total_items").asLong())
            assertEquals(
                listOf(second.id, first.id),
                versions.items().map { UUID.fromString(it.text("id")) },
            )
            assertEquals(listOf(2, 1), versions.items().map { it.path("version_number").asInt() })

            val approved = fetch(token, "$PACKS/${pack.id}/versions?status=APPROVED")
            assertEquals(listOf(first.id.toString()), approved.items().map { it.text("id") })

            val detail = fetch(token, "$PACKS/${pack.id}/versions/${first.id}")
            assertEquals("APPROVED", detail.text("status"))
            val served = detail.path("parameters")
            assertEquals(parameters.size, served.size())
            val expected = parameters.associateBy { it.parameterKey }
            for (parameter in served) {
                val key = parameter.text("parameter_key")
                val stored = apiJsonCodec.mapper.readTree(expected.getValue(key).valueJson)
                assertEquals(stored, parameter.get("value"), key)
            }

            val changed = fetch(token, "$PACKS/${pack.id}/versions/${second.id}/diff")
            assertEquals(first.id.toString(), changed.text("against_version_id"))
            val difference = changed.path("differences").single()
            assertEquals("default_language", difference.text("parameter_key"))
            assertEquals("CHANGED", difference.text("kind"))
            assertEquals("en", difference.path("before").text("value"))
            assertEquals("sw", difference.path("after").text("value"))

            val firstDiff = fetch(token, "$PACKS/${pack.id}/versions/${first.id}/diff")
            assertTrue(firstDiff.path("against_version_id").isNull)
            val differences = firstDiff.path("differences")
            assertEquals(parameters.size, differences.size())
            assertTrue(differences.all { it.text("kind") == "ADDED" })
        }

        @Test
        fun `an explicit baseline diffs, and a version of another pack is a 404`() {
            val maker = support.seedPlatformPerson("ver-explicit")
            val checker = support.seedPlatformPerson("ver-explicit-checker")
            val token = support.platformToken(maker, VIEW)
            val mine = queryFixtures.freshPack(MARKET)
            val theirs = queryFixtures.freshPack(MARKET)
            val mineFirst = queryFixtures.approved(maker, checker, mine, JAN_2059)
            val mineSecond = queryFixtures.draft(maker, mine, JAN_2060)
            val theirsFirst = queryFixtures.approved(maker, checker, theirs, JAN_2059)

            val self =
                fetch(
                    token,
                    "$PACKS/${mine.id}/versions/${mineSecond.id}/diff?against=${mineSecond.id}",
                )
            assertEquals(0, self.path("differences").size())

            val explicit =
                fetch(
                    token,
                    "$PACKS/${mine.id}/versions/${mineSecond.id}/diff?against=${mineFirst.id}",
                )
            assertEquals(mineFirst.id.toString(), explicit.text("against_version_id"))

            val crossVersion =
                fetch(token, "$PACKS/${mine.id}/versions/${theirsFirst.id}", expected = 404)
            assertEquals("regulatory.pack_version_not_found", crossVersion.text("code"))
            val crossDiff =
                fetch(
                    token,
                    "$PACKS/${mine.id}/versions/${mineSecond.id}/diff?against=${theirsFirst.id}",
                    expected = 404,
                )
            assertEquals("regulatory.pack_version_not_found", crossDiff.text("code"))
            fetch(token, "$PACKS/${theirs.id}/versions/${mineFirst.id}", expected = 404)
        }

        @Test
        fun `a platform token without the authority is refused by the route`() {
            val operator = support.seedPlatformPerson("pack-no-authority")
            val token = support.platformToken(operator)
            val pack = queryFixtures.freshPack(MARKET)

            for (path in readPaths(pack.id, uuidV7())) {
                fetch(token, path, expected = 403)
            }
        }

        @Test
        fun `a token with the authority and no database grant is a named 403, unknown id too`() {
            val outsider = queryFixtures.bareUser("pack-outsider-http")
            val token = support.platformToken(outsider, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val refusal = "Missing permission: $VIEW."

            for (path in readPaths(pack.id, uuidV7()) + "$PACKS/${uuidV7()}") {
                val denied = fetch(token, path, expected = 403)
                assertEquals(refusal, denied.text("detail"), path)
            }
        }

        @Test
        fun `a tenant caller is refused with platform_context_required on every read`() {
            val tenantUser = queryFixtures.bareUser("pack-tenant-caller")
            val organisationId = fixture.createActiveOrganisation("reg-pack-tenant", tenantUser)
            val token = support.tenantToken(tenantUser, organisationId, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val paths =
                listOf(
                    PACKS,
                    "$PACKS/${pack.id}",
                    "$PACKS/${pack.id}/versions",
                    "$PACKS/${pack.id}/versions/${uuidV7()}",
                    "$PACKS/${pack.id}/versions/${uuidV7()}/diff",
                )

            for (path in paths) {
                val refused = fetch(token, path, expected = 403)
                assertEquals("platform_context_required", refused.text("code"), path)
            }
        }

        @Test
        fun `a seeded Tanzanian pack lists two languages in its version 2, version 1 superseded`() {
            val operator = support.seedPlatformPerson("pack-seeded-tz")
            val token = support.platformToken(operator, VIEW)

            val listed = fetch(token, "$PACKS?market_code=TZ&size=100")
            val tier3a = listed.items().single { it.text("pack_code") == "TZ-TCDC-TIER3A" }
            val packId = tier3a.text("id")
            val versions = fetch(token, "$PACKS/$packId/versions")
            val version1 = versions.items().single { it.path("version_number").asInt() == 1 }
            assertEquals("SUPERSEDED", version1.text("status"))
            val version2 = versions.items().single { it.path("version_number").asInt() == 2 }
            assertEquals("SUPERSEDED", version2.text("status"))
            // V135 succeeded it, to state the law on unclaimed savings.
            val version3 = versions.items().single { it.path("version_number").asInt() == 3 }
            assertEquals("APPROVED", version3.text("status"))

            // Version 2 (V66) is in force from 2027-01-01; it keeps version 1's languages.
            val detail = fetch(token, "$PACKS/$packId/versions/${version2.text("id")}")
            val languages =
                detail
                    .path("parameters")
                    .single { it.text("parameter_key") == "supported_languages" }
            assertEquals(apiJsonCodec.mapper.readTree("""["en","sw"]"""), languages.get("value"))
        }

        /**
         * One GET through MockMvc as [token], asserting the status first so a failure names
         * itself, and returning the JSON body.
         */
        private fun fetch(
            token: AppPrincipalAuthenticationToken,
            path: String,
            expected: Int = 200,
        ): JsonNode {
            val result = mockMvc.get(path) { with(authentication(token)) }.andReturn()
            val body = result.response.contentAsString
            assertEquals(expected, result.response.status, "$path: $body")
            return apiJsonCodec.mapper.readTree(body)
        }

        /**
         * Every read route of the pack set (rows 1-5) for [packId] and [versionId]: the packs, one
         * pack, its versions, one version and its diff. A version route is named with an id no pack
         * holds unless the caller passes a real one.
         */
        private fun readPaths(
            packId: UUID,
            versionId: UUID,
        ): List<String> =
            listOf(
                PACKS,
                "$PACKS/$packId",
                "$PACKS/$packId/versions",
                "$PACKS/$packId/versions/$versionId",
                "$PACKS/$packId/versions/$versionId/diff",
            )

        private fun JsonNode.items(): List<JsonNode> = path("items").toList()

        private fun JsonNode.text(field: String): String = path(field).asString()

        private companion object {
            const val MARKET = "XU"
            const val VIEW = RegulatoryPermissions.PACK_VIEW
            const val PACKS = ApiPaths.PLATFORM_REGULATORY_PACKS
            val JAN_2059: LocalDate = LocalDate.of(2059, 1, 1)
            val JAN_2060: LocalDate = LocalDate.of(2060, 1, 1)
        }
    }
