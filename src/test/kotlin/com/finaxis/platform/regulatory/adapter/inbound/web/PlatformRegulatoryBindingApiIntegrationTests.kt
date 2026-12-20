package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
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
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the tenant-binding routes over HTTP (#513, ADR 0060 W2, W3; rows 13-17): the
 * initial binding and a pack change through the routes, the list and its filter and pages, the
 * named refusals with their `DENIED` rows, the cross-tenant refusals, the platform-context
 * refusal, and an idempotent replay.
 *
 * Market `XV`, years 2063-2064. Each test writes its own tenants and packs (fresh licence classes)
 * and narrows its assertions to the bindings it created, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PlatformRegulatoryBindingApiIntegrationTests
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
        private val bindingRows = RegulatoryBindingTestSupport(ownerDsl, ownerDsl)
        private val queryFixtures = RegulatoryQueryTestSupport(ownerDsl, proposals, decisions)

        @Test
        fun `an initial binding of an unbound tenant is requested, approved and listed`() {
            val tenant = operatingTenant(MAR1_2063)
            val pack = support.freshPack(MARKET)
            val requester = support.seedPlatformPerson("initial-requester")
            val checker = support.seedPlatformPerson("initial-checker")
            val bindings = bindingsOf(tenant)

            val createdCall = post(platform(requester), bindings, requestBody(pack.code))
            val created = parse(createdCall, 201)
            val bindingId = created.text("id")
            assertEquals("PENDING_APPROVAL", created.text("status"))
            assertEquals(pack.code, created.text("regulatory_pack_code"))
            assertTrue(created.path("effective_from").isNull)
            assertEquals(requester.toString(), created.text("requested_by"))
            assertEquals("${bindingsOf(tenant)}/$bindingId", location(createdCall))

            val approved = parse(post(platform(checker), "$bindings/$bindingId/approve"), 200)
            assertEquals("ACTIVE", approved.text("status"))
            assertEquals("01-03-2063", approved.text("effective_from"))
            assertEquals(checker.toString(), approved.text("decided_by"))

            val listed = itemsOf(read(platform(requester), bindings))
            assertEquals("ACTIVE", listed.single { it.text("id") == bindingId }.text("status"))
            val detail = read(platform(requester), "$bindings/$bindingId")
            assertEquals(pack.code, detail.text("regulatory_pack_code"))
            assertEquals("ACTIVE", detail.text("status"))

            val approvedAgain = parse(post(platform(checker), "$bindings/$bindingId/approve"), 409)
            assertEquals("regulatory.binding_transition_not_allowed", approvedAgain.text("code"))
            val rejectedAgain =
                parse(
                    post(platform(checker), "$bindings/$bindingId/reject", reasonBody(REASON)),
                    409,
                )
            assertEquals("regulatory.binding_transition_not_allowed", rejectedAgain.text("code"))
            assertEquals("ACTIVE", read(platform(requester), "$bindings/$bindingId").text("status"))
        }

        @Test
        fun `a pack change ends the predecessor the day before and the list shows both`() {
            val tenant = operatingTenant(JUN1_2063)
            val firstId =
                bindingRows.insertBinding(
                    tenant,
                    support.freshPack(MARKET).id,
                    ACTIVE,
                    JAN1_2063,
                )
            val second = support.freshPack(MARKET)
            val requester = support.seedPlatformPerson("change-requester")
            val checker = support.seedPlatformPerson("change-checker")
            val bindings = bindingsOf(tenant)

            val requested =
                parse(post(platform(requester), bindings, requestBody(second.code, JAN1_2064)), 201)
            val secondId = requested.text("id")
            assertEquals("01-01-2064", requested.text("effective_from"))
            parse(post(platform(checker), "$bindings/$secondId/approve"), 200)

            val items = itemsOf(read(platform(requester), bindings))
            val ended = items.single { it.text("id") == firstId.toString() }
            assertEquals("ENDED", ended.text("status"))
            assertEquals("31-12-2063", ended.text("effective_to"))
            val active = items.single { it.text("id") == secondId }
            assertEquals("ACTIVE", active.text("status"))
            assertEquals("01-01-2064", active.text("effective_from"))
        }

        @Test
        fun `a rejection needs a reason, then keeps the tenant on its pack with that reason`() {
            val tenant = operatingTenant(MAR1_2063)
            val pack = support.freshPack(MARKET)
            val requester = support.seedPlatformPerson("reject-requester")
            val checker = support.seedPlatformPerson("reject-checker")
            val bindings = bindingsOf(tenant)
            val bindingId =
                parse(post(platform(requester), bindings, requestBody(pack.code)), 201).text("id")

            val noReason = parse(post(platform(checker), "$bindings/$bindingId/reject"), 422)
            assertEquals("regulatory.binding_reason_invalid", noReason.text("code"))

            val rejected =
                parse(
                    post(platform(checker), "$bindings/$bindingId/reject", reasonBody(REASON)),
                    200,
                )
            assertEquals("REJECTED", rejected.text("status"))
            assertEquals(REASON, rejected.text("decision_reason"))
            assertEquals(checker.toString(), rejected.text("decided_by"))
        }

        @Test
        fun `a 500-character reason of supplementary-plane characters is accepted`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("astral-binding-requester")
            val checker = support.seedPlatformPerson("astral-binding-checker")
            val bindings = bindingsOf(tenant)
            val body = requestBody(support.freshPack(MARKET).code)
            val bindingId = parse(post(platform(requester), bindings, body), 201).text("id")

            // 500 code points, 1000 UTF-16 units: the limit counts code points, not units.
            val rejected =
                parse(
                    post(platform(checker), "$bindings/$bindingId/reject", reasonBody(ASTRAL_500)),
                    200,
                )
            assertEquals("REJECTED", rejected.text("status"))
            assertEquals(ASTRAL_500, rejected.text("decision_reason"))
        }

        @Test
        fun `a bodiless reject and a 501-character reject are 422 binding_reason_invalid`() {
            val tenant = operatingTenant(MAR1_2063)
            val pack = support.freshPack(MARKET)
            val requester = support.seedPlatformPerson("bodiless-binding-requester")
            val checker = support.seedPlatformPerson("bodiless-binding-checker")
            val bindings = bindingsOf(tenant)
            val bindingId =
                parse(post(platform(requester), bindings, requestBody(pack.code)), 201).text("id")

            val bare = parse(post(platform(checker), "$bindings/$bindingId/reject"), 422)
            assertEquals("regulatory.binding_reason_invalid", bare.text("code"))
            val tooLong =
                parse(
                    post(
                        platform(checker),
                        "$bindings/$bindingId/reject",
                        reasonBody("a".repeat(TOO_LONG)),
                    ),
                    422,
                )
            assertEquals("regulatory.binding_reason_invalid", tooLong.text("code"))
            val still = read(platform(requester), "$bindings/$bindingId")
            assertEquals("PENDING_APPROVAL", still.text("status"))
        }

        @Test
        fun `the list filters by status and pages, newest request first`() {
            val tenant = operatingTenant(JUN1_2063)
            val firstId =
                bindingRows.insertBinding(
                    tenant,
                    support.freshPack(MARKET).id,
                    ACTIVE,
                    JAN1_2063,
                )
            val second = support.freshPack(MARKET)
            val requester = support.seedPlatformPerson("filter-requester")
            val checker = support.seedPlatformPerson("filter-checker")
            val bindings = bindingsOf(tenant)
            val secondId =
                parse(post(platform(requester), bindings, requestBody(second.code, JAN1_2064)), 201)
                    .text("id")
            parse(post(platform(checker), "$bindings/$secondId/approve"), 200)

            val active = read(platform(requester), "$bindings?status=ACTIVE")
            assertEquals(1L, active.path("page").path("total_items").asLong())
            assertEquals(secondId, itemsOf(active).single().text("id"))

            val secondPage = read(platform(requester), "$bindings?size=1&page=1")
            assertEquals(2L, secondPage.path("page").path("total_items").asLong())
            assertEquals(firstId.toString(), itemsOf(secondPage).single().text("id"))
        }

        @Test
        fun `the requester cannot approve their own binding, the refusal is audited DENIED`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("self-approver")
            val bindings = bindingsOf(tenant)
            val pack = support.freshPack(MARKET)
            val bindingId =
                parse(post(platform(requester), bindings, requestBody(pack.code)), 201).text("id")

            val refused = parse(post(platform(requester), "$bindings/$bindingId/approve"), 403)
            assertEquals("regulatory.binding_checker_is_requester", refused.text("code"))

            assertEquals(listOf("DENIED"), outcomesOf(tenant, APPROVE_ACTION))
            val still = read(platform(requester), "$bindings/$bindingId")
            assertEquals("PENDING_APPROVAL", still.text("status"))
        }

        @Test
        fun `the requester cannot reject their own binding, the refusal is audited DENIED`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("self-rejecter")
            val bindings = bindingsOf(tenant)
            val pack = support.freshPack(MARKET)
            val bindingId =
                parse(post(platform(requester), bindings, requestBody(pack.code)), 201).text("id")

            val refused =
                parse(
                    post(platform(requester), "$bindings/$bindingId/reject", reasonBody(REASON)),
                    403,
                )
            assertEquals("regulatory.binding_checker_is_requester", refused.text("code"))

            assertEquals(listOf("DENIED"), outcomesOf(tenant, REJECT_ACTION))
            val still = read(platform(requester), "$bindings/$bindingId")
            assertEquals("PENDING_APPROVAL", still.text("status"))
        }

        @Test
        fun `an approval after the business date reached the start is 422, nothing changes`() {
            val tenant = operatingTenant(JUN1_2063)
            bindingRows.insertBinding(tenant, support.freshPack(MARKET).id, ACTIVE, JAN1_2063)
            val requester = support.seedPlatformPerson("late-approval-requester")
            val checker = support.seedPlatformPerson("late-approval-checker")
            val bindings = bindingsOf(tenant)
            val change = support.freshPack(MARKET)
            val bindingId =
                parse(post(platform(requester), bindings, requestBody(change.code, JAN1_2064)), 201)
                    .text("id")

            ownerDsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, JAN1_2064)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant))
                .execute()

            val refused = parse(post(platform(checker), "$bindings/$bindingId/approve"), 422)
            assertEquals("regulatory.binding_effective_from_not_future", refused.text("code"))
            val still = read(platform(requester), "$bindings/$bindingId")
            assertEquals("PENDING_APPROVAL", still.text("status"))
        }

        @Test
        fun `a tenant that is not operating is 409 and the refusal is audited DENIED`() {
            val requester = support.seedPlatformPerson("deprovisioned-requester")
            val tenant = bindingRows.insertOrganisation(market = MARKET, status = "DEPROVISIONED")
            bindingRows.insertBusinessDate(tenant, MAR1_2063)
            val pack = support.freshPack(MARKET)

            val refused =
                parse(
                    post(platform(requester), bindingsOf(tenant), requestBody(pack.code)),
                    409,
                )
            assertEquals("regulatory.binding_tenant_not_operating", refused.text("code"))
            assertEquals(listOf("DENIED"), outcomesOf(tenant, REQUEST_ACTION))
        }

        @Test
        fun `a second request while one is pending is 409 binding_pending_exists`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("pending-requester")
            val bindings = bindingsOf(tenant)
            val first = support.freshPack(MARKET)
            parse(post(platform(requester), bindings, requestBody(first.code)), 201)

            val second = support.freshPack(MARKET)
            val refused = parse(post(platform(requester), bindings, requestBody(second.code)), 409)
            assertEquals("regulatory.binding_pending_exists", refused.text("code"))
        }

        @Test
        fun `a change dated on the business date is 422 binding_effective_from_not_future`() {
            val tenant = operatingTenant(JUN1_2063)
            bindingRows.insertBinding(tenant, support.freshPack(MARKET).id, ACTIVE, JAN1_2063)
            val requester = support.seedPlatformPerson("future-requester")
            val bindings = bindingsOf(tenant)
            val change = support.freshPack(MARKET)

            val refused =
                parse(post(platform(requester), bindings, requestBody(change.code, JUN1_2063)), 422)
            assertEquals("regulatory.binding_effective_from_not_future", refused.text("code"))
        }

        @Test
        fun `a market that is not deployed and another market's pack are 422`() {
            val requester = support.seedPlatformPerson("market-requester")
            val undeployed = operatingTenant(MAR1_2063, market = "XW")
            val refusedMarket =
                parse(
                    post(platform(requester), bindingsOf(undeployed), requestBody("XW-TST-NOPE")),
                    422,
                )
            assertEquals("regulatory.market_not_deployed", refusedMarket.text("code"))

            val tenant = operatingTenant(MAR1_2063)
            val otherMarket = support.freshPack("XU")
            val refusedPack =
                parse(
                    post(platform(requester), bindingsOf(tenant), requestBody(otherMarket.code)),
                    422,
                )
            assertEquals("regulatory.binding_market_mismatch", refusedPack.text("code"))
        }

        @Test
        fun `an unknown tenant is 404 binding_tenant_not_found on every binding route`() {
            val requester = support.seedPlatformPerson("unknown-tenant")
            val checker = support.seedPlatformPerson("unknown-tenant-checker")
            val missing = bindingsOf(uuidV7())

            val listed = read(platform(requester), missing, expected = 404)
            assertEquals("regulatory.binding_tenant_not_found", listed.text("code"))

            val pack = support.freshPack(MARKET)
            val requested = parse(post(platform(requester), missing, requestBody(pack.code)), 404)
            assertEquals("regulatory.binding_tenant_not_found", requested.text("code"))

            val approved = parse(post(platform(checker), "$missing/${uuidV7()}/approve"), 404)
            assertEquals("regulatory.binding_tenant_not_found", approved.text("code"))
            val rejected =
                parse(
                    post(platform(checker), "$missing/${uuidV7()}/reject", reasonBody(REASON)),
                    404,
                )
            assertEquals("regulatory.binding_tenant_not_found", rejected.text("code"))
        }

        @Test
        fun `each binding route is refused by a token lacking the authority it names`() {
            val bindings = bindingsOf(operatingTenant(MAR1_2063))
            val unknown = uuidV7()
            val nobody = support.platformToken(uuidV7())
            val requestAndView = support.platformToken(uuidV7(), REQUEST, VIEW)

            assertEquals(403, get(nobody, "$bindings/$unknown").response.status)
            assertEquals(403, post(nobody, "$bindings/$unknown/approve").response.status)
            assertEquals(
                403,
                post(nobody, "$bindings/$unknown/reject", reasonBody(REASON)).response.status,
            )
            assertEquals(403, post(requestAndView, "$bindings/$unknown/approve").response.status)
            assertEquals(
                403,
                post(requestAndView, "$bindings/$unknown/reject", reasonBody(REASON))
                    .response.status,
            )
        }

        @Test
        fun `the platform organisation cannot be bound, and its list is empty`() {
            val requester = support.seedPlatformPerson("platform-org")
            val bindings = bindingsOf(PlatformOrganisation.ID)
            val pack = support.freshPack(MARKET)

            val refused = parse(post(platform(requester), bindings, requestBody(pack.code)), 409)
            assertEquals("regulatory.binding_platform_organisation", refused.text("code"))
            val listed = read(platform(requester), bindings)
            assertEquals(0L, listed.path("page").path("total_items").asLong())
        }

        @Test
        fun `a binding of another tenant is 404 binding_not_found and changes nothing`() {
            val requester = support.seedPlatformPerson("cross-requester")
            val checker = support.seedPlatformPerson("cross-checker")
            val tenantA = operatingTenant(MAR1_2063)
            val tenantB = operatingTenant(MAR1_2063)
            val pack = support.freshPack(MARKET)
            val bindingId =
                parse(post(platform(requester), bindingsOf(tenantA), requestBody(pack.code)), 201)
                    .text("id")
            val wrong = bindingsOf(tenantB)

            val detail = read(platform(requester), "$wrong/$bindingId", expected = 404)
            assertEquals("regulatory.binding_not_found", detail.text("code"))
            val approve = parse(post(platform(checker), "$wrong/$bindingId/approve"), 404)
            assertEquals("regulatory.binding_not_found", approve.text("code"))
            val reject =
                parse(post(platform(checker), "$wrong/$bindingId/reject", reasonBody(REASON)), 404)
            assertEquals("regulatory.binding_not_found", reject.text("code"))

            val own = read(platform(requester), "${bindingsOf(tenantA)}/$bindingId")
            assertEquals("PENDING_APPROVAL", own.text("status"))
            val listedB = itemsOf(read(platform(requester), wrong))
            assertTrue(listedB.none { it.text("id") == bindingId })
        }

        @Test
        fun `a tenant-context caller is 403 platform_context_required on every route`() {
            val tenantUser = queryFixtures.bareUser("binding-tenant-caller")
            val organisationId = fixture.createActiveOrganisation("reg-binding-tenant", tenantUser)
            val token = support.tenantToken(tenantUser, organisationId, REQUEST, APPROVE, VIEW)
            val bindings = bindingsOf(organisationId)
            val body = requestBody(support.freshPack(MARKET).code)
            val calls =
                listOf(
                    get(token, bindings),
                    get(token, "$bindings/${uuidV7()}"),
                    post(token, bindings, body),
                    post(token, "$bindings/${uuidV7()}/approve"),
                    post(token, "$bindings/${uuidV7()}/reject", reasonBody(REASON)),
                )

            for (call in calls) {
                assertEquals("platform_context_required", parse(call, 403).text("code"))
            }
        }

        @Test
        fun `a token without the authority is 403, and with it but no grant a named 403`() {
            val bindings = bindingsOf(operatingTenant(MAR1_2063))
            val body = requestBody(support.freshPack(MARKET).code)
            val nobody = support.platformToken(uuidV7())
            assertEquals(403, get(nobody, bindings).response.status)
            assertEquals(403, post(nobody, bindings, body).response.status)

            val outsider = queryFixtures.bareUser("binding-outsider")
            val requestRefused =
                parse(post(support.platformToken(outsider, REQUEST), bindings, body), 403)
            assertEquals("Missing permission: $REQUEST.", requestRefused.text("detail"))
            val viewRefused = parse(get(support.platformToken(outsider, VIEW), bindings), 403)
            assertEquals("Missing permission: $VIEW.", viewRefused.text("detail"))

            val checker = support.platformToken(outsider, APPROVE, VIEW)
            val unknown = uuidV7()
            val approveRefused = parse(post(checker, "$bindings/$unknown/approve"), 403)
            assertEquals("Missing permission: $APPROVE.", approveRefused.text("detail"))
            val rejectRefused =
                parse(post(checker, "$bindings/$unknown/reject", reasonBody(REASON)), 403)
            assertEquals("Missing permission: $APPROVE.", rejectRefused.text("detail"))
            val detailRefused = parse(get(checker, "$bindings/$unknown"), 403)
            assertEquals("Missing permission: $VIEW.", detailRefused.text("detail"))
        }

        @Test
        fun `a replayed request with the same Idempotency-Key creates one pending binding`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("replay-requester")
            val bindings = bindingsOf(tenant)
            val body = requestBody(support.freshPack(MARKET).code)
            val key = uuidV7()

            val firstCall = post(platform(requester), bindings, body, key)
            val first = parse(firstCall, 201)
            val replayCall = post(platform(requester), bindings, body, key)
            val replay = parse(replayCall, 201)

            assertEquals(first.text("id"), replay.text("id"))
            assertEquals(location(firstCall), location(replayCall))
            assertEquals(1L, pendingCount(tenant))
        }

        @Test
        fun `a replayed approval with the same key answers the first and writes once`() {
            val tenant = operatingTenant(MAR1_2063)
            val requester = support.seedPlatformPerson("approve-replay-requester")
            val checker = support.seedPlatformPerson("approve-replay-checker")
            val bindings = bindingsOf(tenant)
            val body = requestBody(support.freshPack(MARKET).code)
            val bindingId = parse(post(platform(requester), bindings, body), 201).text("id")
            val approvePath = "$bindings/$bindingId/approve"
            val key = uuidV7()

            val first = parse(post(platform(checker), approvePath, null, key), 200)
            val replay = parse(post(platform(checker), approvePath, null, key), 200)

            assertEquals(first, replay)
            assertEquals(1, outcomesOf(tenant, APPROVE_ACTION).size)
        }

        /** A platform token of [userId] holding the three authorities the routes check. */
        private fun platform(userId: UUID): AppPrincipalAuthenticationToken =
            support.platformToken(userId, REQUEST, APPROVE, VIEW)

        /** A fresh `ACTIVE` tenant of [market] whose business date is [date]. */
        private fun operatingTenant(
            date: LocalDate,
            market: String = MARKET,
        ): UUID {
            val tenant = bindingRows.insertOrganisation(market = market, status = "ACTIVE")
            bindingRows.insertBusinessDate(tenant, date)
            return tenant
        }

        /** The bindings collection path of [tenantId] under the platform prefix. */
        private fun bindingsOf(tenantId: UUID): String =
            ApiPaths.platformTenantRegulatoryBindings(tenantId)

        /** A request body for [packCode], dated [effectiveFrom] when one is given. */
        private fun requestBody(
            packCode: String,
            effectiveFrom: LocalDate? = null,
        ): String {
            val from = effectiveFrom?.let { ""","effective_from":"${it.format(DATE_FORMAT)}"""" }
            return """{"regulatory_pack_code":"$packCode"${from.orEmpty()}}"""
        }

        private fun reasonBody(reason: String): String = """{"reason":"$reason"}"""

        private fun codec() = apiJsonCodec.mapper

        /** The outcome of every audit row of [action] written for [tenantId]. */
        private fun outcomesOf(
            tenantId: UUID,
            action: String,
        ): List<String> =
            ownerDsl
                .fetch(
                    "SELECT outcome FROM public.audit_event " +
                        "WHERE organisation_id = ? AND action = ?",
                    tenantId,
                    action,
                ).map { it.get("outcome", String::class.java) }

        /** The number of pending bindings the owner has written for [tenantId]. */
        private fun pendingCount(tenantId: UUID): Long =
            ownerDsl
                .fetchOne(
                    "SELECT count(*) AS n FROM public.organisation_regulatory_binding " +
                        "WHERE organisation_id = ? AND status = 'PENDING_APPROVAL'",
                    tenantId,
                )!!
                .get("n", Long::class.java)

        private fun post(
            token: AppPrincipalAuthenticationToken,
            path: String,
            body: String? = null,
            key: UUID = uuidV7(),
        ): MvcResult = send(MockMvcRequestBuilders.post(path), token, key, body)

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

        /** One GET as [token], answered without parsing. */
        private fun get(
            token: AppPrincipalAuthenticationToken,
            path: String,
        ): MvcResult =
            mockMvc
                .perform(MockMvcRequestBuilders.get(path).with(authentication(token)))
                .andReturn()

        /** One GET as [token]; its body parsed, after asserting [expected] (200 by default). */
        private fun read(
            token: AppPrincipalAuthenticationToken,
            path: String,
            expected: Int = 200,
        ): JsonNode = parse(get(token, path), expected)

        /** The JSON body of [result], after asserting its status so a failure names itself. */
        private fun parse(
            result: MvcResult,
            expected: Int,
        ): JsonNode {
            val body = result.response.contentAsString
            assertEquals(expected, result.response.status, body)
            return if (body.isBlank()) codec().createObjectNode() else codec().readTree(body)
        }

        private fun location(result: MvcResult): String? =
            result.response.getHeader(HttpHeaders.LOCATION)

        private fun itemsOf(page: JsonNode): List<JsonNode> = page.path("items").toList()

        private fun JsonNode.text(field: String): String = path(field).asString()

        private companion object {
            const val MARKET = "XV"
            const val REQUEST = RegulatoryPermissions.BINDING_REQUEST
            const val APPROVE = RegulatoryPermissions.BINDING_APPROVE
            const val VIEW = RegulatoryPermissions.PACK_VIEW
            const val IDEMPOTENCY_KEY = "Idempotency-Key"
            const val REASON = "The checker needs the pack's licence first"
            const val TOO_LONG = 501
            val ASTRAL_500: String = "\uD83D\uDE00".repeat(500)
            const val APPROVE_ACTION = "regulatory_binding.approve"
            const val REJECT_ACTION = "regulatory_binding.reject"
            const val REQUEST_ACTION = "regulatory_binding.request"
            const val ACTIVE = "ACTIVE"
            val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            val MAR1_2063: LocalDate = LocalDate.of(2063, 3, 1)
            val JAN1_2063: LocalDate = LocalDate.of(2063, 1, 1)
            val JUN1_2063: LocalDate = LocalDate.of(2063, 6, 1)
            val JAN1_2064: LocalDate = LocalDate.of(2064, 1, 1)
        }
    }
