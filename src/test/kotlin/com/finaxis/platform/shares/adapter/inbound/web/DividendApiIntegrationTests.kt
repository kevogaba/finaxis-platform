package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/dividend-declarations` (#559, ADR 0064 S6, S21): a draft from its
 * declaration to its cancellation, and the shape of what is read.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DividendApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DividendFixture(context, dsl, database)

        @Test
        fun `a dividend is declared, computed, changed and cancelled`() {
            val society = fixture.society()
            fixture.holder(society, "M-0001", YEAR_END to "1500")
            val appropriation = fixture.appropriation(society, "100")
            val officer = society.token(fixture.preparer(society))
            val body = mapOf("appropriation_id" to appropriation) + society.rates("8")

            val declared = send(officer, HttpMethod.POST, DIVIDENDS, body).expect(201)
            val path = "$DIVIDENDS/${declared.text("id")}"
            assertEquals("DRAFT", declared.text("status"))
            assertTrue(declared.required("computing").asBoolean())
            val waiting = get(officer, path).expect(200)
            assertTrue(waiting.required("computing").asBoolean())
            assertEquals(0, get(officer, "$path/allocations").expect(200).items().size)

            fixture.compute(society, UUID.fromString(declared.text("id")), 1)
            val read = get(officer, path).expect(200)
            assertEquals("120.00", read.text("total_declared"))
            assertEquals("YEAR_END_BALANCE", read.text("basis"))
            assertEquals("HOLDER_AT_YEAR_END", read.text("eligibility"))
            val rate = read.required("rates").values().single()
            assertEquals("8", rate.text("rate_percent"))
            val source = read.required("source")
            assertEquals("31-12-2092", source.text("year_end_date"))
            assertEquals("KES", source.text("currency_code"))
            assertEquals("100.00", source.text("amount"))
            assertEquals("-20.00", source.text("residue"), "more than was set aside")
            val earned = get(officer, "$path/allocations").expect(200).items().single()
            assertEquals("120.00", earned.text("gross"))
            assertEquals("1500", earned.text("basis_amount"))
            assertEquals("ORD", earned.text("share_product_code"))
            assertEquals(read, get(officer, "$DIVIDENDS?status=DRAFT").expect(200).items().single())

            send(officer, HttpMethod.PUT, "$path/rates", society.rates("5")).expect(200)
            send(officer, HttpMethod.POST, "$path/compute").expect(200)
            fixture.compute(society, UUID.fromString(declared.text("id")), 3)
            assertEquals("75.00", get(officer, path).expect(200).text("total_declared"))
            val cancelled = send(officer, HttpMethod.POST, "$path/cancel").expect(200)
            assertEquals("CANCELLED", cancelled.text("status"))
            refused(409, "shares.dividend_not_draft") {
                send(officer, HttpMethod.POST, "$path/compute")
            }
        }

        @Test
        fun `a repeated request replays the first answer`() {
            val society = fixture.society()
            fixture.holder(society, "M-0001", YEAR_END to "1500")
            val officer = society.token(fixture.preparer(society))
            val body =
                mapOf("appropriation_id" to fixture.appropriation(society)) + society.rates("8")
            val key = uuidV7()

            val first = send(officer, HttpMethod.POST, DIVIDENDS, body, key).expect(201)
            assertEquals(first, send(officer, HttpMethod.POST, DIVIDENDS, body, key).expect(201))
            refused(409, "shares.dividend_already_declared") {
                send(officer, HttpMethod.POST, DIVIDENDS, body)
            }
        }

        @Test
        fun `no appropriation, no rate or a rate of another shape is a 400`() {
            val society = fixture.society()
            val officer = society.token(fixture.preparer(society))
            val some = mapOf("appropriation_id" to uuidV7())

            listOf(
                society.rates("8"),
                some,
                some + mapOf("rates" to emptyList<Any>()),
                some + society.rates("-8"),
                some + society.rates("8.12345"),
            ).forEach { send(officer, HttpMethod.POST, DIVIDENDS, it).expect(400) }
            get(officer, "$DIVIDENDS?size=101").expect(400)
            get(officer, "$DIVIDENDS/${uuidV7()}").expect(404)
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
                        setOf(SharePermissions.DIVIDEND_VIEW, SharePermissions.DIVIDEND_PREPARE),
                ),
            )

        private companion object {
            const val DIVIDENDS = ApiPaths.DIVIDEND_DECLARATIONS
        }
    }
