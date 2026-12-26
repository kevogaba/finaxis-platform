package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_IMPORT_BATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.adapter.inbound.jobrunr.ApplyMemberImportJobRequest
import com.finaxis.platform.member.adapter.inbound.jobrunr.ApplyMemberImportJobRequestHandler
import com.finaxis.platform.member.application.imports.MemberImportDryRun
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/** Full-stack proof of checking what a legacy import brought in (#549c). */
class MemberImportVerificationApiIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var dryRun: MemberImportDryRun

        @Autowired private lateinit var job: ApplyMemberImportJobRequestHandler

        private class Imported(
            val society: Society,
            val uploader: AppPrincipalAuthenticationToken,
            val approver: AppPrincipalAuthenticationToken,
            val active: UUID,
            val exited: UUID,
        )

        @Test
        fun `a review waits until someone outside the import verified each number`() {
            val imported = imported()
            val society = imported.society
            val member = imported.active
            val review = review(member)
            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            act(society.maker, member, "kyc-reviews/$review/submit", attempt = Attempt(0))
                .expect(200)

            listOf(imported.uploader, imported.approver).forEach {
                assertEquals(
                    "member.verifier_is_maker",
                    verify(it, member, "NATIONAL_ID").expect(403).text("code"),
                )
            }
            assertEquals(2, denials(society, "member.identifier_verify"))

            assertEquals("member.identifier_not_verified", approve(checker, member, review))
            verify(society.verifier, member, "NATIONAL_ID").expect(201)
            assertEquals("member.identifier_not_verified", approve(checker, member, review))
            // A number found wrong can be checked again; a verified one cannot.
            verify(society.verifier, member, "TAX_ID", "NOT_VERIFIED").expect(201)
            assertEquals("member.identifier_not_verified", approve(checker, member, review))
            verify(society.verifier, member, "TAX_ID").expect(201)
            assertEquals(
                "member.identifier_already_verified",
                verify(society.verifier, member, "TAX_ID", "NOT_VERIFIED").expect(409).text("code"),
            )

            act(checker, member, "kyc-reviews/$review/approve", attempt = Attempt(1)).expect(200)
        }

        @Test
        fun `only a member who has not left is checked`() {
            val imported = imported()

            assertEquals(
                "member.verification_not_open",
                verify(imported.society.verifier, imported.exited, "NATIONAL_ID")
                    .expect(409)
                    .text("code"),
            )
        }

        @Test
        fun `with the switch off an importer verifies, recorded as a self-approval`() {
            val imported = imported()
            val organisation = imported.society.tenant.id
            switchOff(organisation)

            verify(imported.approver, imported.active, "NATIONAL_ID").expect(201)
            assertSelfApproved(organisation, "member.identifier_verify")
        }

        @Test
        fun `an importer cannot verify a number by approving a change that adds it`() {
            val imported = imported()
            val society = imported.society
            val member = imported.active

            listOf(
                imported.uploader to imported.approver,
                imported.approver to imported.uploader,
            ).forEach { (proposer, checker) ->
                val case = Case(society, member, proposer)
                val (change, version) = newNumber(case)

                val refusal =
                    approveChange(checker, case, change, version, "NATIONAL_ID" to NEW_ID)
                        .expect(403)
                assertEquals("member.verifier_is_maker", refusal.text("code"))
                assertEquals("PENDING", revisionStatus(change))
                send(proposer, "${path(case)}/changes/$change/withdraw", withdrawal(version))
                    .expect(200)
            }

            val case = Case(society, member)
            assertEquals(2, denied(case, "member.change_approve"))
            assertEquals(
                listOf("UNVERIFIED", "UNVERIFIED"),
                dsl
                    .fetch(MEMBER_IDENTIFIER, MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                    .map { it.verificationStatus },
            )
            val review = review(member)
            act(society.maker, member, "kyc-reviews/$review/submit", attempt = Attempt(0))
                .expect(200)
            assertEquals(
                "member.identifier_not_verified",
                approve(society.holder(MemberPermissions.CHANGE_APPROVE), member, review),
            )
        }

        @Test
        fun `someone outside the import approves a change that adds a number`() {
            val imported = imported()
            val case = Case(imported.society, imported.active, imported.uploader)
            val (change, version) = newNumber(case)

            approveChange(case.checker, case, change, version, "NATIONAL_ID" to NEW_ID)
                .expect(200)

            assertEquals("VERIFIED", nationalIdStatus(case.member))
        }

        @Test
        fun `an importer approves a change that adds no verifiable number`() {
            val imported = imported()
            val case = Case(imported.society, imported.active)
            val change =
                propose(
                    case,
                    "identifiers" to
                        listOf(
                            identifier("NATIONAL_ID", NATIONAL_ID),
                            identifier("TAX_ID", TAX_ID),
                            identifier("PHONE", NEW_PHONE),
                        ),
                    "documents" to true,
                )
            val signed = upload(case, change, "SIGNED_FORM", 0)

            approveChange(
                imported.uploader,
                case,
                change,
                signed.second,
                "PHONE" to NEW_PHONE,
            ).expect(200)

            assertEquals("UNVERIFIED", nationalIdStatus(case.member))
        }

        @Test
        fun `with the switch off an importer's approval is recorded as a self-approval`() {
            val imported = imported()
            val case = Case(imported.society, imported.active, imported.uploader)
            switchOff(case.tenant)
            val (change, version) = newNumber(case)

            approveChange(imported.approver, case, change, version, "NATIONAL_ID" to NEW_ID)
                .expect(200)

            assertEquals("VERIFIED", nationalIdStatus(case.member))
            listOf("member.change_approve", "member.identifier_verify").forEach {
                assertSelfApproved(case.tenant, it)
            }
        }

        @Test
        fun `the application switches off do not let an importer verify`() {
            val imported = imported()
            val organisation = imported.society.tenant.id
            switchOff(organisation, "require_maker_checker_for_identity_verification")
            switchOff(organisation, "require_maker_checker_for_member_applications")

            listOf(imported.uploader, imported.approver).forEach {
                assertEquals(
                    "member.verifier_is_maker",
                    verify(it, imported.active, "NATIONAL_ID").expect(403).text("code"),
                )
            }
        }

        @Test
        fun `the change and identity switches off do not let an importer verify`() {
            val imported = imported()
            val case = Case(imported.society, imported.active, imported.uploader)
            switchOff(case.tenant, "require_maker_checker_for_member_changes")
            switchOff(case.tenant, "require_maker_checker_for_identity_verification")
            switchOff(case.tenant, "require_maker_checker_for_kyc_reviews")
            val (change, version) = newNumber(case)

            val refusal =
                approveChange(imported.uploader, case, change, version, "NATIONAL_ID" to NEW_ID)
                    .expect(403)

            assertEquals("member.verifier_is_maker", refusal.text("code"))
            assertEquals("UNVERIFIED", nationalIdStatus(case.member))
            val review = review(case.member)
            val submitRoute = "kyc-reviews/$review/submit"
            val submitter =
                imported.society.holder(
                    MemberPermissions.CAPTURE,
                    MemberPermissions.CHANGE_APPROVE,
                )
            send(
                case.maker,
                "${path(case)}/changes/$change/withdraw",
                withdrawal(version),
            ).expect(200)
            act(submitter, case.member, submitRoute, attempt = Attempt(0)).expect(200)
            assertEquals("member.identifier_not_verified", approve(submitter, case.member, review))
        }

        @Test
        fun `an importer approves their own change only with every switch it needs off`() {
            val imported = imported()
            val case = Case(imported.society, imported.active, imported.uploader)
            switchOff(case.tenant, "require_maker_checker_for_member_changes")
            switchOff(case.tenant)
            val (change, version) = newNumber(case)
            val typed = "NATIONAL_ID" to NEW_ID

            assertEquals(
                "member.verifier_is_maker",
                approveChange(imported.uploader, case, change, version, typed)
                    .expect(403)
                    .text("code"),
            )
            switchOff(case.tenant, "require_maker_checker_for_identity_verification")
            approveChange(imported.uploader, case, change, version, typed).expect(200)

            assertSelfApproved(case.tenant, "member.identifier_verify")
        }

        private fun newNumber(case: Case): Pair<String, Long> {
            val change =
                propose(
                    case,
                    "identifiers" to
                        listOf(
                            identifier("NATIONAL_ID", NEW_ID),
                            identifier("TAX_ID", TAX_ID),
                        ),
                    "documents" to true,
                )
            return change to upload(case, change, "ID_SCAN", 0).second
        }

        private fun identifier(
            type: String,
            value: String,
        ) = mapOf("identifier_type" to type, "value" to value)

        private fun withdrawal(version: Long) = json("row_version" to version)

        private fun nationalIdStatus(member: UUID): String? =
            dsl
                .selectFrom(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq("NATIONAL_ID"))
                .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull)
                .fetchSingle()
                .verificationStatus

        private fun assertSelfApproved(
            organisation: UUID,
            action: String,
        ) {
            val row =
                dsl.fetchSingle(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID
                        .eq(organisation)
                        .and(AUDIT_EVENT.ACTION.eq(action)),
                )
            assertEquals("HIGH", row.severity)
            assertEquals(true, "selfApproved" in row.metadataJsonb.toString())
        }

        private fun switchOff(
            organisation: UUID,
            key: String = "require_maker_checker_for_member_import_verification",
        ) {
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
                .set(ORGANISATION_SETTING.SETTING_KEY, key)
                .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"false\""))
                .set(ORGANISATION_SETTING.VALUE_TYPE, "BOOLEAN")
                .set(ORGANISATION_SETTING.EFFECTIVE_FROM, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.CREATED_AT, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.UPDATED_AT, OffsetDateTime.now())
                .execute()
        }

        private fun imported(): Imported {
            // The proof of payment is never one of the required documents, so none is.
            val society =
                society(
                    rules = tanzania.copy(documents = listOf("PROOF_OF_PAYMENT")),
                    refreshMonths = 12,
                )
            val uploader = importer(society, MemberPermissions.IMPORT)
            val approver = importer(society, MemberPermissions.IMPORT_APPROVE)
            val branch = dsl.fetchValue(BRANCH.BRANCH_CODE, BRANCH.ID.eq(society.branch))
            val file =
                """
                MEMBER,L-1,INDIVIDUAL,ACTIVE,$branch,01-02-2020,,Zawadi,,Mollel,,31-01-1990
                MEMBER,L-2,INDIVIDUAL,EXITED,$branch,01-02-2018,31-03-2024,Juma,,Said
                IDENTIFIER,L-1,NATIONAL_ID,$NATIONAL_ID
                IDENTIFIER,L-1,TAX_ID,$TAX_ID
                IDENTIFIER,L-2,NATIONAL_ID,19700101000001
                """.trimIndent()
            val id =
                mvc
                    .post(ApiPaths.MEMBER_IMPORTS) {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        contentType = MediaType("text", "csv")
                        content = file.toByteArray()
                        with(authentication(uploader))
                    }.expect(201)
                    .text("id")
            val batch = UUID.fromString(id)
            TenantDataScope.within(society.tenant.id) { dryRun.run(society.tenant.id, batch) }
            val rowVersion =
                dsl.fetchValue(
                    MEMBER_IMPORT_BATCH.ROW_VERSION,
                    MEMBER_IMPORT_BATCH.ID.eq(batch),
                )
            mvc
                .post("${ApiPaths.MEMBER_IMPORTS}/$id/approve") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"row_version":$rowVersion}"""
                    with(authentication(approver))
                }.expect(200)
            job.run(ApplyMemberImportJobRequest(society.tenant.id, batch))
            return Imported(
                society,
                uploader,
                approver,
                numbered(society, "L-1"),
                numbered(society, "L-2"),
            )
        }

        private fun importer(
            society: Society,
            code: String,
        ) = society.holder(
            code,
            MemberPermissions.IDENTITY_VERIFY,
            MemberPermissions.CAPTURE,
            MemberPermissions.CHANGE_APPROVE,
        )

        private fun numbered(
            society: Society,
            number: String,
        ): UUID =
            checkNotNull(
                dsl.fetchValue(
                    MEMBER.ID,
                    MEMBER.ORGANISATION_ID
                        .eq(society.tenant.id)
                        .and(MEMBER.MEMBER_NUMBER.eq(number)),
                ),
            )

        private fun review(member: UUID): String =
            checkNotNull(
                dsl.fetchValue(
                    "SELECT id FROM public.kyc_review WHERE member_id = ?",
                    member,
                ),
            ).toString()

        private fun approve(
            checker: AppPrincipalAuthenticationToken,
            member: UUID,
            review: String,
        ): String =
            act(checker, member, "kyc-reviews/$review/approve", attempt = Attempt(1))
                .expect(422)
                .text("code")

        private fun verify(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            type: String,
            outcome: String = "VERIFIED",
        ): ResultActionsDsl {
            val identifier =
                dsl.fetchValue(
                    MEMBER_IDENTIFIER.ID,
                    MEMBER_IDENTIFIER.MEMBER_ID
                        .eq(member)
                        .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(type)),
                )
            val (number, seen) =
                if (type == "TAX_ID") TAX_ID to TAX_SEEN else NATIONAL_ID to "NATIONAL_ID_CARD"
            return mvc.post(
                "${ApiPaths.MEMBERS}/$member/identifiers/$identifier/verifications",
            ) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"row_version":${version(member)},"outcome":"$outcome",
                        "document_number":"$number","document_seen":"$seen"}"""
                with(authentication(token))
            }
        }

        private companion object {
            const val NATIONAL_ID = "19900131998877"
            const val TAX_ID = "123456789"
        }
    }
