package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.MemberRelatedPartyCompleteness
import com.finaxis.platform.member.application.MemberStore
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
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/members/{member_id}/related-parties` (#539): next of kin, nominees
 * and beneficiaries are replaced by the draft's author only, encrypted, masked for everyone else,
 * and held by no permanent or replayable record.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList")
class MemberRelatedPartyApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val completeness: MemberRelatedPartyCompleteness,
        private val members: MemberStore,
        private val transactions: TransactionTemplate,
        private val database: IsolatedPostgresDatabase,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `related parties are encrypted, read back and kept when unchanged`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            val body = parties(0, KIN, nominee("60.5"), minor("39.50"))
            val key = uuidV7()
            val written = replace(tenant.maker, id, body, key).expect(200)
            assertEquals(setOf("id", "status", "row_version"), written.fields())
            assertEquals("1", written.text("row_version"))
            assertEquals("1", replace(tenant.maker, id, body, key).expect(200).text("row_version"))

            val read = read(tenant.maker, id).expect(200)
            assertEquals("false", read.text("masked"))
            val byName = read.byName()
            assertEquals(setOf("Neema Kin", "Amani Nominee", "Baraka Child"), byName.keys)
            val adult = byName.getValue("Amani Nominee")
            assertEquals("60.50", adult.text("allocation_percent"))
            assertEquals("19900131AB", adult.text("identification_number"))
            assertEquals(
                "12345/2015",
                byName.getValue("Baraka Child").text("identification_number"),
            )
            val rows = rows(id)
            assertEquals(3, rows.size)
            rows.forEach {
                assertTrue(it.contactEnc!!.startsWith(TenantCiphertext.PREFIX))
                assertFalse("712000" in it.toString() || "19900131" in it.toString())
            }

            // One share moves and the child goes; the next of kin keeps its row.
            replace(tenant.maker, id, parties(1, KIN, nominee("100"))).expect(200)
            val after = rows(id)
            assertEquals(4, after.size)
            assertEquals(2, after.count { it.endedAt == null })
            assertEquals(
                rows.single { it.relationKind == "NEXT_OF_KIN" }.id,
                after.single { it.relationKind == "NEXT_OF_KIN" }.id,
            )
        }

        @Test
        fun `related parties stay out of the idempotency store, audit log and change log`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(tenant.maker, id, parties(0, KIN, minor("100"))).expect(200)
            replace(tenant.maker, id, parties(1, nominee("100"))).expect(200)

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
                    .and(AUDIT_EVENT.ACTION.eq("member.related_parties_replace"))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq("member_related_party"))
                    .fetch()
                    .formatJSON()
            assertTrue("relatedPartyCount" in audit)
            assertTrue("MEMBER_RELATED_PARTY" in changes)
            // Every phone here holds 712000. Four digits alone turn up in ids and timestamps.
            listOf("Neema Kin", "Baraka", "Amani", "712000", "19900131", "12345/2015", "Juma")
                .forEach {
                    assertFalse(it in records, "idempotency store holds $it")
                    assertFalse(it in audit, "audit log holds $it")
                    assertFalse(it in changes, "change log holds $it")
                }
        }

        @Test
        fun `a set that breaks a rule is refused without naming a person`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            fun refused(vararg items: String): String =
                replace(tenant.maker, id, parties(0, *items)).expect(422).let {
                    assertFalse("Amani" in it.toString() || "Baraka" in it.toString())
                    it.text("code")
                }

            fun entryOf(vararg items: String) =
                replace(tenant.maker, id, parties(0, *items))
                    .expect(422)
                    .get("violations")
                    ?.get(0)
                    ?.text("field")

            assertEquals("related_parties[1]", entryOf(nominee("50"), nominee("0")))
            assertEquals("related_parties[1]", entryOf(nominee("50"), minor("10", guardian = "")))
            // The total is about the set, not one entry.
            assertNull(entryOf(nominee("50"), nominee("50.01")))
            assertEquals("member.allocation_exceeded", refused(nominee("50"), nominee("50.01")))
            assertEquals("member.allocation_exceeded", refused(nominee("100.00"), minor("0.01")))
            assertEquals("member.allocation_invalid", refused(nominee("100.01")))
            assertEquals("member.allocation_invalid", refused(nominee("0")))
            assertEquals("member.allocation_invalid", refused(nominee("33.333")))
            assertEquals(
                "member.guardian_required",
                refused(minor("100", guardian = "")),
            )
            assertEquals(
                "member.nominee_incomplete",
                refused("""{"relation_kind":"NOMINEE","full_name":"Amani","relationship":"Son"}"""),
            )
            assertEquals(
                "member.identification_incomplete",
                refused(party("Amani", """"identification_number":"AB1234"""")),
            )
            assertEquals(
                "member.identification_invalid",
                refused(
                    party(
                        "Amani",
                        """"identification_type":"PASSPORT","identification_number":"!"""",
                    ),
                ),
            )
            assertEquals(
                "member.stale",
                replace(tenant.maker, id, parties(5)).expect(409).text("code"),
            )
            assertTrue(rows(id).isEmpty())
        }

        @Test
        fun `submission asks for a next of kin and shares of exactly one hundred`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            assertEquals("member.next_of_kin_required", incomplete(tenant, id))
            replace(tenant.maker, id, parties(0, KIN, nominee("99.99"))).expect(200)
            assertEquals("member.allocation_incomplete", incomplete(tenant, id))
            replace(tenant.maker, id, parties(1, KIN, nominee("99.99"), minor("0.01")))
                .expect(200)
            require(tenant, id)
            replace(tenant.maker, id, parties(2, KIN)).expect(200)
            require(tenant, id)
        }

        @Test
        fun `contacts and numbers are whole for the draft's author and masked for others`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(tenant.maker, id, parties(0, minor("100"))).expect(200)
            val viewer = seedUser("member-viewer")
            fixture.grantTenantPermissionsWithViews(tenant.id, viewer, MemberPermissions.VIEW)

            fun values(token: AppPrincipalAuthenticationToken): List<String> {
                val read = read(token, id).expect(200)
                val party = read.required("related_parties").single()
                return listOf(
                    read.text("masked"),
                    party.text("contact"),
                    party.text("guardian_contact"),
                    party.text("identification_number"),
                )
            }

            val whole = listOf("false", "+255712000333", "+255712000444", "12345/2015")
            val masked = listOf("true", "*********0333", "*********0444", "******2015")
            assertEquals(whole, values(tenant.maker))
            assertEquals(masked, values(token(tenant.id, viewer)))
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUBMITTED")
                .set(MEMBER.SUBMITTED_BY, viewer)
                .set(MEMBER.SUBMITTED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(id))
                .execute()
            assertEquals(masked, values(tenant.maker))
            assertEquals(
                "member.not_draft",
                replace(tenant.maker, id, parties(1)).expect(409).text("code"),
            )
        }

        @Test
        fun `only the author replaces, within their branches, and another tenant sees nothing`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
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
                replace(token(tenant.id, other), id, parties(0)).expect(403).text("code"),
            )
            replace(token(tenant.id, scoped), id, parties(0)).expect(403)
            read(token(tenant.id, scoped), id).expect(403)
            read(token(tenant.id, scoped), uuidV7()).expect(403)
            read(tenant.maker, uuidV7()).expect(404)
            val stranger = tenant()
            read(stranger.maker, id).expect(404)
            replace(stranger.maker, id, parties(0)).expect(404)
        }

        @Test
        fun `text of spaces only is refused in a name and counts as absent elsewhere`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            fun refused(
                item: String,
                status: Int,
            ) = replace(tenant.maker, id, parties(0, item)).expect(status).text("code")

            listOf(NBSP, "\u2007\u202F", "  $NBSP ").forEach { blank ->
                assertEquals(
                    "validation_failed",
                    refused(KIN.replace("Neema Kin", blank), 400),
                )
                assertEquals("validation_failed", refused(KIN.replace("Sister", blank), 400))
                assertEquals(
                    "member.nominee_incomplete",
                    refused(nominee("100").replace("0712000111", blank), 422),
                )
                assertEquals(
                    "member.guardian_incomplete",
                    refused(minor("100").replace("0712000444", blank), 422),
                )
                assertEquals(
                    "member.guardian_incomplete",
                    refused(minor("100").replace("Juma", blank), 422),
                )
            }
            assertEquals(
                "member.related_party_contact_invalid",
                refused(KIN.replace("0712000222", "0712000"), 422),
            )
            assertTrue(rows(id).isEmpty())

            replace(tenant.maker, id, parties(0, KIN.replace("0712000222", NBSP))).expect(200)
            assertNull(rows(id).single().contactEnc)
        }

        @Test
        fun `a refused replacement by another person is audited as denied`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val other = seedUser("member-other")
            fixture.grantTenantPermissionsWithViews(tenant.id, other, MemberPermissions.CAPTURE)

            replace(token(tenant.id, other), id, parties(0, KIN)).expect(403)

            val row =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.related_parties_replace"))
                    .fetchSingle()
            assertEquals("DENIED", row.outcome)
            assertEquals(other, row.actorUserId)
            assertTrue("member.not_author" in row.metadataJsonb.toString())
        }

        @Test
        fun `a nominee without a guardian needs a business date to be judged`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            database.ownerDsl
                .deleteFrom(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()

            assertEquals(
                "member.business_date_missing",
                replace(tenant.maker, id, parties(0, nominee("100"))).expect(409).text("code"),
            )
        }

        @Test
        fun `at most twenty parties and no null among them`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            assertEquals(
                "validation_failed",
                replace(tenant.maker, id, parties(0, *Array(21) { KIN }))
                    .expect(400)
                    .text("code"),
            )
            assertEquals(
                "invalid_json",
                replace(tenant.maker, id, parties(0, "null")).expect(400).text("code"),
            )
            replace(tenant.maker, id, parties(0, *Array(20) { KIN })).expect(200)
            assertEquals(20, rows(id).size)
        }

        private fun member(
            tenant: Tenant,
            id: UUID,
        ) = TenantDataScope.within(tenant.id) { checkNotNull(members.find(tenant.id, id, null)) }

        private fun require(
            tenant: Tenant,
            id: UUID,
        ) = assertEquals(emptyList(), problems(tenant, id))

        private fun incomplete(
            tenant: Tenant,
            id: UUID,
        ): String = problems(tenant, id).first().requirement.code

        private fun problems(
            tenant: Tenant,
            id: UUID,
        ) = transactions.execute { completeness.problems(member(tenant, id)) }

        private fun party(
            name: String,
            extra: String,
        ) = """{"relation_kind":"NEXT_OF_KIN","full_name":"$name","relationship":"Sister",$extra}"""

        private fun nominee(percent: String) =
            """{"relation_kind":"NOMINEE","full_name":"Amani Nominee","relationship":"Spouse",
                "contact":"0712000111","allocation_percent":"$percent",
                "date_of_birth":"31-01-1990","identification_type":"NATIONAL_ID",
                "identification_number":"1990-0131 ab"}"""

        private fun minor(
            percent: String,
            guardian: String = """"guardian_name":"Juma","guardian_contact":"0712000444",""",
        ): String {
            val born = LocalDate.now().minusYears(5).format(DATE)
            return """{"relation_kind":"NOMINEE","full_name":"Baraka Child","relationship":"Son",
                "contact":"0712000333","allocation_percent":"$percent","date_of_birth":"$born",
                $guardian"identification_type":"BIRTH_CERTIFICATE",
                "identification_number":"12345/2015"}"""
        }

        private fun parties(
            rowVersion: Long,
            vararg items: String,
        ) = """{"row_version":$rowVersion,"related_parties":[${items.joinToString(",")}]}"""

        private fun replace(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
            content: String,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.MEMBERS}/$id/related-parties") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun read(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}/$id/related-parties") { with(authentication(token)) }

        private fun JsonNode.byName() =
            required("related_parties").associateBy { it.text("full_name") }

        private fun rows(member: UUID) =
            dsl
                .selectFrom(MEMBER_RELATED_PARTY)
                .where(MEMBER_RELATED_PARTY.MEMBER_ID.eq(member))
                .fetch()

        private companion object {
            const val NBSP = "\u00A0"
            val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            const val KIN =
                """{"relation_kind":"NEXT_OF_KIN","full_name":"Neema Kin",
                    "relationship":"Sister","contact":"0712000222"}"""
        }
    }
