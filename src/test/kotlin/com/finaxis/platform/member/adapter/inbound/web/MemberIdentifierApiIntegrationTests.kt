package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.MemberIdentifierLiveness
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.put
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/members/{member_id}/identifiers` (#537, ADR 0062 D4, P4):
 * identifiers are normalised and encrypted, replaced by the draft's author only, unique while live,
 * and held by no permanent or replayable record.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberIdentifierApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val liveness: MemberIdentifierLiveness,
        private val transactions: TransactionTemplate,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `identifiers are normalised, encrypted, readable and kept when unchanged`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            val body =
                identifiers(
                    0,
                    "NATIONAL_ID" to "1990-0131 ab",
                    "PHONE" to "0712 345 678",
                    "EMAIL" to " Zawadi@Example.test ",
                )
            val key = uuidV7()
            val written = replace(tenant.maker, id, body, key).expect(200)
            assertEquals(setOf("id", "status", "row_version"), written.fields())
            assertEquals("1", written.text("row_version"))
            assertEquals("1", replace(tenant.maker, id, body, key).expect(200).text("row_version"))

            val read = readIdentifiers(tenant.maker, id).expect(200)
            assertEquals("1", read.text("row_version"))
            assertEquals(
                mapOf(
                    "EMAIL" to "zawadi@example.test",
                    "NATIONAL_ID" to "19900131AB",
                    "PHONE" to "+255712345678",
                ),
                read.required("identifiers").associate {
                    it.text("identifier_type") to it.text("value")
                },
            )
            val rows = identifierRows(id)
            assertEquals(3, rows.size)
            rows.forEach {
                assertTrue(it.valueEnc!!.startsWith(TenantCiphertext.PREFIX))
                assertEquals(32, it.blindIndex!!.size)
                assertFalse(it.isLive!!)
            }

            // The phone changes and the email goes; the national ID keeps its row.
            replace(
                tenant.maker,
                id,
                identifiers(1, "NATIONAL_ID" to "19900131AB", "PHONE" to "+255712000111"),
            ).expect(200)
            val after = identifierRows(id)
            assertEquals(4, after.size)
            assertEquals(
                listOf("NATIONAL_ID", "PHONE"),
                after.filter { it.supersededAt == null }.map { it.identifierType!! }.sorted(),
            )
        }

        @Test
        fun `identifier values stay out of the idempotency store, audit log and change log`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(tenant.maker, id, identifiers(0, "NATIONAL_ID" to "19900131AB")).expect(200)
            replace(
                tenant.maker,
                id,
                identifiers(1, "PHONE" to "+255712000111", "EMAIL" to "zawadi@example.test"),
            ).expect(200)

            val records =
                dsl
                    .selectFrom(API_IDEMPOTENCY_RECORD)
                    .where(API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(tenant.id))
                    .fetch()
                    .toString()
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.identifiers_replace"))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq("member_identifier"))
                    .fetch()
                    .formatJSON()
            assertTrue("identifierCount" in audit)
            assertTrue("MEMBER_IDENTIFIER" in changes)
            listOf("19900131AB", "712000111", "zawadi@").forEach {
                assertFalse(it in records, "idempotency store holds $it")
                assertFalse(it in audit, "audit log holds $it")
                assertFalse(it in changes, "change log holds $it")
            }
        }

        @Test
        fun `identifiers that break a rule or have no shape are refused without their value`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            fun refused(body: String): String =
                replace(tenant.maker, id, body).expect(422).let {
                    assertFalse("12AB34" in it.toString())
                    it.text("code")
                }

            assertEquals(
                "member.identifier_invalid",
                refused(identifiers(0, "PHONE" to "12AB34")),
            )
            assertEquals(
                "member.identifier_type_not_allowed",
                refused(identifiers(0, "REGISTRATION_NUMBER" to "12AB34")),
            )
            assertEquals(
                "member.identifier_type_repeated",
                refused(identifiers(0, "TAX_ID" to "12AB34", "TAX_ID" to "12AB35")),
            )
            assertEquals(
                "member.identifier_expiry_not_allowed",
                refused(
                    """{"row_version":0,"identifiers":[{"identifier_type":"TAX_ID",
                        "value":"12AB34","expires_on":"01-01-2030"}]}""",
                ),
            )
            listOf(
                identifiers(0, "TAX_ID" to "12AB34", "PHONE" to "12AB34"),
                identifiers(0, "TAX_ID" to "12AB34", "REGISTRATION_NUMBER" to "12AB34"),
                identifiers(0, "TAX_ID" to "12AB34", "TAX_ID" to "12AB35"),
            ).forEach { body ->
                val violation = replace(tenant.maker, id, body).expect(422).required("violations")
                assertEquals("identifiers[1]", violation.get(0).text("field"))
            }
            assertEquals(
                "member.stale",
                replace(tenant.maker, id, identifiers(5)).expect(409).text("code"),
            )
            assertTrue(identifierRows(id).isEmpty())
        }

        @Test
        fun `values are whole for the draft's author and masked for everyone else`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(
                tenant.maker,
                id,
                identifiers(
                    0,
                    "NATIONAL_ID" to "19900131AB",
                    "PASSPORT" to "AB1234",
                    "EMAIL" to "zawadi@example.test",
                ),
            ).expect(200)
            val whole =
                mapOf(
                    "EMAIL" to "zawadi@example.test",
                    "NATIONAL_ID" to "19900131AB",
                    "PASSPORT" to "AB1234",
                )
            val masked =
                mapOf(
                    "EMAIL" to "z***@example.test",
                    "NATIONAL_ID" to "******31AB",
                    "PASSPORT" to "***234",
                )
            val viewer = seedUser("member-viewer")
            fixture.grantTenantPermissionsWithViews(tenant.id, viewer, MemberPermissions.VIEW)

            fun values(token: AppPrincipalAuthenticationToken): Pair<String, Map<String, String>> {
                val read = readIdentifiers(token, id).expect(200)
                return read.text("masked") to
                    read.required("identifiers").associate {
                        it.text("identifier_type") to it.text("value")
                    }
            }

            assertEquals("false" to whole, values(tenant.maker))
            assertEquals("true" to masked, values(token(tenant.id, viewer)))

            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUBMITTED")
                .set(MEMBER.SUBMITTED_BY, viewer)
                .set(MEMBER.SUBMITTED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(id))
                .execute()
            assertEquals("true" to masked, values(tenant.maker))
        }

        @Test
        fun `a null in the list is a malformed body`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())

            assertEquals(
                "invalid_json",
                replace(tenant.maker, id, """{"row_version":0,"identifiers":[null]}""")
                    .expect(400)
                    .text("code"),
            )
            val withNull =
                """{"member_type":"INDIVIDUAL","home_branch_id":"$branch",
                    "person":{"first_name":"A","last_name":"B"},"addresses":[null]}"""
            assertEquals(
                "invalid_json",
                capture(tenant.maker, withNull).expect(400).text("code"),
            )
        }

        @Test
        fun `only the author replaces, within their branches, and another tenant sees nothing`() {
            val tenant = tenant()
            val own = branch(tenant.id)
            val id = captureId(tenant.maker, Form(own).capture())
            val other = seedUser("member-other")
            fixture.grantTenantPermissionsWithViews(tenant.id, other, MemberPermissions.CAPTURE)
            val scoped = seedUser("member-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                branch(tenant.id),
                scoped,
                MemberPermissions.CAPTURE,
            )

            assertEquals(
                "member.not_author",
                replace(token(tenant.id, other), id, identifiers(0)).expect(403).text("code"),
            )
            replace(token(tenant.id, scoped), id, identifiers(0)).expect(403)
            readIdentifiers(token(tenant.id, scoped), id).expect(403)
            readIdentifiers(token(tenant.id, scoped), uuidV7()).expect(403)
            readIdentifiers(tenant.maker, uuidV7()).expect(404)
            val stranger = tenant()
            readIdentifiers(stranger.maker, id).expect(404)
            replace(stranger.maker, id, identifiers(0)).expect(404)
        }

        @Test
        fun `a live identifier is unique per type and released again, email excepted`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val first = captureId(tenant.maker, Form(branch).capture())
            val second = captureId(tenant.maker, Form(branch).capture())
            val third = captureId(tenant.maker, Form(branch).capture())
            val both = arrayOf("PASSPORT" to "AB123456", "EMAIL" to "shared@example.test")
            replace(tenant.maker, first, identifiers(0, *both)).expect(200)
            replace(tenant.maker, second, identifiers(0, *both)).expect(200)
            live(tenant, first, true)

            // Saving a draft compares nothing with other members (ADR 0062 W2).
            replace(tenant.maker, third, identifiers(0, *both)).expect(200)

            val conflict = assertFailsWith<ConflictException> { live(tenant, second, true) }
            assertEquals("member.identifier_duplicate", conflict.code)
            live(tenant, first, false)
            live(tenant, second, true)
            assertFailsWith<IllegalTransactionStateException> {
                liveness.markLive(tenant.id, first, SystemActor.ID)
            }
        }

        private fun live(
            tenant: Tenant,
            member: UUID,
            live: Boolean,
        ) {
            transactions.executeWithoutResult {
                if (live) {
                    liveness.markLive(tenant.id, member, SystemActor.ID)
                } else {
                    liveness.clearLive(tenant.id, member, SystemActor.ID)
                }
            }
        }

        private fun identifiers(
            rowVersion: Long,
            vararg values: Pair<String, String>,
        ): String {
            val items =
                values.joinToString(",") { (type, value) ->
                    """{"identifier_type":"$type","value":"$value"}"""
                }
            return """{"row_version":$rowVersion,"identifiers":[$items]}"""
        }

        private fun replace(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
            content: String,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.MEMBERS}/$id/identifiers") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun readIdentifiers(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}/$id/identifiers") { with(authentication(token)) }

        private fun identifierRows(member: UUID) =
            dsl
                .selectFrom(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .fetch()
    }
