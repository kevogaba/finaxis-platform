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
import com.finaxis.platform.regulatory.application.packs.PackVersionTestSupport
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport.QueryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the platform pack-version acts over HTTP (#513, ADR 0060 W1, W2; rows 6-12):
 * the whole lifecycle through the routes, an idempotent replay, the request's refusals, the
 * refusals of the separation of duties with their `DENIED` rows, the pack scope of a version
 * route, and the cross-tenant refusal of every act.
 *
 * Market `XU`, years 2061-2063. Each test writes its own packs with fresh licence classes and
 * narrows its assertions to the versions it created, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PlatformRegulatoryPackVersionApiIntegrationTests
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
        fun `the whole lifecycle over HTTP`() {
            val maker = support.seedPlatformPerson("life-maker")
            val checker = support.seedPlatformPerson("life-checker")
            val makerToken = support.platformToken(maker, PROPOSE, APPROVE, VIEW)
            val checkerToken = support.platformToken(checker, PROPOSE, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)

            val createdCall = post(makerToken, versions, proposeBody(pack, JAN_2061))
            val created = parse(createdCall, 201)
            val v1 = created.text("id")
            assertEquals("DRAFT", created.text("status"))
            assertEquals(1, created.int("version_number"))
            assertEquals(1, created.int("parameter_revision"))
            assertEquals(maker.toString(), created.text("proposed_by"))
            assertTrue(location(createdCall)?.endsWith("/versions/$v1") == true)

            val amended = parse(patch(makerToken, "$versions/$v1", amendBody(pack)), 200)
            assertEquals(2, amended.int("parameter_revision"))

            val submitted = parse(post(makerToken, "$versions/$v1/submit"), 200)
            assertEquals("PENDING_APPROVAL", submitted.text("status"))
            assertTrue(submitted.path("content_digest").isString)

            val returned =
                parse(
                    post(checkerToken, "$versions/$v1/return", reasonBody(REASON)),
                    200,
                )
            assertEquals("DRAFT", returned.text("status"))
            assertEquals(REASON, returned.text("status_reason"))

            parse(post(makerToken, "$versions/$v1/submit"), 200)
            val approved = parse(post(checkerToken, "$versions/$v1/approve"), 200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals(checker.toString(), approved.text("approved_by"))

            val v2 = parse(post(makerToken, versions, proposeBody(pack, JAN_2062)), 201).text("id")
            parse(post(makerToken, "$versions/$v2/submit"), 200)
            val rejected =
                parse(post(checkerToken, "$versions/$v2/reject", reasonBody(REASON)), 200)
            assertEquals("REJECTED", rejected.text("status"))
            assertEquals(REASON, rejected.text("status_reason"))

            val third = parse(post(makerToken, versions, proposeBody(pack, JAN_2063)), 201)
            assertEquals(3, third.int("version_number"))
            val withdrawn =
                parse(
                    post(makerToken, "$versions/${third.text("id")}/withdraw", reasonBody(REASON)),
                    200,
                )
            assertEquals("CANCELLED", withdrawn.text("status"))
            assertEquals(REASON, withdrawn.text("status_reason"))
        }

        @Test
        fun `a replayed propose with the same Idempotency-Key is the same body, one version`() {
            val maker = support.seedPlatformPerson("replay-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val key = uuidV7()
            val body = proposeBody(pack, JAN_2061)

            val firstCall = post(token, versions, body, key)
            val first = parse(firstCall, 201)
            val replayCall = post(token, versions, body, key)
            val replay = parse(replayCall, 201)

            assertEquals(first, replay)
            assertEquals(location(firstCall), location(replayCall))
            assertEquals(1L, versionCount(pack))
        }

        @Test
        fun `101 parameters are a 400, and an unknown key is the catalogue's 422`() {
            val maker = support.seedPlatformPerson("size-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val one = singleParameter(pack)
            val tooMany = List(TOO_MANY) { one }.joinToString(",", "[", "]")

            val oversize =
                parse(post(token, versions, proposeBodyWith(tooMany, JAN_2061)), 400)
            assertEquals("validation_failed", oversize.text("code"))

            val unknown =
                codec().writeValueAsString(
                    codec().readTree(support.parametersJson(pack.licenceClass)),
                )
            val withUnknown = unknown.dropLast(1) + "," + UNKNOWN_KEY + "]"
            val refused =
                parse(post(token, versions, proposeBodyWith(withUnknown, JAN_2061)), 422)
            assertEquals("regulatory.parameter_key_unknown", refused.text("code"))
            assertEquals(0L, versionCount(pack))
        }

        @Test
        fun `an explicit null parameter value is 422 parameter_value_invalid, never a 500`() {
            val maker = support.seedPlatformPerson("null-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val array = codec().readTree(support.parametersJson(pack.licenceClass)) as ArrayNode
            (array[0] as ObjectNode).putNull("value")
            val body = proposeBodyWith(codec().writeValueAsString(array), JAN_2061)

            val refused = parse(post(token, versionsOf(pack), body), 422)

            assertEquals("regulatory.parameter_value_invalid", refused.text("code"))
            assertEquals(0L, versionCount(pack))
        }

        @Test
        fun `an omitted parameter value is 400 validation_failed on that field`() {
            val maker = support.seedPlatformPerson("omitted-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val array = codec().readTree(support.parametersJson(pack.licenceClass)) as ArrayNode
            (array[0] as ObjectNode).remove("value")
            val body = proposeBodyWith(codec().writeValueAsString(array), JAN_2061)

            val refused = parse(post(token, versionsOf(pack), body), 400)

            assertEquals("validation_failed", refused.text("code"))
            val fields = refused.path("violations").toList().map { it.path("field").asString() }
            assertEquals(listOf("parameters[0].value"), fields)
            assertEquals(0L, versionCount(pack))
        }

        @Test
        fun `an effective date not in the future is 422 effective_from_not_future`() {
            val maker = support.seedPlatformPerson("past-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)

            val refused = parse(post(token, versionsOf(pack), proposeBody(pack, PAST)), 422)
            assertEquals("regulatory.pack_version_effective_from_not_future", refused.text("code"))
        }

        @Test
        fun `the author cannot approve, the refusal is audited DENIED, the version unchanged`() {
            val maker = support.seedPlatformPerson("author-maker")
            val makerToken = support.platformToken(maker, PROPOSE, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val version =
                parse(
                    post(makerToken, versions, proposeBody(pack, JAN_2061)),
                    201,
                ).text("id")
            parse(post(makerToken, "$versions/$version/submit"), 200)

            val refused = parse(post(makerToken, "$versions/$version/approve"), 403)
            assertEquals("regulatory.pack_version_checker_is_author", refused.text("code"))

            val denied =
                PackVersionTestSupport
                    .auditRows(
                        ownerDsl,
                        "regulatory_pack_version.approve",
                        UUID.fromString(version),
                    ).filter { it.get("outcome", String::class.java) == "DENIED" }
            assertEquals(1, denied.size)
            assertEquals("PENDING_APPROVAL", read(makerToken, "$versions/$version").text("status"))
        }

        @Test
        fun `a checker cannot amend another draft, and a reject without a reason is 422`() {
            val maker = support.seedPlatformPerson("amend-maker")
            val checker = support.seedPlatformPerson("amend-checker")
            val makerToken = support.platformToken(maker, PROPOSE, VIEW)
            val checkerToken = support.platformToken(checker, PROPOSE, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val version =
                parse(
                    post(makerToken, versions, proposeBody(pack, JAN_2061)),
                    201,
                ).text("id")

            val notAuthor =
                parse(patch(checkerToken, "$versions/$version", amendBody(pack)), 403)
            assertEquals("regulatory.pack_version_not_author", notAuthor.text("code"))

            parse(post(makerToken, "$versions/$version/submit"), 200)
            val noReason =
                parse(post(checkerToken, "$versions/$version/reject", "{}"), 422)
            assertEquals("regulatory.pack_version_reason_required", noReason.text("code"))
        }

        @Test
        fun `a token without the authority is refused by every act, and no version is created`() {
            val operator = support.seedPlatformPerson("no-authority")
            val token = support.platformToken(operator)
            val pack = queryFixtures.freshPack(MARKET)

            for (act in actCalls(token, pack, uuidV7().toString())) {
                parse(act(), 403)
            }
            assertEquals(0L, versionCount(pack))
        }

        @Test
        fun `a token with the authority and no database grant is a named 403 on every act`() {
            val outsider = queryFixtures.bareUser("pack-version-outsider")
            val token = support.platformToken(outsider, PROPOSE, APPROVE)
            val pack = queryFixtures.freshPack(MARKET)
            val codes = listOf(PROPOSE, PROPOSE, PROPOSE, PROPOSE, APPROVE, APPROVE, APPROVE)

            val calls = actCalls(token, pack, uuidV7().toString())
            assertEquals(codes.size, calls.size)
            for ((act, code) in calls.zip(codes)) {
                val denied = parse(act(), 403)
                assertEquals("Missing permission: $code.", denied.text("detail"))
            }
            assertEquals(0L, versionCount(pack))
        }

        @Test
        fun `a bodiless withdraw, return or reject is 422, and so is a 501-character one`() {
            val maker = support.seedPlatformPerson("bodiless-maker")
            val checker = support.seedPlatformPerson("bodiless-checker")
            val makerToken = support.platformToken(maker, PROPOSE, VIEW)
            val checkerToken = support.platformToken(checker, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val draft =
                parse(post(makerToken, versions, proposeBody(pack, JAN_2061)), 201).text("id")

            val bareWithdraw = parse(post(makerToken, "$versions/$draft/withdraw"), 422)
            assertEquals("regulatory.pack_version_reason_required", bareWithdraw.text("code"))
            assertEquals("DRAFT", read(makerToken, "$versions/$draft").text("status"))
            val longWithdraw =
                parse(post(makerToken, "$versions/$draft/withdraw", longReason()), 422)
            assertEquals("regulatory.pack_version_reason_too_long", longWithdraw.text("code"))
            // A pack holds one version in preparation, so the draft is withdrawn before the next.
            parse(post(makerToken, "$versions/$draft/withdraw", reasonBody(REASON)), 200)

            val pending =
                parse(post(makerToken, versions, proposeBody(pack, JAN_2062)), 201).text("id")
            parse(post(makerToken, "$versions/$pending/submit"), 200)

            val bareReturn = parse(post(checkerToken, "$versions/$pending/return"), 422)
            assertEquals("regulatory.pack_version_reason_required", bareReturn.text("code"))
            val bareReject = parse(post(checkerToken, "$versions/$pending/reject"), 422)
            assertEquals("regulatory.pack_version_reason_required", bareReject.text("code"))

            val tooLong = parse(post(checkerToken, "$versions/$pending/return", longReason()), 422)
            assertEquals("regulatory.pack_version_reason_too_long", tooLong.text("code"))
            val tooLongReject =
                parse(post(checkerToken, "$versions/$pending/reject", longReason()), 422)
            assertEquals("regulatory.pack_version_reason_too_long", tooLongReject.text("code"))
            val still = read(makerToken, "$versions/$pending")
            assertEquals("PENDING_APPROVAL", still.text("status"))
        }

        @Test
        fun `a 500-character reason of supplementary-plane characters is accepted`() {
            val maker = support.seedPlatformPerson("astral-reason-maker")
            val makerToken = support.platformToken(maker, PROPOSE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val draft =
                parse(post(makerToken, versions, proposeBody(pack, JAN_2061)), 201).text("id")

            // 500 code points, 1000 UTF-16 units: the limit counts code points, not units.
            val withdrawn =
                parse(
                    post(makerToken, "$versions/$draft/withdraw", reasonBody(ASTRAL_500)),
                    200,
                )
            assertEquals("CANCELLED", withdrawn.text("status"))
        }

        @Test
        fun `a withdraw by a non-author is 403 not_author, a return by the submitter is refused`() {
            val maker = support.seedPlatformPerson("sod-maker")
            val other = support.seedPlatformPerson("sod-other")
            val makerToken = support.platformToken(maker, PROPOSE, APPROVE, VIEW)
            val otherToken = support.platformToken(other, PROPOSE, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val version =
                parse(post(makerToken, versions, proposeBody(pack, JAN_2061)), 201)
                    .text("id")

            val notAuthor =
                parse(post(otherToken, "$versions/$version/withdraw", reasonBody(REASON)), 403)
            assertEquals("regulatory.pack_version_not_author", notAuthor.text("code"))
            assertEquals("DRAFT", read(makerToken, "$versions/$version").text("status"))

            parse(post(makerToken, "$versions/$version/submit"), 200)
            // Submission is the author's own act, so no route makes another person the submitter;
            // the owner plants one, to prove the checker refusal the service keeps for it.
            ownerDsl.execute(
                "UPDATE public.regulatory_pack_version SET submitted_by = ? WHERE id = ?",
                other,
                UUID.fromString(version),
            )
            val submitterRefused =
                parse(post(otherToken, "$versions/$version/return", reasonBody(REASON)), 403)
            assertEquals(
                "regulatory.pack_version_checker_is_submitter",
                submitterRefused.text("code"),
            )
            val denied =
                PackVersionTestSupport
                    .auditRows(ownerDsl, RETURN_ACTION, UUID.fromString(version))
                    .filter { it.get("outcome", String::class.java) == "DENIED" }
            assertEquals(1, denied.size)
            assertEquals("PENDING_APPROVAL", read(makerToken, "$versions/$version").text("status"))
        }

        @Test
        fun `approving a draft is 409 regulatory pack_version_transition_not_allowed`() {
            val maker = support.seedPlatformPerson("draft-maker")
            val checker = support.seedPlatformPerson("draft-checker")
            val makerToken = support.platformToken(maker, PROPOSE, VIEW)
            val checkerToken = support.platformToken(checker, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val version =
                parse(
                    post(makerToken, versions, proposeBody(pack, JAN_2061)),
                    201,
                ).text("id")

            val refused = parse(post(checkerToken, "$versions/$version/approve"), 409)
            assertEquals("regulatory.pack_version_transition_not_allowed", refused.text("code"))
        }

        @Test
        fun `a version named under another pack is a 404 that changes nothing`() {
            val maker = support.seedPlatformPerson("scope-maker")
            val token = support.platformToken(maker, PROPOSE, VIEW)
            val owning = queryFixtures.freshPack(MARKET)
            val other = queryFixtures.freshPack(MARKET)
            val version =
                parse(post(token, versionsOf(owning), proposeBody(owning, JAN_2061)), 201)

            val wrongPack =
                parse(post(token, "${versionsOf(other)}/${version.text("id")}/submit"), 404)
            assertEquals("regulatory.pack_version_not_found", wrongPack.text("code"))
            assertEquals(
                "DRAFT",
                read(token, "${versionsOf(owning)}/${version.text("id")}").text("status"),
            )
        }

        @Test
        fun `every act is refused with platform_context_required for a tenant`() {
            val tenantUser = queryFixtures.bareUser("pack-version-tenant-caller")
            val organisationId = fixture.createActiveOrganisation("reg-version-tenant", tenantUser)
            val token = support.tenantToken(tenantUser, organisationId, PROPOSE, APPROVE, VIEW)
            val pack = queryFixtures.freshPack(MARKET)
            val versions = versionsOf(pack)
            val version = "$versions/${uuidV7()}"
            val calls =
                listOf(
                    post(token, versions, proposeBody(pack, JAN_2061)),
                    patch(token, version, amendBody(pack)),
                    post(token, "$version/submit"),
                    post(token, "$version/withdraw", reasonBody(REASON)),
                    post(token, "$version/return", reasonBody(REASON)),
                    post(token, "$version/reject", reasonBody(REASON)),
                    post(token, "$version/approve"),
                )

            for (call in calls) {
                val refused = parse(call, 403)
                assertEquals("platform_context_required", refused.text("code"))
            }
        }

        /** The versions collection path of [pack] under the platform prefix. */
        private fun versionsOf(pack: QueryPack): String = "$PACKS/${pack.id}/versions"

        /**
         * Each of the seven acts (rows 6-12) as a deferred call under [token], in row order, on
         * [pack] and the version [version]. A call sends its request when it is invoked.
         */
        private fun actCalls(
            token: AppPrincipalAuthenticationToken,
            pack: QueryPack,
            version: String,
        ): List<() -> MvcResult> {
            val versions = versionsOf(pack)
            val path = "$versions/$version"
            return listOf(
                { post(token, versions, proposeBody(pack, JAN_2061)) },
                { patch(token, path, amendBody(pack)) },
                { post(token, "$path/submit") },
                { post(token, "$path/withdraw", reasonBody(REASON)) },
                { post(token, "$path/return", reasonBody(REASON)) },
                { post(token, "$path/reject", reasonBody(REASON)) },
                { post(token, "$path/approve") },
            )
        }

        /** The proposal body of [pack]'s full valid parameter set, effective from [from]. */
        private fun proposeBody(
            pack: QueryPack,
            from: String,
        ): String = proposeBodyWith(support.parametersJson(pack.licenceClass), from)

        private fun proposeBodyWith(
            parameters: String,
            from: String,
        ): String =
            """{"effective_from":"$from","change_summary":"$SUMMARY","parameters":$parameters}"""

        /** The amend body: [pack]'s parameter set with one citation changed (a new revision). */
        private fun amendBody(pack: QueryPack): String {
            val array = codec().readTree(support.parametersJson(pack.licenceClass)) as ArrayNode
            (array[0] as ObjectNode).put("source_citation", AMENDED_CITATION)
            return """{"parameters":${codec().writeValueAsString(array)}}"""
        }

        /** A body of one valid parameter of [pack], repeated by the size test. */
        private fun singleParameter(pack: QueryPack): String =
            codec().writeValueAsString(
                codec().readTree(support.parametersJson(pack.licenceClass)).get(0),
            )

        private fun reasonBody(reason: String): String = """{"reason":"$reason"}"""

        /** A reason one code point over the limit. */
        private fun longReason(): String = reasonBody("a".repeat(TOO_LONG))

        private fun codec() = apiJsonCodec.mapper

        /** The number of versions the owner has written for [pack]. */
        private fun versionCount(pack: QueryPack): Long =
            ownerDsl
                .fetchOne(
                    "SELECT count(*) AS n FROM public.regulatory_pack_version WHERE pack_id = ?",
                    pack.id,
                )!!
                .get("n", Long::class.java)

        private fun post(
            token: AppPrincipalAuthenticationToken,
            path: String,
            body: String? = null,
            key: UUID = uuidV7(),
        ): MvcResult = send(MockMvcRequestBuilders.post(path), token, key, body)

        private fun patch(
            token: AppPrincipalAuthenticationToken,
            path: String,
            body: String? = null,
            key: UUID = uuidV7(),
        ): MvcResult = send(MockMvcRequestBuilders.patch(path), token, key, body)

        private fun send(
            request: MockHttpServletRequestBuilder,
            token: AppPrincipalAuthenticationToken,
            key: UUID,
            body: String?,
        ): MvcResult {
            request.with(authentication(token)).header(IDEMPOTENCY_KEY, key.toString())
            if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body)
            return mockMvc.perform(request).andReturn()
        }

        /** One GET as [token], its body parsed; asserts a 200. */
        private fun read(
            token: AppPrincipalAuthenticationToken,
            path: String,
        ): JsonNode {
            val result =
                mockMvc.perform(
                    MockMvcRequestBuilders.get(path).with(authentication(token)),
                )
            return parse(result.andReturn(), 200)
        }

        /** The JSON body of [result], after asserting its status so a failure names itself. */
        private fun parse(
            result: MvcResult,
            expected: Int,
        ): JsonNode {
            val body = result.response.contentAsString
            assertEquals(expected, result.response.status, body)
            return if (body.isBlank()) {
                apiJsonCodec.mapper.createObjectNode()
            } else {
                codec().readTree(
                    body,
                )
            }
        }

        private fun location(result: MvcResult): String? =
            result.response.getHeader(HttpHeaders.LOCATION)

        private fun JsonNode.text(field: String): String = path(field).asString()

        private fun JsonNode.int(field: String): Int = path(field).asInt()

        private companion object {
            const val MARKET = "XU"
            const val PROPOSE = RegulatoryPermissions.PACK_PROPOSE
            const val APPROVE = RegulatoryPermissions.PACK_APPROVE
            const val VIEW = RegulatoryPermissions.PACK_VIEW
            const val PACKS = ApiPaths.PLATFORM_REGULATORY_PACKS
            const val IDEMPOTENCY_KEY = "Idempotency-Key"
            const val SUMMARY = "Annual update"
            const val REASON = "The checker needs the revised citation"
            const val AMENDED_CITATION = "ADR 0060 W7 (amended)"
            const val TOO_MANY = 101
            const val TOO_LONG = 501
            val ASTRAL_500: String = "\uD83D\uDE00".repeat(500)
            const val RETURN_ACTION = "regulatory_pack_version.return"
            const val UNKNOWN_KEY =
                """{"parameter_key":"no_such_parameter","value":1,""" +
                    """"source_citation":"Unknown key test"}"""
            val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            val JAN_2061: String = LocalDate.of(2061, 1, 1).format(DATE_FORMAT)
            val JAN_2062: String = LocalDate.of(2062, 1, 1).format(DATE_FORMAT)
            val JAN_2063: String = LocalDate.of(2063, 1, 1).format(DATE_FORMAT)
            val PAST: String = LocalDate.of(2020, 1, 1).format(DATE_FORMAT)
        }
    }
