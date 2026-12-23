package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.security.web.firewall.RequestRejectedException
import org.springframework.security.web.firewall.StrictHttpFirewall
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/members` (#532, ADR 0062): a draft is captured, amended by its
 * author only, read and listed within the caller's branches, and personal data stays out of the
 * idempotency store, the audit log and the change log. The date of birth is an envelope at rest and
 * a key rotation re-seals it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val keys: TenantDataKeyService,
        private val rekey: TenantDataRekeyService,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        /** The owner's connection, for what the application role may not do. */
        @Autowired
        private lateinit var database: IsolatedPostgresDatabase

        @Test
        fun `a draft is captured, read and amended, and no number is allocated`() {
            val tenant = tenant()
            val branch = branch(tenant.id)

            val captured = capture(tenant.maker, Form(branch).capture()).expect(201)
            assertEquals("DRAFT", captured.text("status"))
            assertEquals("0", captured.text("row_version"))
            assertEquals(setOf("id", "status", "row_version"), captured.fields())
            val id = UUID.fromString(captured.text("id"))

            val read = read(tenant.maker, id).expect(200)
            assertEquals("Zawadi Neema Mollel", read.text("display_name"))
            assertEquals("en", read.text("preferred_language"))
            assertEquals("31-01-1990", read.required("person").text("date_of_birth"))
            assertEquals("Moshi", read.required("addresses").get(0).text("locality"))
            assertTrue(read.get("member_number") == null || read.get("member_number").isNull)

            val amended =
                amend(
                    tenant.maker,
                    id,
                    Form(branch, lastName = "Kimaro", language = "sw").amendment(0),
                ).expect(200)
            assertEquals("1", amended.text("row_version"))
            val after = read(tenant.maker, id).expect(200)
            assertEquals("Zawadi Neema Kimaro", after.text("display_name"))
            assertEquals("sw", after.text("preferred_language"))

            assertEquals(
                0,
                dsl.fetchCount(
                    MEMBER_TRANSITION_LOG.where(
                        MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(tenant.id),
                    ),
                ),
            )
            assertNull(
                dsl
                    .select(MEMBER.MEMBER_NUMBER)
                    .from(MEMBER)
                    .where(MEMBER.ID.eq(id))
                    .fetchOne(MEMBER.MEMBER_NUMBER),
            )
        }

        @Test
        fun `an unchanged address keeps its row and a changed one is ended and replaced`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())

            amend(tenant.maker, id, Form(branch).amendment(0)).expect(200)
            assertEquals(1, addresses(id).size)

            amend(tenant.maker, id, Form(branch, locality = "Arusha").amendment(1)).expect(200)
            val rows = addresses(id)
            assertEquals(2, rows.size)
            assertEquals(1, rows.count { !it })
        }

        @Test
        fun `only an individual is captured, at an active branch, in a supported language`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val suspended = branch(tenant.id, "SUSPENDED")

            assertEquals(
                "member.member_type_not_supported",
                capture(tenant.maker, Form(branch).capture("GROUP")).expect(422).text("code"),
            )
            assertEquals(
                "member.home_branch_not_active",
                capture(tenant.maker, Form(suspended).capture()).expect(422).text("code"),
            )
            assertEquals(
                "member.home_branch_not_active",
                capture(tenant.maker, Form(uuidV7()).capture()).expect(422).text("code"),
            )
            assertEquals(
                "member.language_not_supported",
                capture(
                    tenant.maker,
                    Form(branch, language = "fr").capture(),
                ).expect(422).text("code"),
            )
            capture(tenant.maker, Form(branch, dateOfBirth = "31-01-2999").capture()).expect(400)
            capture(tenant.maker, Form(branch, locality = "  ").capture()).expect(400)
        }

        @Test
        fun `only the author amends a draft, and the refusal is audited DENIED`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val other = seedUser("member-other")
            fixture.grantTenantPermissionsWithViews(tenant.id, other, MemberPermissions.CAPTURE)
            val id = captureId(tenant.maker, Form(branch).capture())

            val refused = amend(token(tenant.id, other), id, Form(branch).amendment(0)).expect(403)
            assertEquals("member.not_author", refused.text("code"))
            // Exactly one DENIED row: the member's own, and no `api.access_denied` beside it.
            assertEquals(
                listOf("member.amend"),
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .fetch(AUDIT_EVENT.ACTION),
            )
        }

        @Test
        fun `a stale version and a member that left DRAFT are refused`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())

            assertEquals(
                "member.stale",
                amend(tenant.maker, id, Form(branch).amendment(7)).expect(409).text("code"),
            )
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUBMITTED")
                .set(MEMBER.SUBMITTED_BY, seedUser("member-submitter"))
                .set(MEMBER.SUBMITTED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(id))
                .execute()
            assertEquals(
                "member.not_draft",
                amend(tenant.maker, id, Form(branch).amendment(0)).expect(409).text("code"),
            )
        }

        @Test
        fun `a branch-scoped caller sees its branch only and cannot tell unknown from invisible`() {
            val tenant = tenant()
            val own = branch(tenant.id)
            val elsewhere = branch(tenant.id)
            val scoped = seedUser("member-branch")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                own,
                scoped,
                MemberPermissions.CAPTURE,
            )
            val scopedToken = token(tenant.id, scoped)
            val mine = captureId(scopedToken, Form(own).capture())
            val theirs = captureId(tenant.maker, Form(elsewhere).capture())

            val page = list(scopedToken).expect(200)
            assertEquals("1", page.required("page").text("total_items"))
            assertEquals(mine.toString(), page.required("items").get(0).text("id"))
            assertFalse(page.required("items").get(0).has("date_of_birth"))

            val hidden = list(scopedToken, "?branch_id=$elsewhere").expect(403)
            val missing = list(scopedToken, "?branch_id=${uuidV7()}").expect(403)
            assertEquals(hidden.text("detail"), missing.text("detail"))
            list(scopedToken, "?branch_id=$own").expect(200)
            list(tenant.maker, "?branch_id=${uuidV7()}").expect(200)

            val invisible = read(scopedToken, theirs).expect(403)
            val unknown = read(scopedToken, uuidV7()).expect(403)
            assertEquals(invisible.text("detail"), unknown.text("detail"))
            amend(scopedToken, theirs, Form(own).amendment(0)).expect(403)
            read(tenant.maker, uuidV7()).expect(404)
            amend(tenant.maker, uuidV7(), Form(own).amendment(0)).expect(404)
            capture(scopedToken, Form(elsewhere).capture()).expect(403)

            // Moving the home branch needs the capture at both branches.
            amend(scopedToken, mine, Form(elsewhere).amendment(0)).expect(403)
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                elsewhere,
                scoped,
                MemberPermissions.CAPTURE,
            )
            amend(scopedToken, mine, Form(elsewhere).amendment(0)).expect(200)
        }

        @Test
        fun `another tenant's member is unknown`() {
            val tenant = tenant()
            val other = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())

            read(other.maker, id).expect(404)
            amend(other.maker, id, Form(branch(other.id)).amendment(0)).expect(404)
            assertEquals("0", list(other.maker).expect(200).required("page").text("total_items"))
        }

        @Test
        fun `the list is paged and filtered by branch and status`() {
            val tenant = tenant()
            val first = branch(tenant.id)
            val second = branch(tenant.id)
            captureId(tenant.maker, Form(first, lastName = "Zuberi").capture())
            captureId(tenant.maker, Form(second, firstName = "amani").capture())

            val page = list(tenant.maker, "?size=1").expect(200)
            assertEquals("2", page.required("page").text("total_items"))
            assertEquals("amani Neema Mollel", page.required("items").get(0).text("display_name"))
            val filtered = list(tenant.maker, "?branch_id=$first&status=DRAFT").expect(200)
            assertEquals("1", filtered.required("page").text("total_items"))
            list(tenant.maker, "?status=NOPE").expect(400)
        }

        @Test
        fun `personal data stays out of the idempotency store, the audit log and the change log`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val key = uuidV7()

            val first = capture(tenant.maker, Form(branch).capture(), key).expect(201)
            val replay = capture(tenant.maker, Form(branch).capture(), key).expect(201)
            assertEquals(first.text("id"), replay.text("id"))
            val id = UUID.fromString(first.text("id"))
            amend(tenant.maker, id, Form(branch, lastName = "Kimaro").amendment(0)).expect(200)

            val stored =
                dsl
                    .selectFrom(API_IDEMPOTENCY_RECORD)
                    .where(API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(tenant.id))
                    .fetch()
                    .toString()
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.like("member.%"))
                    .fetch()
                    .formatJSON()
            val changeLog =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.MODULE.eq("member"))
                    .fetch()
            PERSONAL.forEach { secret ->
                assertFalse(secret in stored, "idempotency store holds $secret")
                assertFalse(secret in audit, "audit log holds $secret")
                assertFalse(secret in changeLog.formatJSON(), "change log holds $secret")
            }
            assertTrue("member.capture" in audit && "member.amend" in audit)
            assertTrue(
                changeLog.any { it.columnAffected == "date_of_birth_enc" && it.valueMasked!! },
            )
            assertTrue(changeLog.any { it.columnAffected == "display_name" && it.valueMasked!! })
        }

        @Test
        fun `the date of birth is an envelope at rest and a key rotation re-seals it`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val before = envelope(id)
            assertEquals(1, TenantCiphertext.keyVersionOf(before))
            assertFalse("1990-01-31" in before)

            keys.rotate(tenant.id, seedUser("member-rotator"), "rotate")
            rekey.rekey(tenant.id)

            val after = envelope(id)
            assertEquals(2, TenantCiphertext.keyVersionOf(after))
            assertEquals(0L, keys.ciphertextCounts(tenant.id)[1] ?: 0L)
            assertEquals(
                "31-01-1990",
                read(tenant.maker, id).expect(200).required("person").text("date_of_birth"),
            )
        }

        @Test
        fun `an envelope moved between two members of one tenant does not open`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val first = captureId(tenant.maker, Form(branch).capture())
            val second =
                captureId(tenant.maker, Form(branch, dateOfBirth = "01-02-1985").capture())
            val firstEnvelope = envelope(first)
            val secondEnvelope = envelope(second)
            plant(first, secondEnvelope)
            plant(second, firstEnvelope)

            listOf(first, second).forEach {
                assertEquals(
                    "data_keys.unavailable",
                    read(tenant.maker, it).expect(409).text("code"),
                )
            }
        }

        @Test
        fun `a date of birth with no data key is refused and leaves no member`() {
            val tenant = tenant()
            val content = Form(branch(tenant.id)).capture()
            val key = uuidV7()
            database.ownerDsl
                .deleteFrom(TENANT_DATA_KEY)
                .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(tenant.id))
                .execute()

            assertEquals(
                "data_keys.unavailable",
                capture(tenant.maker, content, key).expect(409).text("code"),
            )
            assertEquals(0, dsl.fetchCount(MEMBER, MEMBER.ORGANISATION_ID.eq(tenant.id)))

            keys.createInitialKey(tenant.id, SystemActor.ID)
            capture(tenant.maker, content, key).expect(201)
        }

        @Test
        fun `without a business date only the default language is accepted`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            database.ownerDsl
                .deleteFrom(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()

            assertEquals(
                "member.business_date_missing",
                capture(tenant.maker, Form(branch, language = "sw").capture())
                    .expect(409)
                    .text("code"),
            )
            capture(tenant.maker, Form(branch, language = "en").capture()).expect(201)
        }

        @Test
        fun `of two simultaneous amends at one version exactly one succeeds`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())
            val owner = database.ownerDsl

            // Hold the member row until both requests wait for it, so they truly overlap.
            val (first, second) =
                owner.transactionResult { held ->
                    held
                        .dsl()
                        .selectFrom(MEMBER)
                        .where(MEMBER.ID.eq(id))
                        .forUpdate()
                        .fetch()
                    val requests =
                        listOf("Arusha", "Dodoma").map { locality ->
                            val content = Form(branch, locality = locality).amendment(0)
                            CompletableFuture.supplyAsync {
                                amend(tenant.maker, id, content).andReturn().response
                            }
                        }
                    awaitLockWaiters(owner, 2)
                    requests[0] to requests[1]
                }
            val responses = listOf(first, second).map { it.get(20, TimeUnit.SECONDS) }

            assertEquals(listOf(200, 409), responses.map { it.status }.sorted())
            val refused = responses.single { it.status == 409 }.contentAsString
            assertEquals("member.stale", apiJsonCodec.mapper.readTree(refused).text("code"))
            assertEquals(1, addresses(id).count { !it })
        }

        @Test
        fun `a U+0000 in any text is a 400 that writes no member and no idempotency record`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())
            val members = dsl.fetchCount(MEMBER, MEMBER.ORGANISATION_ID.eq(tenant.id))
            val records = idempotencyRecords(tenant.id)
            val key = uuidV7()

            val refused =
                capture(tenant.maker, Form(branch, firstName = "A$NUL").capture(), key)
                    .andReturn()
                    .response
            assertEquals(400, refused.status, refused.contentAsString)
            val problem = apiJsonCodec.mapper.readTree(refused.contentAsString)
            assertEquals("invalid_json", problem.text("code"))
            assertEquals(refused.getHeader("X-Request-Id"), problem.text("request_id"))
            assertEquals(
                key.toString(),
                refused.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER),
            )
            // A nested address value, on the amendment.
            amend(tenant.maker, id, Form(branch, locality = "B$NUL").amendment(0)).expect(400)

            assertEquals(members, dsl.fetchCount(MEMBER, MEMBER.ORGANISATION_ID.eq(tenant.id)))
            assertEquals(records, idempotencyRecords(tenant.id))
            assertEquals("0", read(tenant.maker, id).expect(200).text("row_version"))
        }

        @Test
        fun `a U+0000 in a query is a 400, after authentication only`() {
            val tenant = tenant()
            val roles = "${ApiPaths.ROLES}?q=a%00b"

            val refused =
                mockMvc
                    .get(URI.create(roles)) { with(authentication(tenant.maker)) }
                    .andExpect { status { isBadRequest() } }
                    .andReturn()
                    .response
            assertEquals(
                "invalid_parameter",
                apiJsonCodec.mapper.readTree(refused.contentAsString).text("code"),
            )
            mockMvc.get(URI.create(roles)).andExpect { status { isUnauthorized() } }
            // An escaped percent sign is the text "%00", not the character.
            val escaped =
                mockMvc
                    .get(URI.create("${ApiPaths.ROLES}?q=a%2500b")) {
                        with(authentication(tenant.maker))
                    }.andReturn()
                    .response
            assertNotEquals(400, escaped.status)
        }

        @Test
        fun `a U+0000 in a path or a header is already refused`() {
            val tenant = tenant()

            mockMvc
                .get(URI.create("${ApiPaths.ROLES}/a%00b")) {
                    with(authentication(tenant.maker))
                }.andExpect { status { isBadRequest() } }
            // The firewall refuses the header when it is read, as a RequestRejectedException.
            assertFailsWith<RequestRejectedException> {
                StrictHttpFirewall()
                    .getFirewalledRequest(
                        MockHttpServletRequest(
                            "GET",
                            "/",
                        ).apply { addHeader("X-Probe", "a\u0000") },
                    ).getHeader("X-Probe")
            }
        }

        private fun idempotencyRecords(organisation: UUID): Int =
            dsl.fetchCount(
                API_IDEMPOTENCY_RECORD,
                API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(organisation),
            )

        private fun awaitLockWaiters(
            owner: DSLContext,
            expected: Int,
        ) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while ((owner.fetchValue(LOCK_WAITERS) as Number).toInt() < expected) {
                check(System.nanoTime() < deadline) { "the amends did not both wait" }
                Thread.sleep(10)
            }
        }

        private fun plant(
            member: UUID,
            envelope: String,
        ) {
            dsl
                .update(MEMBER_PERSON)
                .set(MEMBER_PERSON.DATE_OF_BIRTH_ENC, envelope)
                .where(MEMBER_PERSON.MEMBER_ID.eq(member))
                .execute()
        }

        private data class Tenant(
            val id: UUID,
            val maker: AppPrincipalAuthenticationToken,
        )

        /** A Tanzanian tenant (English, Swahili) and a maker holding the capture tenant-wide. */
        private fun tenant(): Tenant {
            val admin = fixture.createPlatformOperator("member-admin")
            val organisation =
                withRequestContext {
                    fixture.createActiveOrganisation("member", admin, TenantMarket.TANZANIA)
                }
            val maker = seedUser("member-maker")
            fixture.grantTenantPermissionsWithViews(organisation, maker, MemberPermissions.CAPTURE)
            return Tenant(organisation, token(organisation, maker))
        }

        private fun branch(
            organisation: UUID,
            status: String = "ACTIVE",
        ): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(BRANCH)
                .set(BRANCH.ID, id)
                .set(BRANCH.ORGANISATION_ID, organisation)
                .set(BRANCH.BRANCH_CODE, "B-$id")
                .set(BRANCH.BRANCH_NAME, "Member branch")
                .set(BRANCH.BRANCH_TYPE, "BRANCH")
                .set(BRANCH.STATUS, status)
                .set(BRANCH.TIMEZONE, "Africa/Nairobi")
                .set(BRANCH.CREATED_AT, now)
                .set(BRANCH.UPDATED_AT, now)
                .execute()
            return id
        }

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@members.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .execute()
            return id
        }

        private fun token(
            organisation: UUID,
            user: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = organisation,
                membershipId = uuidV7(),
                email = "$user@members.test",
                fullName = "Member test",
                permissions = setOf(MemberPermissions.CAPTURE, MemberPermissions.VIEW),
            ),
        )

        /** A member as the client states them; [capture] and [amendment] are the two bodies. */
        private data class Form(
            val branch: UUID,
            val firstName: String = "Zawadi",
            val lastName: String = "Mollel",
            val language: String? = null,
            val dateOfBirth: String = "31-01-1990",
            val locality: String = "Moshi",
        ) {
            fun capture(type: String = "INDIVIDUAL"): String =
                """{"member_type":"$type",${fields()}}"""

            fun amendment(rowVersion: Long): String = """{"row_version":$rowVersion,${fields()}}"""

            private fun fields(): String {
                val preferred = language?.let { """"preferred_language":"$it",""" }.orEmpty()
                return """"home_branch_id":"$branch",$preferred
                    "person":{"first_name":"$firstName","middle_name":"Neema",
                    "last_name":"$lastName","date_of_birth":"$dateOfBirth",
                    "place_of_birth":"Ubetu","occupation":"Farmer","gender":"FEMALE",
                    "marital_status":"SINGLE","nationality":"KE"},
                    "addresses":[{"address_type":"PHYSICAL","line1":"Plot 17 Kibo Road",
                    "locality":"$locality","country_code":"KE"}]"""
            }
        }

        private fun capture(
            token: AppPrincipalAuthenticationToken,
            content: String,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.post(ApiPaths.MEMBERS) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun captureId(
            token: AppPrincipalAuthenticationToken,
            content: String,
        ): UUID = UUID.fromString(capture(token, content).expect(201).text("id"))

        private fun amend(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
            content: String,
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.MEMBERS}/$id") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun read(
            token: AppPrincipalAuthenticationToken,
            id: UUID,
        ): ResultActionsDsl = mockMvc.get("${ApiPaths.MEMBERS}/$id") { with(authentication(token)) }

        private fun list(
            token: AppPrincipalAuthenticationToken,
            query: String = "",
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}$query") { with(authentication(token)) }

        private fun ResultActionsDsl.expect(status: Int): JsonNode {
            val response = andReturn().response
            assertEquals(status, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.fields(): Set<String> = propertyNames().toSet()

        private fun addresses(member: UUID): List<Boolean> =
            dsl
                .selectFrom(MEMBER_ADDRESS)
                .where(MEMBER_ADDRESS.MEMBER_ID.eq(member))
                .fetch()
                .map { it.endedAt != null }

        private fun envelope(member: UUID): String =
            assertNotNull(
                dsl
                    .select(MEMBER_PERSON.DATE_OF_BIRTH_ENC)
                    .from(MEMBER_PERSON)
                    .where(MEMBER_PERSON.MEMBER_ID.eq(member))
                    .fetchOne(MEMBER_PERSON.DATE_OF_BIRTH_ENC),
            )

        private companion object {
            /** U+0000 as a JSON client escapes it. */
            const val NUL = "\\u0000"
            const val LOCK_WAITERS =
                "SELECT count(*) FROM pg_catalog.pg_stat_activity " +
                    "WHERE datname = pg_catalog.current_database() AND wait_event_type = 'Lock'"
            val PERSONAL =
                listOf(
                    "Zawadi",
                    "Neema",
                    "Mollel",
                    "Kimaro",
                    "31-01-1990",
                    "1990-01-31",
                    "Ubetu",
                    "Farmer",
                    "Kibo",
                    "Moshi",
                )
        }
    }
