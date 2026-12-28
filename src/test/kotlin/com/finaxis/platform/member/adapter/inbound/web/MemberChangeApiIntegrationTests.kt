package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of changes to admitted members (#545, ADR 0062 P12): proposing, reading,
 * attaching files, withdrawing and rejecting. Nothing here approves one (#545c).
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberChangeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var keys: TenantDataKeyService

        @Autowired private lateinit var rekey: TenantDataRekeyService

        @Test
        fun `a proposal shows old and new and leaves the member as it was`() {
            val admitted = admittedMember()
            val other = branch(admitted.tenant.id)

            val proposed =
                propose(
                    admitted,
                    "home_branch_id" to other,
                    "preferred_language" to "sw",
                    "identity" to mapOf("person" to person("Asha")),
                    "addresses" to listOf(address("Arusha")),
                ).expect(201)

            assertEquals(setOf("id", "member_id", "status", "row_version"), proposed.fields())
            val change = proposed.text("id")
            val read = detail(admitted, change).expect(200)
            assertEquals("PENDING", read.text("status"))
            val values = read.required("values")
            assertEquals(other.toString(), values.required("home_branch").text("new"))
            assertEquals("sw", values.required("language").text("new"))
            val identity = values.required("identity")
            assertEquals("Zawadi", identity.required("old").required("person").text("first_name"))
            assertEquals("Asha", identity.required("new").required("person").text("first_name"))
            assertEquals(listOf("first_name"), identity.strings("changed_fields"))
            assertEquals(
                listOf("physical.locality"),
                values.required("addresses").strings("changed_fields"),
            )

            val row = member(admitted.member)
            assertEquals(admitted.branch, row.homeBranchId)
            assertEquals("Zawadi Neema Mollel", row.displayName)
            assertEquals(2L, row.rowVersion)
            assertEquals(
                change,
                get(admitted.maker, path(admitted)).expect(200).text("pending_change_id"),
            )
            val listed = get(admitted.maker, changes(admitted)).expect(200)
            val row0 = listed.required("items").get(0)
            assertEquals(change, row0.text("id"))
            assertEquals(listOf(admitted.maker.userId()), row0.people())
            assertFalse(listed.toString().contains("Asha"))
            val queued = get(admitted.checker, ApiPaths.MEMBER_CHANGES).expect(200)
            assertEquals(change, queued.required("items").get(0).text("id"))
            assertEquals("1", queued.required("page").text("total_items"))
            assertEquals(1, audits(admitted.tenant.id, "member.change_propose"))
        }

        @Test
        fun `a change names its branches and employers beside their ids`() {
            val admitted = admittedMember()
            val other = branch(admitted.tenant.id)
            val registry =
                Registry(
                    admitted.tenant.id,
                    admitted.holder(MemberPermissions.EMPLOYER_MANAGE),
                    admitted.holder(MemberPermissions.EMPLOYER_APPROVE),
                )
            val employer = approved(registry, "E-1", "Mlima", "CO-1")

            val change =
                propose(
                    admitted,
                    "home_branch_id" to other,
                    "employments" to
                        listOf(
                            mapOf(
                                "employer_id" to employer,
                                "payroll_number" to "PAY0001",
                                "from_date" to "01-01-2020",
                            ),
                        ),
                ).expect(201).text("id")

            val values = detail(admitted, change).expect(200).required("values")
            val home = values.required("home_branch")
            assertEquals(branchCode(admitted.branch), home.text("old_branch_code"))
            assertEquals(branchName(admitted.branch), home.text("old_branch_name"))
            assertEquals(branchCode(other), home.text("new_branch_code"))
            assertEquals(branchName(other), home.text("new_branch_name"))
            val entry = values.required("employments").required("new").get(0)
            assertEquals("E-1", entry.text("employer_code"))
            assertEquals("Mlima", entry.text("employer_name"))

            // A holder of the old branch alone is not told what the new one is called.
            val scoped = seedUser("change-old-branch")
            fixture.grantBranchPermissionsWithViews(
                admitted.tenant.id,
                admitted.branch,
                scoped,
                MemberPermissions.VIEW,
            )
            val narrow =
                detail(
                    admitted,
                    change,
                    token(admitted.tenant.id, scoped, setOf(MemberPermissions.VIEW)),
                ).expect(200).required("values").required("home_branch")
            assertEquals(other.toString(), narrow.text("new"))
            assertTrue(narrow.required("new_branch_code").isNull)
            assertTrue(narrow.required("new_branch_name").isNull)
            assertEquals(branchName(admitted.branch), narrow.text("old_branch_name"))
        }

        @Test
        fun `a change names a signatory only to a reader of that signatory's branch`() {
            val admitted = admittedMember()
            val away = branch(admitted.tenant.id)
            val outsider = captureId(admitted.maker, Form(away).capture())
            admitted(outsider, "M-AWAY-1", "ACTIVE", null)
            val group = group(admitted)

            val change =
                propose(
                    admitted,
                    "signatories" to
                        signatories(admitted.member to "Chair", outsider to "Treasurer"),
                    member = group,
                    rowVersion = member(group).rowVersion!!,
                ).expect(201).text("id")

            fun signing(reader: AppPrincipalAuthenticationToken) =
                get(reader, "${ApiPaths.MEMBERS}/$group/changes/$change")
                    .expect(200)
                    .required("values")
                    .required("signatories")
                    .required("new")
                    .required("signatories")
                    .toList()
                    .associateBy { it.text("member_id") }

            val whole = signing(admitted.maker).getValue(outsider.toString())
            assertEquals("M-AWAY-1", whole.text("member_number"))
            assertEquals(member(outsider).displayName, whole.text("display_name"))

            val scoped = seedUser("change-signatory")
            fixture.grantBranchPermissionsWithViews(
                admitted.tenant.id,
                admitted.branch,
                scoped,
                MemberPermissions.VIEW,
            )
            val seen =
                signing(token(admitted.tenant.id, scoped, setOf(MemberPermissions.VIEW)))
            val hidden = seen.getValue(outsider.toString())
            assertTrue(hidden.required("member_number").isNull)
            assertTrue(hidden.required("display_name").isNull)
            assertEquals(
                member(admitted.member).displayName,
                seen.getValue(admitted.member.toString()).text("display_name"),
            )
        }

        private fun branchCode(id: UUID) = dsl.fetchValue(BRANCH.BRANCH_CODE, BRANCH.ID.eq(id))

        private fun branchName(id: UUID) = dsl.fetchValue(BRANCH.BRANCH_NAME, BRANCH.ID.eq(id))

        @Test
        fun `what cannot be proposed is refused`() {
            val admitted = admittedMember()

            fun code(
                status: Int,
                result: ResultActionsDsl,
            ) = result.expect(status).text("code")

            assertEquals("member.change_empty", code(422, propose(admitted)))
            assertEquals(
                "member.change_empty",
                code(422, propose(admitted, "preferred_language" to "en")),
            )
            assertEquals(
                "member.change_empty",
                code(422, propose(admitted, "addresses" to listOf(address("Moshi")))),
            )
            val stale = propose(admitted, "preferred_language" to "sw", rowVersion = 1)
            stale.expect(409)
            val elsewhere = tenant()
            val foreign =
                propose(admitted, "home_branch_id" to branch(elsewhere.id)).andReturn().response
            assertTrue(foreign.status in 400..499, foreign.contentAsString)

            propose(admitted, "preferred_language" to "sw").expect(201)
            assertEquals(
                "member.change_pending",
                code(409, propose(admitted, "preferred_language" to "sw")),
            )

            val draft = captureId(admitted.maker, Form(admitted.branch).capture())
            assertEquals(
                "member.change_not_allowed",
                code(
                    409,
                    propose(admitted, "preferred_language" to "sw", member = draft, rowVersion = 0),
                ),
            )
            assertEquals(1, dsl.fetchCount(MEMBER_REVISION, ofTenant(admitted)))
        }

        @Test
        fun `a later section's refusal says nothing of whether an earlier one matched`() {
            val admitted = admittedMember()

            fun refusal(phone: String) =
                propose(
                    admitted,
                    "identifiers" to listOf(mapOf("identifier_type" to "PHONE", "value" to phone)),
                    "signatories" to signatories(admitted.member to "Chairperson"),
                ).expect(422).text("code")

            assertEquals("member.signatories_not_allowed", refusal(NEW_PHONE))
            assertEquals("member.signatories_not_allowed", refusal(PHONE))
        }

        @Test
        fun `a guess that matches is refused and leaves a denied row without the value`() {
            val admitted = admittedMember()

            assertEquals(
                "member.change_empty",
                propose(
                    admitted,
                    "identifiers" to listOf(mapOf("identifier_type" to "PHONE", "value" to PHONE)),
                    "preferred_language" to "sw",
                ).expect(422).text("code"),
            )

            val denied =
                dsl.fetch(
                    AUDIT_EVENT,
                    ofAudit(admitted, "member.change_propose")
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
                )
            assertEquals(1, denied.size)
            val row = denied.formatJSON()
            assertTrue("member.change_empty" in row && "LANGUAGE,IDENTIFIERS" in row, row)
            assertFalse("712000555" in row, row)
            assertEquals(0, dsl.fetchCount(MEMBER_REVISION, ofTenant(admitted)))
        }

        @Test
        fun `a change too long for one record is refused before it is compared`() {
            val admitted = admittedMember()

            // Three bytes a character, so twenty long entries each side pass the bound.
            fun parties(letter: String) =
                List(MAX_PARTIES) { index ->
                    mapOf(
                        "relation_kind" to "NEXT_OF_KIN",
                        "full_name" to letter.repeat(LONG - 2) + index.toString().padStart(2),
                        "relationship" to "Kin",
                        "contact" to letter.repeat(LONG),
                        "guardian_name" to letter.repeat(LONG),
                        "guardian_contact" to letter.repeat(LONG),
                    )
                }
            amend(
                admitted.maker,
                "${admitted.member}/identifiers",
                json("row_version" to 2, "identifiers" to emptyList<Any>()),
            )
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "DRAFT")
                .setNull(MEMBER.MEMBER_NUMBER)
                .setNull(MEMBER.ADMITTED_ON)
                .where(MEMBER.ID.eq(admitted.member))
                .execute()
            identify(admitted.maker, admitted.member, rowVersion = 2).expect(200)
            amend(
                admitted.maker,
                "${admitted.member}/related-parties",
                json("row_version" to 3, "related_parties" to parties("\u4E2D")),
            ).expect(200)
            admitted(admitted.member, "M-LONG-1", "ACTIVE", null)

            listOf(PHONE, NEW_PHONE).forEach { phone ->
                val refused =
                    propose(
                        admitted,
                        "related_parties" to parties("\u6587"),
                        "identifiers" to
                            listOf(mapOf("identifier_type" to "PHONE", "value" to phone)),
                        rowVersion = 4,
                    )
                assertEquals("member.change_too_large", refused.expect(422).text("code"), phone)
            }
        }

        @Test
        fun `sensitive values are masked for everyone but the proposer of a pending change`() {
            val admitted = admittedMember()
            val change =
                propose(
                    admitted,
                    "identifiers" to
                        listOf(mapOf("identifier_type" to "PHONE", "value" to NEW_PHONE)),
                    "related_parties" to
                        listOf(
                            mapOf(
                                "relation_kind" to "NEXT_OF_KIN",
                                "full_name" to "Neema Kin",
                                "relationship" to "Sister",
                                "contact" to "0712999888",
                            ),
                        ),
                ).expect(201).text("id")

            val own = detail(admitted, change).expect(200).toString()
            assertTrue(NEW_PHONE in own && "0712999888" in own)
            assertFalse(PHONE in own || "0712000222" in own, own)

            val others = detail(admitted, change, admitted.checker).expect(200)
            listOf(NEW_PHONE, PHONE, "0712999888", "0712000222").forEach {
                assertFalse(it in others.toString(), "another reader sees $it")
            }
            assertEquals(
                listOf("phone.value"),
                others.required("values").required("identifiers").strings("changed_fields"),
            )

            val stored =
                dsl
                    .selectFrom(MEMBER_REVISION)
                    .where(ofTenant(admitted))
                    .fetch()
                    .toString() +
                    dsl
                        .fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(admitted.tenant.id))
                        .formatJSON()
            listOf(NEW_PHONE, "0712999888").forEach { assertFalse(it in stored, it) }

            act(admitted.maker, admitted, change, "withdraw", 0).expect(200)
            assertFalse(NEW_PHONE in detail(admitted, change).expect(200).toString())
        }

        @Test
        fun `a second person rejects and only the proposer withdraws`() {
            val admitted = admittedMember()
            val both =
                admitted.holder(MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)
            val change =
                send(
                    both,
                    changes(admitted),
                    json("row_version" to 2, "preferred_language" to "sw"),
                ).expect(201).text("id")

            assertEquals(
                "member.change_checker_is_proposer",
                reject(both, admitted, change, 0, "No").expect(403).text("code"),
            )
            assertEquals(
                1,
                dsl.fetchCount(
                    AUDIT_EVENT,
                    ofAudit(admitted, "member.change_reject")
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
                ),
            )
            assertEquals(
                "member.change_not_proposer",
                act(admitted.maker, admitted, change, "withdraw", 0).expect(403).text("code"),
            )
            act(admitted.checker, admitted, change, "withdraw", 0).expect(403)
            assertEquals(
                "member.reason_required",
                reject(admitted.checker, admitted, change, 0, "\u200B").expect(422).text("code"),
            )
            reject(admitted.checker, admitted, change, 7, "Wrong").expect(409)

            val rejected = reject(admitted.checker, admitted, change, 0, "Wrong one").expect(200)

            assertEquals("REJECTED", rejected.text("status"))
            val read = detail(admitted, change).expect(200)
            assertEquals("Wrong one", read.text("decision_reason"))
            assertEquals(
                "member.change_not_pending",
                act(both, admitted, change, "withdraw", 1).expect(409).text("code"),
            )
            val after = get(admitted.maker, path(admitted)).expect(200)
            assertTrue(after.get("pending_change_id")?.isNull != false, after.toString())
            assertEquals(2L, member(admitted.member).rowVersion)

            val next = propose(admitted, "preferred_language" to "sw").expect(201).text("id")
            assertEquals(
                "WITHDRAWN",
                act(admitted.maker, admitted, next, "withdraw", 0).expect(200).text("status"),
            )
        }

        @Test
        fun `files wait with the change and are destroyed when it is refused`() {
            val admitted = admittedMember()
            val without = propose(admitted, "preferred_language" to "sw").expect(201).text("id")
            assertEquals(
                "member.change_documents_not_declared",
                upload(admitted, without, "SIGNED_FORM", 0).expect(409).text("code"),
            )
            act(admitted.maker, admitted, without, "withdraw", 0).expect(200)
            val change = propose(admitted, "documents" to true).expect(201).text("id")
            assertEquals(
                "member.document_type_not_allowed",
                upload(admitted, change, "DEATH_RECORD", 0).expect(422).text("code"),
            )
            upload(admitted, change, "SIGNED_FORM", 0, admitted.checker).expect(403)

            val kept = upload(admitted, change, "SIGNED_FORM", 0).expect(201)
            val document = kept.text("document_id")
            assertEquals(1L, kept.required("row_version").asLong())
            val removed = upload(admitted, change, "ID_SCAN", 1).expect(201).text("document_id")
            mockMvc
                .post("${changes(admitted)}/$change/documents/$removed/remove") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    header(HttpHeaders.CONTENT_TYPE, "application/json")
                    content = """{"row_version":2}"""
                    with(authentication(admitted.maker))
                }.andExpect { status { isOk() } }

            assertEquals(
                listOf(document),
                detail(admitted, change)
                    .expect(200)
                    .required("documents")
                    .toList()
                    .map { it.text("id") },
            )
            val listed =
                get(admitted.maker, "${path(admitted)}/documents").expect(200).toString()
            assertFalse(document in listed, "a proposed file is not the member's")

            val viewer = admitted.holder(MemberPermissions.DOCUMENT_VIEW)
            val content = "${changes(admitted)}/$change/documents/$document/content"
            val opened =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get(content)
                            .with(authentication(viewer)),
                    ).andReturn()
                    .response
            assertEquals(200, opened.status, opened.contentAsString)
            assertContentEquals(PDF, opened.contentAsByteArray)
            get(admitted.checker, content).expect(403)
            assertEquals(1, audits(admitted.tenant.id, "member.document_view"))

            reject(admitted.checker, admitted, change, 3, "Unsigned").expect(200)

            get(viewer, content).expect(404)
            assertDestroyed(admitted)
        }

        private fun assertDestroyed(admitted: Admitted) =
            assertEquals(
                setOf("REMOVED"),
                dsl
                    .select(MEMBER_DOCUMENT.STATUS)
                    .from(MEMBER_DOCUMENT)
                    .where(MEMBER_DOCUMENT.MEMBER_ID.eq(admitted.member))
                    .fetchSet(MEMBER_DOCUMENT.STATUS),
            )

        @Test
        fun `a branch holder sees only its own branch's changes`() {
            val admitted = admittedMember()
            val change = propose(admitted, "preferred_language" to "sw").expect(201).text("id")
            val elsewhere = branch(admitted.tenant.id)
            val scoped = seedUser("change-branch")
            fixture.grantBranchPermissionsWithViews(
                admitted.tenant.id,
                elsewhere,
                scoped,
                MemberPermissions.CHANGE_APPROVE,
            )
            val scopedToken =
                token(
                    admitted.tenant.id,
                    scoped,
                    setOf(MemberPermissions.CHANGE_APPROVE, MemberPermissions.VIEW),
                )

            val queue = get(scopedToken, ApiPaths.MEMBER_CHANGES).expect(200)
            assertEquals("0", queue.required("page").text("total_items"))
            get(scopedToken, "${changes(admitted)}/$change").expect(403)
            reject(scopedToken, admitted, change, 0, "No").expect(403)

            val stranger = tenant()
            get(stranger.maker, "${changes(admitted)}/$change").expect(404)
        }

        @Test
        fun `the values are an envelope that a key rotation re-seals and erasure empties`() {
            val admitted = admittedMember()
            val change =
                propose(
                    admitted,
                    "identifiers" to
                        listOf(mapOf("identifier_type" to "PHONE", "value" to NEW_PHONE)),
                ).expect(201).text("id")
            assertEquals(1, TenantCiphertext.keyVersionOf(envelope(change)))

            keys.rotate(admitted.tenant.id, seedUser("change-rotator"), "rotate")
            rekey.rekey(admitted.tenant.id)

            assertEquals(2, TenantCiphertext.keyVersionOf(envelope(change)))
            assertEquals(0L, keys.ciphertextCounts(admitted.tenant.id)[1] ?: 0L)
            assertTrue(NEW_PHONE in detail(admitted, change).expect(200).toString())
            reject(admitted.checker, admitted, change, 0, "Words about a person").expect(200)

            val officer = officer(admitted.tenant.id)
            val today = today(admitted.tenant.id)
            val access =
                open(officer, admitted.member, "ACCESS", today, today.plusDays(10))
                    .expect(201)
                    .text("id")
            val export =
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$access/export").expect(200)
            val held = export.required("changes").get(0)
            assertEquals("REJECTED", held.text("status"))
            assertTrue(NEW_PHONE in held.toString() && "Words about a person" in held.toString())

            exitAndErase(admitted)

            assertNotNull(member(admitted.member).erasedAt)
            val after = detail(admitted, change).expect(200)
            assertTrue(after.get("values")?.isNull != false, after.toString())
            assertEquals("[erased]", after.text("decision_reason"))
            val queue = get(admitted.checker, "${ApiPaths.MEMBER_CHANGES}?status=REJECTED")
            assertEquals("0", queue.expect(200).required("page").text("total_items"))
        }

        @Test
        fun `an erased member's pending change takes no text or file but can be rejected`() {
            val admitted = admittedMember()
            val change = propose(admitted, "documents" to true).expect(201).text("id")
            exitAndErase(admitted)

            assertEquals(
                "member.erased",
                upload(admitted, change, "ID_SCAN", 1).expect(409).text("code"),
            )
            propose(admitted, "documents" to true).expect(409)
            reject(admitted.checker, admitted, change, 1, "Words about a person").expect(200)

            val after = detail(admitted, change).expect(200)
            assertEquals("REJECTED", after.text("status"))
            assertEquals("[erased]", after.text("decision_reason"))
        }

        @Test
        fun `an erased member's pending change can be withdrawn`() {
            val admitted = admittedMember()
            val change = propose(admitted, "documents" to true).expect(201).text("id")
            exitAndErase(admitted)

            act(admitted.maker, admitted, change, "withdraw", 1).expect(200)

            assertEquals("WITHDRAWN", detail(admitted, change).expect(200).text("status"))
        }

        /** Exits the member long ago and erases them by a second person. */
        private fun exitAndErase(admitted: Admitted) {
            retain(admitted.tenant, "5")
            val officer = officer(admitted.tenant.id)
            val approver = officer(admitted.tenant.id)
            val today = today(admitted.tenant.id)
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "EXITED")
                .set(MEMBER.EXITED_ON, today.minusYears(20))
                .where(MEMBER.ID.eq(admitted.member))
                .execute()
            val erasure =
                open(officer, admitted.member, "ERASURE", today, today.plusDays(10))
                    .expect(201)
                    .text("id")
            approve(approver, erasure, confirmationFor(erasure)).expect(200)
        }

        private fun envelope(change: String): String =
            checkNotNull(
                dsl
                    .select(MEMBER_REVISION.PAYLOAD_ENC)
                    .from(MEMBER_REVISION)
                    .where(MEMBER_REVISION.ID.eq(UUID.fromString(change)))
                    .fetchOne(MEMBER_REVISION.PAYLOAD_ENC),
            )

        private fun ofAudit(
            admitted: Admitted,
            action: String,
        ) = AUDIT_EVENT.ORGANISATION_ID.eq(admitted.tenant.id).and(AUDIT_EVENT.ACTION.eq(action))

        private fun act(
            token: AppPrincipalAuthenticationToken,
            admitted: Admitted,
            change: String,
            verb: String,
            rowVersion: Long,
        ): ResultActionsDsl =
            send(token, "${changes(admitted)}/$change/$verb", json("row_version" to rowVersion))

        private fun reject(
            token: AppPrincipalAuthenticationToken,
            admitted: Admitted,
            change: String,
            rowVersion: Long,
            reason: String,
        ): ResultActionsDsl =
            send(
                token,
                "${changes(admitted)}/$change/reject",
                json("row_version" to rowVersion, "reason" to reason),
            )

        private fun upload(
            admitted: Admitted,
            change: String,
            type: String,
            rowVersion: Long,
            token: AppPrincipalAuthenticationToken = admitted.maker,
        ): ResultActionsDsl =
            mockMvc.post(
                "${changes(admitted)}/$change/documents/$type?row_version=$rowVersion",
            ) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                header(HttpHeaders.CONTENT_TYPE, "application/pdf")
                content = PDF
                with(authentication(token))
            }

        private fun person(first: String) =
            mapOf(
                "first_name" to first,
                "middle_name" to "Neema",
                "last_name" to "Mollel",
                "date_of_birth" to "31-01-1990",
                "place_of_birth" to "Ubetu",
                "occupation" to "Farmer",
                "gender" to "FEMALE",
                "marital_status" to "SINGLE",
                "nationality" to "KE",
            )

        private fun address(locality: String) =
            mapOf(
                "address_type" to "PHYSICAL",
                "line1" to "Plot 17 Kibo Road",
                "locality" to locality,
                "country_code" to "KE",
            )

        private fun JsonNode.strings(field: String): List<String> =
            required(field).toList().map { it.asString() }

        private companion object {
            const val MAX_PARTIES = 20
            const val LONG = 200
            val PDF = "%PDF-1.7 change document".toByteArray()
        }
    }
