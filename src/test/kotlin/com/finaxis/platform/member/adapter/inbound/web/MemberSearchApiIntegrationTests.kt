package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals

/** Full-stack proof of `POST /api/v1/members/search` (#537, ADR 0062 P11). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberSearchApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @MockitoSpyBean private lateinit var cipher: TenantDataCipher

        @Test
        fun `each criterion finds the member and answers summaries only`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val zawadi = captureId(tenant.maker, Form(branch).capture())
            val baraka =
                captureId(tenant.maker, Form(branch, firstName = "Baraka").capture())
            identify(tenant.maker, zawadi, "PHONE", "0712 345 678")
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "ACTIVE")
                .set(MEMBER.MEMBER_NUMBER, "M-000042")
                .set(MEMBER.ADMITTED_ON, java.time.LocalDate.of(2026, 1, 1))
                .where(MEMBER.ID.eq(baraka))
                .execute()

            val byName = search(tenant.maker, """{"name":"  MOLLEL "}""").expect(200)
            assertEquals(listOf(baraka, zawadi), ids(byName))
            val named = dsl.selectFrom(BRANCH).where(BRANCH.ID.eq(branch)).fetchSingle()
            byName.required("items").values().forEach {
                assertEquals(named.branchCode, it.text("home_branch_code"))
                assertEquals(named.branchName, it.text("home_branch_name"))
            }
            assertEquals(
                setOf(
                    "id",
                    "member_type",
                    "status",
                    "home_branch_id",
                    "home_branch_code",
                    "home_branch_name",
                    "display_name",
                    "row_version",
                    "submitted_at",
                    "created_at",
                    "erased_at",
                ),
                byName
                    .required("items")
                    .first { it.text("id") == zawadi.toString() }
                    .fields() - "member_number",
            )
            val second = search(tenant.maker, """{"name":"mollel","page":1,"size":1}""")
            assertEquals(listOf(zawadi), ids(second.expect(200)))
            assertEquals(
                listOf(baraka),
                ids(search(tenant.maker, """{"member_number":" M-000042 "}""").expect(200)),
            )
            listOf("0712345678", "+255 712 345 678").forEach {
                assertEquals(
                    listOf(zawadi),
                    ids(search(tenant.maker, identifier("PHONE", it)).expect(200)),
                )
            }
            assertEquals(
                emptyList(),
                ids(search(tenant.maker, identifier("NATIONAL_ID", "0712345678")).expect(200)),
            )
        }

        @Test
        fun `a search decrypts no member value, whatever it looks for`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            identify(tenant.maker, id, "PASSPORT", "AB123456")
            // The record's read opens the date of birth, so the spy does see a decryption.
            mockMvc
                .get("${ApiPaths.MEMBERS}/$id") { with(authentication(tenant.maker)) }
                .expect(200)
            verify(cipher, atLeastOnce()).decrypt(any(), any(), any())
            clearInvocations(cipher)

            search(tenant.maker, """{"name":"Mollel"}""").expect(200)
            search(tenant.maker, """{"member_number":"M-1"}""").expect(200)
            verify(cipher, never()).decrypt(any(), any(), any())

            // A search by identifier opens the tenant's blind index key, and no member's value.
            search(tenant.maker, identifier("PASSPORT", "AB123456")).expect(200)
            verify(cipher, never())
                .decrypt(any(), argThat { !startsWith("tenant_blind_index_key.") }, any())
        }

        @Test
        fun `a search is narrowed by member type`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            fun found(type: String) =
                ids(search(tenant.maker, """{"name":"mollel","member_type":"$type"}""").expect(200))

            assertEquals(listOf(id), found("INDIVIDUAL"))
            assertEquals(emptyList(), found("GROUP"))
            search(tenant.maker, """{"member_type":"INDIVIDUAL"}""").expect(400)
        }

        @Test
        fun `LIKE wildcards in a name are literal text`() {
            val tenant = tenant()
            captureId(tenant.maker, Form(branch(tenant.id)).capture())

            listOf("%%%", "___", "Zaw%", "Za_adi").forEach {
                assertEquals(
                    emptyList(),
                    ids(search(tenant.maker, """{"name":"$it"}""").expect(200)),
                    it,
                )
            }
        }

        @Test
        fun `a search needs exactly one usable criterion, refused without its value`() {
            val tenant = tenant()

            listOf(
                "{}",
                """{"name":"Mollel","member_number":"M-1"}""",
                """{"name":"  zq  "}""",
                """{"name":"Mollel","size":101}""",
            ).forEach { search(tenant.maker, it).expect(400) }
            val refused = search(tenant.maker, identifier("PHONE", "12AB34")).expect(422)
            assertEquals("member.identifier_invalid", refused.text("code"))
            assertEquals(false, "12AB34" in refused.toString())
        }

        @Test
        fun `a search keeps to the caller's branches and tenant, and keeps no replay record`() {
            val tenant = tenant()
            val near = branch(tenant.id)
            val far = branch(tenant.id)
            val visible = captureId(tenant.maker, Form(near).capture())
            val hidden = captureId(tenant.maker, Form(far).capture())
            identify(tenant.maker, hidden, "PASSPORT", "AB123456")
            val scoped = seedUser("member-scoped")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                near,
                scoped,
                MemberPermissions.VIEW,
            )
            val viewer = token(tenant.id, scoped)
            val records = idempotencyRecords(tenant.id)

            assertEquals(
                listOf(visible),
                ids(search(viewer, """{"name":"Mollel"}""").expect(200)),
            )
            val passport = identifier("PASSPORT", "ab-123456")
            assertEquals(emptyList(), ids(search(viewer, passport).expect(200)))
            assertEquals(listOf(hidden), ids(search(tenant.maker, passport).expect(200)))

            // A tenant with no index key matches nothing; another tenant's value is not found.
            val stranger = tenant()
            assertEquals(emptyList(), ids(search(stranger.maker, passport).expect(200)))
            assertEquals(
                emptyList(),
                ids(search(stranger.maker, """{"name":"Mollel"}""").expect(200)),
            )
            val nobody = token(tenant.id, seedUser("member-nobody"))
            search(nobody, """{"name":"Mollel"}""").expect(403)
            assertEquals(records, idempotencyRecords(tenant.id))
        }

        @Test
        fun `only an identifier search is audited, with its type and hit count`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            identify(tenant.maker, id, "PASSPORT", "AB123456")

            search(tenant.maker, """{"name":"Mollel"}""").expect(200)
            search(tenant.maker, """{"member_number":"M-1"}""").expect(200)
            assertEquals(emptyList(), searchRows(tenant.id))

            search(tenant.maker, identifier("PASSPORT", "ab-123456")).expect(200)
            search(tenant.maker, identifier("NATIONAL_ID", "99998888")).expect(200)

            val rows = searchRows(tenant.id)
            assertEquals(
                listOf("PASSPORT" to 1, "NATIONAL_ID" to 0),
                rows.map {
                    val facts = apiJsonCodec.mapper.readTree(it.metadataJsonb!!.data())
                    facts.text("identifierType") to facts.required("hitCount").asInt()
                },
            )
            rows.forEach {
                assertEquals(null, it.entityId)
                assertEquals(false, "123456" in it.toString() || "99998888" in it.toString())
            }
        }

        private fun searchRows(organisation: UUID) =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
                .and(AUDIT_EVENT.ACTION.eq("member.identifier_search"))
                .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
                .fetch()

        private fun idempotencyRecords(organisation: UUID): Int =
            dsl.fetchCount(
                API_IDEMPOTENCY_RECORD,
                API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(organisation),
            )

        private fun identifier(
            type: String,
            value: String,
        ): String = """{"identifier":{"identifier_type":"$type","value":"$value"}}"""

        private fun identify(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            type: String,
            value: String,
        ) {
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/identifiers") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":0,"identifiers":
                            [{"identifier_type":"$type","value":"$value"}]}"""
                    with(authentication(token))
                }.andExpect { status { isOk() } }
        }

        private fun search(
            token: AppPrincipalAuthenticationToken,
            content: String,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.MEMBERS}/search") {
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun ids(page: JsonNode): List<UUID> =
            page.required("items").values().map { UUID.fromString(it.text("id")) }
    }
