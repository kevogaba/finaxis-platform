package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The corners of the member application (#543): groups and joint members, what closing one gives
 * up, who may withdraw, and refusals that must say the same of an unknown and a hidden member.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberApplicationEdgeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `a group goes from draft to approved, and a rejected one keeps no signatory`() {
            val society = society()
            val holders = holders(society)
            val group = entity(society, "GROUP", holders, "ANY_TWO")
            identifiers(
                society,
                group,
                "REGISTRATION_NUMBER" to REGISTRATION,
                "TAX_ID" to ENTITY_TAX_ID,
            )
            assertEquals("member.document_required", submit(society, group).code(422))
            document(society, group, "MANDATE")
            document(society, group, "REGISTRATION_CERTIFICATE")
            consentToProcessing(society, group)

            assertEquals(emptyList(), readiness(society, group))
            submit(society, group).expect(200)
            verifyAll(society, group)
            act(society.verifier, group, "complete-verification").expect(200)
            act(society.approver, group, "approve").expect(200)
            assertEquals(2, signatories(group))

            act(society.approver, group, "withdraw", "Dissolved").expect(200)
            assertEquals(0, signatories(group))
            assertEquals(0, liveIdentifiers(group))
        }

        @Test
        fun `a group needs the permission to join only where its market asks for one`() {
            val asked = listOf("REGISTRATION_CERTIFICATE", "MANDATE", "ADMISSION_PERMISSION")
            listOf(kenya, tanzania).forEach { rules ->
                val society = society(rules.copy(entityDocuments = asked))
                val group = entity(society, "GROUP", holders(society), "ANY_TWO")
                identifiers(
                    society,
                    group,
                    "REGISTRATION_NUMBER" to REGISTRATION,
                    "TAX_ID" to ENTITY_TAX_ID,
                )
                document(society, group, "MANDATE")
                document(society, group, "REGISTRATION_CERTIFICATE")
                consentToProcessing(society, group)

                val refused = submit(society, group).expect(422)
                assertEquals("member.document_required", refused.text("code"))
                assertTrue(refused.text("detail").contains("ADMISSION_PERMISSION"))

                document(society, group, "ADMISSION_PERMISSION")
                submit(society, group).expect(200)
            }
        }

        @Test
        fun `a KYC review does not ask an admitted group for the permission to join`() {
            val society = society(refreshMonths = 12)
            val group = entity(society, "GROUP", holders(society), "ANY_TWO")
            identifiers(
                society,
                group,
                "REGISTRATION_NUMBER" to REGISTRATION,
                "TAX_ID" to ENTITY_TAX_ID,
            )
            document(society, group, "MANDATE")
            document(society, group, "REGISTRATION_CERTIFICATE")
            consentToProcessing(society, group)
            submit(society, group).expect(200)
            verifyAll(society, group)
            act(society.verifier, group, "complete-verification").expect(200)
            act(society.approver, group, "approve").expect(200)
            act(society.approver, group, "admit").expect(200)

            val asked = listOf("REGISTRATION_CERTIFICATE", "MANDATE", "ADMISSION_PERMISSION")
            bind(society.tenant.id, society.rules.copy(entityDocuments = asked), refreshMonths = 12)

            val review =
                read(society.officer, "$group/kyc-reviews").required("items").single().id()
            act(society.maker, group, "kyc-reviews/$review/submit", attempt = Attempt(0))
                .expect(200)
        }

        @Test
        fun `a joint member's checks are completed with no number of its own`() {
            val society = society()
            val joint = entity(society, "JOINT", holders(society), "ALL")
            document(society, joint, "MANDATE")
            consentToProcessing(society, joint)
            submit(society, joint).expect(200)

            act(society.verifier, joint, "complete-verification").expect(200)
            act(society.approver, joint, "reject", "Not eligible").expect(200)

            assertEquals("REJECTED", status(joint))
            assertEquals(0, signatories(joint))
        }

        @Test
        fun `closing an application frees its payroll number`() {
            val society = society()
            val employer = employer(society)
            val first = draft(society)
            val second = draft(society)
            employ(society, first, employer).expect(200)
            assertEquals(
                "member.payroll_number_duplicate",
                employ(society, second, employer).code(409),
            )

            act(society.maker, first, "withdraw", "Duplicate").expect(200)

            assertEquals(
                0,
                dsl.fetchCount(
                    MEMBER_EMPLOYMENT,
                    MEMBER_EMPLOYMENT.MEMBER_ID
                        .eq(first)
                        .and(MEMBER_EMPLOYMENT.ENDED_AT.isNull),
                ),
            )
            employ(society, second, employer).expect(200)
        }

        @Test
        fun `only the author submits, and another's attempt is recorded`() {
            val society = society()
            val member = complete(society)
            val colleague = society.holder(MemberPermissions.CAPTURE)

            assertEquals("member.not_author", act(colleague, member, "submit").code(403))
            assertEquals(1, denials(society, "member.submit"))
            assertEquals("DRAFT", status(member))
        }

        @Test
        fun `an approver who did not capture a draft withdraws it`() {
            val society = society()
            val member = draft(society)

            act(society.approver, member, "withdraw", "Abandoned").expect(200)

            assertEquals("WITHDRAWN", status(member))
        }

        @Test
        fun `a branch's capture holder reads its applications and their readiness`() {
            val society = society()
            val member = draft(society)
            val user = seedUser("member-branch-capture")
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                society.branch,
                user,
                MemberPermissions.CAPTURE,
            )
            val scoped =
                token(
                    society.tenant.id,
                    user,
                    setOf(MemberPermissions.CAPTURE, MemberPermissions.VIEW),
                )

            assertEquals("DRAFT", read(scoped, "$member").text("status"))
            assertTrue(!read(scoped, "$member/readiness").required("requirements").isEmpty)
        }

        @Test
        fun `submitted applications are listed longest wait first`() {
            val society = society()
            val first = complete(society, "19900131AB")
            val second = complete(society, "19900232CD", phone = "+255712000222")
            submit(society, second).expect(200)
            submit(society, first).expect(200)

            val page = get(society.maker, "${ApiPaths.MEMBERS}?status=SUBMITTED").expect(200)

            assertEquals(
                listOf(second, first).map(UUID::toString),
                page.required("items").values().map { it.text("id") },
            )
        }

        @Test
        fun `an author who may only approve still withdraws their draft`() {
            val society = society()
            val member = draft(society)
            val author = society.holder(MemberPermissions.APPROVE)
            database.ownerDsl
                .update(MEMBER)
                .set(MEMBER.CREATED_BY, author.principal.userId)
                .where(MEMBER.ID.eq(member))
                .execute()

            act(author, member, "withdraw", "Mistake").expect(200)

            assertEquals("WITHDRAWN", status(member))
        }

        @Test
        fun `a reason that shows nothing is refused`() {
            val society = society()
            val member = complete(society)
            submit(society, member).expect(200)
            // No-break spaces, then zero-width characters only.
            val blanks = listOf("\u00a0\u00a0", "\u200b\u200d\ufeff")
            val other = draft(society)

            blanks.forEach { blank ->
                listOf("return", "reject").forEach {
                    assertEquals(
                        "member.reason_required",
                        act(society.approver, member, it, blank).code(422),
                        it,
                    )
                }
                assertEquals(
                    "member.reason_required",
                    act(society.maker, other, "withdraw", blank).code(422),
                )
            }
            assertEquals("SUBMITTED", status(member))
        }

        @Test
        fun `approval is refused once something expired or the home branch closed`() {
            val society = society()
            val member = underReview(society)
            expire(member, TODAY.minusDays(1))
            assertEquals(
                "member.identifier_expired",
                act(society.approver, member, "approve").code(422),
            )
            expire(member, null)
            database.ownerDsl
                .update(BRANCH)
                .set(BRANCH.STATUS, "SUSPENDED")
                .where(BRANCH.ID.eq(society.branch))
                .execute()

            assertEquals(
                "member.home_branch_not_active",
                act(society.approver, member, "approve").code(422),
            )
            assertEquals("UNDER_REVIEW", status(member))
        }

        @Test
        fun `a member of another branch is refused exactly as an unknown one`() {
            val society = society()
            val member = complete(society)
            val user = seedUser("member-elsewhere")
            val codes = arrayOf(MemberPermissions.CAPTURE, MemberPermissions.APPROVE)
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                user,
                *codes,
            )
            val remote =
                token(society.tenant.id, user, codes.toSet() + MemberPermissions.VIEW)
            val unknown = uuidV7()

            listOf("readiness", "transitions").forEach { route ->
                fun answer(id: UUID) =
                    refusal(
                        mockMvc.get("${ApiPaths.MEMBERS}/$id/$route") {
                            with(authentication(remote))
                        },
                    )
                assertEquals(answer(unknown), answer(member), route)
            }
            listOf("approve", "withdraw").forEach { route ->
                val why = "No".takeIf { route == "withdraw" }

                fun answer(id: UUID) = refusal(act(remote, id, route, why, attempt = Attempt(0)))
                assertEquals(answer(unknown), answer(member), route)
            }
        }

        /** What a refusal tells: everything but the request's own path and id. */
        private fun refusal(response: ResultActionsDsl): List<String> {
            val body = response.expect(403)
            return listOf("title", "code", "detail").map { body.text(it) }
        }

        private fun ResultActionsDsl.code(status: Int): String = expect(status).text("code")

        /** Two admitted individuals to sign for a group or joint member. */
        private fun holders(society: Society): List<UUID> =
            listOf("1", "2").map { number ->
                draft(society).also { admit(it, number) }
            }

        private fun entity(
            society: Society,
            type: String,
            holders: List<UUID>,
            rule: String,
        ): UUID {
            val member =
                captureId(
                    society.maker,
                    """{"member_type":"$type","home_branch_id":"${society.branch}",
                        "name":"Umoja Traders"}""",
                )
            val stated =
                holders.joinToString(",") { """{"member_id":"$it","role":"Holder"}""" }
            val body =
                """{"row_version":0,"mandate_rule":"$rule","signatories":[$stated]}"""
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/signatories") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                    with(authentication(society.maker))
                }.expect(200)
            return member
        }

        private fun signatories(member: UUID): Int =
            dsl.fetchCount(
                MEMBER_SIGNATORY,
                MEMBER_SIGNATORY.MEMBER_ID.eq(member).and(MEMBER_SIGNATORY.ENDED_AT.isNull),
            )

        private fun employer(society: Society): UUID =
            approved(
                Registry(
                    society.tenant.id,
                    society.holder(MemberPermissions.EMPLOYER_MANAGE),
                    society.holder(MemberPermissions.EMPLOYER_APPROVE),
                ),
                "E-1",
                "Mlima",
                "CO-1",
            )

        private fun employ(
            society: Society,
            member: UUID,
            employer: UUID,
        ): ResultActionsDsl =
            replace(
                society.maker,
                member,
                employments(version(member), employment(employer, "PAY0001", "01-01-2020")),
            )

        private fun expire(
            member: UUID,
            on: LocalDate?,
        ) {
            database.ownerDsl
                .update(MEMBER_IDENTIFIER)
                .set(MEMBER_IDENTIFIER.EXPIRES_ON, on)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq("NATIONAL_ID"))
                .execute()
        }
    }
