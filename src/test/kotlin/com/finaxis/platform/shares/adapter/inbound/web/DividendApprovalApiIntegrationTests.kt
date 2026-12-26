package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of what decides a dividend under `/api/v1/dividend-declarations` (#562, ADR
 * 0064 S6, S19): the evidence in the document store, each act, and what is read after it.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DividendApprovalApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DividendFixture(context, dsl, database)
        private val keys = context.getBean(TenantDataKeyService::class.java)

        @Test
        fun `a dividend is evidenced, submitted, returned, approved, posted and reversed`() {
            val society = fixture.society(flags = TAXED)
            // The file is sealed under the tenant's own key, which its approval creates.
            keys.createInitialKey(society.id, SystemActor.ID)
            fixture.holder(society, "M-0001", YEAR_END to "1500")
            val maker = society.token(fixture.preparer(society))
            val checker = society.token(fixture.checker(society))
            val path = society.draft(maker)
            val drafted = get(maker, path).expect(200)
            assertFalse(drafted.required("capital_evidence_attached").asBoolean())
            assertEquals(404, get(maker, "$path/capital-evidence").andReturn().response.status)

            upload(maker, path, PDF).expect(200)
            val file = get(checker, "$path/capital-evidence").andReturn().response
            assertEquals(200, file.status)
            assertContentEquals(PDF, file.contentAsByteArray)
            assertEquals("no-store", file.getHeader(HttpHeaders.CACHE_CONTROL))
            assertEquals("nosniff", file.getHeader("X-Content-Type-Options"))
            assertEquals("attachment", file.getHeader(HttpHeaders.CONTENT_DISPOSITION))

            refused(422, "shares.dividend_regulator_approval_required") {
                send(maker, HttpMethod.POST, "$path/submit", emptyMap())
            }
            val reference = mapOf("regulator_approval_reference" to "SASRA/1")
            assertEquals("PENDING_APPROVAL", act(maker, "$path/submit", reference))
            assertEquals("DRAFT", act(maker, "$path/withdraw"))
            act(maker, "$path/submit", reference)
            assertEquals("DRAFT", act(checker, "$path/return", mapOf("reason" to "Look again")))
            assertEquals("Look again", decision(maker, path).text("return_reason"))
            act(maker, "$path/submit", reference)
            // The checker sees the tax and what the members receive before the approval fixes them.
            val before = get(checker, "$path/totals").expect(200)
            assertEquals(listOf("5", "6.00", "114.00"), before.texts(DIVIDED))
            assertEquals("120.00", before.required("gross").text("amount"))
            assertTrue(before.absent("net") && before.absent("still_owed"))
            assertEquals("APPROVED", act(checker, "$path/approve"))

            fixture.post(society, UUID.fromString(path.substringAfterLast('/')))
            val after = get(checker, "$path/totals").expect(200)
            assertEquals(before.texts(DIVIDED), after.texts(DIVIDED))
            assertEquals(listOf("0.00", "114.00"), after.texts(listOf("arrears_to_shares", "net")))
            assertEquals("114.00", after.required("still_owed").text("amount"))
            assertEquals(0, after.required("paid_out").size())
            val decided = decision(maker, path)
            assertEquals("5", decided.text("withholding_tax_percent"))
            assertEquals("SASRA/1", decided.text("regulator_approval_reference"))
            assertFalse(decided.required("self_approved").asBoolean())
            val earned = get(maker, "$path/allocations").expect(200).items().single()
            assertEquals(
                listOf("POSTED", "120.00", "6.00", "0.00", "114.00"),
                listOf("status", "gross", "withholding_tax", "arrears_to_shares", "net")
                    .map { earned.text(it) },
            )

            val reversers = society.token(fixture.checker(society))
            val reason = mapOf("reason" to "Wrong rate")
            assertEquals("REVERSED", act(reversers, "$path/reverse", reason))
            assertEquals("Wrong rate", decision(maker, path).text("reversal_reason"))
        }

        @Test
        fun `a member's route is chosen and a posted dividend is paid out`() {
            val society = fixture.society()
            val account = fixture.holder(society, "M-0001", YEAR_END to "1500")
            val poster = society.token(society.poster)
            val route = "${ApiPaths.SHARE_ACCOUNTS}/$account/dividend-payout-route"
            val checker = society.token(fixture.checker(society))
            val maker = society.token(fixture.preparer(society))
            val path = society.draft(maker)

            send(poster, HttpMethod.PUT, route, mapOf("route" to "CHEQUE")).expect(400)
            val chosen = send(poster, HttpMethod.PUT, route, mapOf("route" to "PAYABLE"))
            assertEquals("PAYABLE", chosen.expect(200).text("route"))
            refused(409, "shares.dividend_not_posted") {
                send(checker, HttpMethod.POST, "$path/pay-out")
            }

            val declaration = UUID.fromString(path.substringAfterLast('/'))
            fixture.attachEvidence(society, declaration)
            act(maker, "$path/submit", emptyMap())
            act(checker, "$path/approve")
            fixture.post(society, declaration)
            assertEquals("POSTED", act(checker, "$path/pay-out"))
            fixture.payOut(society, declaration, checker.principal.userId)
            val kept = get(checker, "$path/allocations?payout_route=PAYABLE").expect(200).items()
            assertEquals(account.toString(), kept.single().text("share_account_id"))
            assertTrue(kept.single().path("payout_route").let { it.isNull || it.isMissingNode })
        }

        @Test
        fun `a new evidence file replaces the earlier one and a bad file is refused`() {
            val society = fixture.society(flags = TAXED)
            // The file is sealed under the tenant's own key, which its approval creates.
            keys.createInitialKey(society.id, SystemActor.ID)
            fixture.holder(society, "M-0001", YEAR_END to "1500")
            val maker = society.token(fixture.preparer(society))
            val path = society.draft(maker)

            upload(maker, path, PDF).expect(200)
            upload(maker, path, PDF + PDF).expect(200)
            refused(422, "document_store.type_not_allowed") {
                upload(maker, path, PDF, MediaType.TEXT_PLAIN)
            }

            val file = get(maker, "$path/capital-evidence").andReturn().response
            assertContentEquals(PDF + PDF, file.contentAsByteArray)
        }

        @Test
        fun `a return and a reversal need a reason`() {
            val society = fixture.society()
            val checker = society.token(fixture.checker(society))
            listOf("return", "reverse").forEach { act ->
                listOf(emptyMap(), mapOf("reason" to " "), mapOf("reason" to "x".repeat(501)))
                    .forEach {
                        send(checker, HttpMethod.POST, "$DIVIDENDS/${uuidV7()}/$act", it)
                            .expect(400)
                    }
            }
        }

        /** The path of a computed draft at 8%. */
        private fun Society.draft(maker: AppPrincipalAuthenticationToken): String {
            val body = mapOf("appropriation_id" to fixture.appropriation(this)) + rates("8")
            val id = send(maker, HttpMethod.POST, DIVIDENDS, body).expect(201).text("id")
            fixture.compute(this, UUID.fromString(id), 1)
            return "$DIVIDENDS/$id"
        }

        /** The status after an act that has to succeed. */
        private fun act(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>? = null,
        ): String = send(by, HttpMethod.POST, path, body).expect(200).text("status")

        private fun decision(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): JsonNode = get(by, path).expect(200).required("decision")

        private fun upload(
            by: AppPrincipalAuthenticationToken,
            path: String,
            file: ByteArray,
            type: MediaType = MediaType.APPLICATION_PDF,
        ): ResultActionsDsl =
            mockMvc.request(HttpMethod.POST, "$path/capital-evidence") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = type
                content = file
            }

        private fun Society.rates(percent: String) =
            mapOf(
                "rates" to listOf(mapOf("share_product_id" to product, "rate_percent" to percent)),
            )

        private fun send(
            by: AppPrincipalAuthenticationToken,
            method: HttpMethod,
            path: String,
            body: Map<String, Any?>? = null,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.request(method, path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.request(HttpMethod.GET, path) { with(authentication(by)) }

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.texts(fields: List<String>): List<String> = fields.map { text(it) }

        private fun JsonNode.absent(field: String): Boolean =
            path(field).let { it.isNull || it.isMissingNode }

        private fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun Society.token(user: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions =
                        setOf(
                            SharePermissions.DIVIDEND_VIEW,
                            SharePermissions.DIVIDEND_PREPARE,
                            SharePermissions.DIVIDEND_APPROVE,
                            SharePermissions.MOVEMENT_POST,
                        ),
                ),
            )

        private companion object {
            const val DIVIDENDS = ApiPaths.DIVIDEND_DECLARATIONS
            val DIVIDED = listOf("withholding_tax_percent", "withholding_tax", "after_tax")
            val PDF = "%PDF-1.7 capital".toByteArray()
            val TAXED = PackFlags(dividendNeedsRegulator = true, dividendTax = "5")
        }
    }
