package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.segregation.engine.Exchange
import com.finaxis.platform.segregation.engine.ResponseNormaliser
import com.finaxis.platform.segregation.engine.TenantDataDigest
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContext
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import java.util.UUID

/**
 * The five hand-probed auth routes (#514, decision K's `AUTH_ROUTES`, step 4), as tenant A's
 * administrator: the organisation and branch lists hold only A's data, and selecting another
 * tenant's organisation or branch is answered as an unknown id is (the differential, with the
 * probe's id replaced by a marker before comparison). The profile holds no data of B either.
 */
@SegregationTest
class AuthRouteSegregationTests(
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
) {
    private val tenants: SegregationTenants by lazy {
        SegregationSeeder(SeedingServices.of(context), database).tenants()
    }

    /** B's identifiers, marker and tenant code, lower-cased, as the foreign-data oracle holds. */
    private val foreign: Set<String> by lazy {
        val digest = TenantDataDigest(database.ownerDsl)
        val code =
            database.ownerDsl
                .select(ORGANISATION.TENANT_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(tenants.b.organisationId))
                .fetchOne(ORGANISATION.TENANT_CODE)
        (
            digest.identifiersOf(tenants.b.organisationId) + tenants.b.foreignText() +
                setOfNotNull(code)
        ).map { it.lowercase() }
            .toSet()
    }

    @Test
    fun `the organisations list holds only the caller's`() {
        val answer = get("/api/v1/auth/organisations", tenants.a)

        assertThat(answer.status).describedAs("the organisation list status").isEqualTo(200)
        // The positive control: A's own organisation is listed, so the list is not empty.
        assertThat(answer.body)
            .describedAs("A's own organisation in its list")
            .contains(tenants.a.organisationId.toString())
        assertThat(ResponseNormaliser.namesForeignData(answer.body, foreign))
            .describedAs("the organisation list names a tenant B value")
            .isFalse()
    }

    @Test
    fun `selecting one's own branch is answered 200`() {
        val context = selectOrganisation(tenants.a)

        val answer =
            post(
                "/api/v1/auth/select-branch",
                """{"branch_id":"${tenants.a.id(ResourceKind.BRANCH)}"}""",
                tenants.a,
                context,
            )

        assertThat(answer.status).describedAs("select own branch").isEqualTo(200)
    }

    @Test
    fun `selecting another tenant's organisation is refused as an unknown one is`() {
        assertSameRefusal(
            tenants.b.organisationId,
            "/api/v1/auth/select-organisation",
            body = { """{"organisation_id":"$it"}""" },
            token = tenants.a,
        )
    }

    @Test
    fun `selecting another tenant's branch is refused as an unknown one is`() {
        val context = selectOrganisation(tenants.a)

        assertSameRefusal(
            tenants.b.id(ResourceKind.BRANCH),
            "/api/v1/auth/select-branch",
            body = { """{"branch_id":"$it"}""" },
            token = tenants.a,
            header = context,
        )
    }

    @Test
    fun `the branch list and the profile hold no data of another tenant`() {
        val context = selectOrganisation(tenants.a)

        val branches = get("/api/v1/auth/branches", tenants.a, context)
        val profile = get("/api/v1/auth/me", tenants.a, context)

        assertThat(branches.status).describedAs("the branch list status").isEqualTo(200)
        assertThat(profile.status).describedAs("the profile status").isEqualTo(200)
        // The positive controls: A's own branch is listed and its profile is A's own.
        assertThat(branches.body)
            .describedAs("A's own branch in its list")
            .contains(tenants.a.id(ResourceKind.BRANCH).toString())
        assertThat(profile.body)
            .describedAs("A's own organisation in its profile")
            .contains(tenants.a.organisationId.toString())
        assertThat(ResponseNormaliser.namesForeignData(branches.body, foreign))
            .describedAs("the branch list names a tenant B value")
            .isFalse()
        assertThat(ResponseNormaliser.namesForeignData(profile.body, foreign))
            .describedAs("the profile names a tenant B value")
            .isFalse()
    }

    /**
     * Sends [path] twice as [token]'s administrator: once with [probe] and once with a fresh uuid.
     * Both answers must match once the probe value is replaced, which is the differential oracle.
     */
    private fun assertSameRefusal(
        probe: UUID,
        path: String,
        body: (String) -> String,
        token: SegregationTenant,
        header: String? = null,
    ) {
        val unknownId = uuidV7().toString()
        val probed = post(path, body(probe.toString()), token, header)
        val unknown = post(path, body(unknownId), token, header)
        assertThat(unknown.status).describedAs("$path refuses an unknown id").isBetween(400, 499)

        assertThat(ResponseNormaliser.normalise(probed, probe.toString(), apiJsonCodec.mapper))
            .describedAs("$path answers another tenant's id differently from an unknown one")
            .isEqualTo(ResponseNormaliser.normalise(unknown, unknownId, apiJsonCodec.mapper))
    }

    private fun selectOrganisation(token: SegregationTenant): String {
        val body = """{"organisation_id":"${token.organisationId}"}"""
        val answer = post("/api/v1/auth/select-organisation", body, token, null)
        assertThat(answer.status).describedAs("select own organisation").isEqualTo(200)
        return JsonPath.read<String>(answer.body, "$.context_token")
    }

    private fun get(
        path: String,
        token: SegregationTenant,
        header: String? = null,
    ): Exchange = send(MockMvcRequestBuilders.get(path), token, header)

    private fun post(
        path: String,
        body: String,
        token: SegregationTenant,
        header: String?,
    ): Exchange =
        send(
            MockMvcRequestBuilders
                .post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body),
            token,
            header,
        )

    private fun send(
        builder: MockHttpServletRequestBuilder,
        token: SegregationTenant,
        header: String?,
    ): Exchange {
        builder.with(jwt().jwt { it.subject(token.adminSubject) })
        header?.let { builder.header(ActiveOrganisationContextService.HEADER, it) }
        val result: MvcResult = mockMvc.perform(builder).andReturn()
        val response = result.response
        return Exchange(
            status = response.status,
            contentType = response.contentType,
            headers = emptyMap(),
            body = response.contentAsString,
        )
    }
}
