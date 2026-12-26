package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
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
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/** Full-stack proof of checking what a legacy import brought in (#549c). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberImportVerificationApiIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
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
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
                .set(
                    ORGANISATION_SETTING.SETTING_KEY,
                    "require_maker_checker_for_member_import_verification",
                ).set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"false\""))
                .set(ORGANISATION_SETTING.VALUE_TYPE, "BOOLEAN")
                .set(ORGANISATION_SETTING.EFFECTIVE_FROM, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.CREATED_AT, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.UPDATED_AT, OffsetDateTime.now())
                .execute()

            verify(imported.approver, imported.active, "NATIONAL_ID").expect(201)

            val row =
                dsl.fetchSingle(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID
                        .eq(organisation)
                        .and(AUDIT_EVENT.ACTION.eq("member.identifier_verify")),
                )
            assertEquals("HIGH", row.severity)
            assertEquals(true, "selfApproved" in row.metadataJsonb.toString())
        }

        private fun imported(): Imported {
            // The proof of payment is never one of the required documents, so none is.
            val society =
                society(
                    rules = tanzania.copy(documents = listOf("PROOF_OF_PAYMENT")),
                    refreshMonths = 12,
                )
            val uploader =
                society.holder(MemberPermissions.IMPORT, MemberPermissions.IDENTITY_VERIFY)
            val approver =
                society.holder(MemberPermissions.IMPORT_APPROVE, MemberPermissions.IDENTITY_VERIFY)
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
