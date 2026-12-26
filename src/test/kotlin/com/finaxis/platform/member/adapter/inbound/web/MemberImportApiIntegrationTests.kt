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
import com.finaxis.platform.jooq.tables.references.MEMBER_IMPORT_BATCH
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.imports.MemberImportDryRun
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
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Full-stack proof of the legacy import up to its decision (#549). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberImportApiIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var dryRun: MemberImportDryRun

        private class Society(
            val tenant: UUID,
            val branchCode: String,
            val maker: AppPrincipalAuthenticationToken,
            val checker: AppPrincipalAuthenticationToken,
        )

        @Test
        fun `a sound file waits for a second person and nothing of it is repeated`() {
            val society = society()

            val uploaded = upload(society.maker, soundFile(society)).expect(201)
            assertEquals(setOf("id", "status", "row_version"), uploaded.fields())
            assertEquals("VALIDATING", uploaded.text("status"))
            val id = uploaded.text("id")
            validate(society, id)

            val detail = read(society.checker, "/$id")
            val batch = detail.required("batch")
            assertEquals("PENDING", batch.text("status"), report(society, id))
            assertEquals(3, batch.required("member_count").asInt())
            assertEquals(0, batch.required("error_count").asInt())
            assertEquals("STORED", fileStatus(id))
            val report = report(society, id)
            assertTrue(report.startsWith("line,severity,code,column\r\n"), report)
            assertTrue("WARNING,next_of_kin_missing" in report, report)
            assertFalse("ERROR" in report, report)
            assertNothingRepeated(society, report)

            val rejected =
                act(society.checker, id, "reject", version(id), "Numbers are out of date")
                    .expect(200)

            assertEquals("REJECTED", rejected.text("status"))
            assertEquals("PURGING", fileStatus(id).takeUnless { it == "PURGED" } ?: "PURGING")
            assertEquals(1, audits(society, "member.import_upload"))
            assertEquals(1, audits(society, "member.import_reject"))
            assertNothingRepeated(society, report)
        }

        @Test
        fun `errors make the import invalid and destroy the file`() {
            val society = society()
            val member = "M-SECRET-1,INDIVIDUAL,ACTIVE,NOWHERE,01-02-2020,"
            val file =
                """
                MEMBER,$member,Zawadi,,Mollel,,01-01-2025
                MEMBER,M-2,INDIVIDUAL,ACTIVE,${society.branchCode},01-02-2020,,Asha,,Juma
                MEMBER,M-2,INDIVIDUAL,ACTIVE,${society.branchCode},01-02-2020,,Asha,,Juma
                IDENTIFIER,M-2,NATIONAL_ID,$NATIONAL_ID
                IDENTIFIER,M-9,NATIONAL_ID,$NATIONAL_ID
                """.trimIndent()

            val id = upload(society.maker, file).expect(201).text("id")
            assertCode("member.import_not_validated", getReport(society.checker, id), 409)
            validate(society, id)

            assertEquals("INVALID", read(society.checker, "/$id").required("batch").text("status"))
            val report = report(society, id)
            listOf("under_age", "branch_unknown", "member_number_repeated", "member_not_in_file")
                .forEach { assertTrue("ERROR,$it" in report, report) }
            assertNothingRepeated(society, report)
            assertTrue(fileStatus(id) != "STORED")
            assertCode(
                "member.import_not_open",
                act(society.checker, id, "reject", version(id), "Too late"),
                409,
            )
            // An invalid import no longer keeps another out.
            upload(society.maker, soundFile(society)).expect(201)
        }

        @Test
        fun `one import is open and only its author takes it back`() {
            val society = society()
            val id = upload(society.maker, soundFile(society)).expect(201).text("id")

            assertCode(
                "member.import_already_open",
                upload(society.maker, soundFile(society)),
                409,
            )
            val other = holder(society.tenant, MemberPermissions.IMPORT)
            assertCode(
                "member.import_not_author",
                act(other, id, "withdraw", version(id)),
                403,
            )
            assertCode("member.import_stale", act(society.maker, id, "withdraw", 7), 409)
            assertEquals(
                "WITHDRAWN",
                act(society.maker, id, "withdraw", version(id)).expect(200).text("status"),
            )
            // The job that was queued finds nothing to judge.
            validate(society, id)
            assertEquals(
                "WITHDRAWN",
                read(society.maker, "/$id").required("batch").text("status"),
            )
            assertEquals(1, read(society.maker, "?status=WITHDRAWN").required("items").size())
            assertEquals(2, audits(society, "member.import_withdraw"))
        }

        @Test
        fun `an author does not reject their own import, and the codes are asked for`() {
            val society = society()
            val both =
                holder(
                    society.tenant,
                    MemberPermissions.IMPORT,
                    MemberPermissions.IMPORT_APPROVE,
                )
            val id = upload(both, soundFile(society)).expect(201).text("id")
            validate(society, id)

            assertCode(
                "member.import_checker_is_author",
                act(both, id, "reject", version(id), "Mine"),
                403,
            )
            upload(society.checker, soundFile(society)).expect(403)
            act(society.maker, id, "reject", version(id), "Not mine to say").expect(403)
            val viewer = holder(society.tenant, MemberPermissions.VIEW)
            mvc.get("${ApiPaths.MEMBER_IMPORTS}/$id") { with(authentication(viewer)) }.expect(403)
            assertTrue(read(society.maker, "/$id").required("next_member_number").asLong() > 0)
        }

        private fun society(): Society {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val code =
                checkNotNull(dsl.fetchValue(BRANCH.BRANCH_CODE, BRANCH.ID.eq(branch)))
            return Society(
                tenant.id,
                code,
                holder(tenant.id, MemberPermissions.IMPORT),
                holder(tenant.id, MemberPermissions.IMPORT_APPROVE),
            )
        }

        private fun holder(
            organisation: UUID,
            vararg codes: String,
        ): AppPrincipalAuthenticationToken {
            val user = seedUser("import-holder")
            fixture.grantTenantPermissionsWithViews(organisation, user, *codes)
            return token(organisation, user, codes.toSet() + MemberPermissions.VIEW)
        }

        /** An individual, another and the group they sign for. */
        private fun soundFile(society: Society): String {
            val branch = society.branchCode
            val person = "INDIVIDUAL,ACTIVE,$branch,01-02-2020,"
            return """
                #MEMBER,the layout's note is ignored
                MEMBER,M-SECRET-1,$person,Zawadi,,Mollel,,31-01-1990
                MEMBER,M-SECRET-2,$person,Asha,,Juma,,15-03-1985
                MEMBER,M-SECRET-3,GROUP,ACTIVE,$branch,01-02-2021,,,,,Umoja Group
                IDENTIFIER,M-SECRET-1,NATIONAL_ID,$NATIONAL_ID
                IDENTIFIER,M-SECRET-1,PHONE,$PHONE
                SIGNATORY,M-SECRET-3,M-SECRET-1,CHAIRPERSON
                SIGNATORY,M-SECRET-3,M-SECRET-2,TREASURER
                """.trimIndent()
        }

        private fun upload(
            token: AppPrincipalAuthenticationToken,
            file: String,
        ): ResultActionsDsl =
            mvc.post(ApiPaths.MEMBER_IMPORTS) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType("text", "csv")
                content = file.toByteArray()
                with(authentication(token))
            }

        private fun act(
            token: AppPrincipalAuthenticationToken,
            id: String,
            act: String,
            version: Long,
            reason: String? = null,
        ): ResultActionsDsl =
            mvc.post("${ApiPaths.MEMBER_IMPORTS}/$id/$act") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                val why = reason?.let { ""","reason":"$it"""" }.orEmpty()
                content = """{"row_version":$version$why}"""
                with(authentication(token))
            }

        /** Runs the dry run now; the job's own run then finds nothing to do. */
        private fun validate(
            society: Society,
            id: String,
        ) = TenantDataScope.within(society.tenant) {
            dryRun.run(society.tenant, UUID.fromString(id))
        }

        private fun read(
            token: AppPrincipalAuthenticationToken,
            path: String,
        ) = mvc.get("${ApiPaths.MEMBER_IMPORTS}$path") { with(authentication(token)) }.expect(200)

        private fun getReport(
            token: AppPrincipalAuthenticationToken,
            id: String,
        ): ResultActionsDsl =
            mvc.get("${ApiPaths.MEMBER_IMPORTS}/$id/report") { with(authentication(token)) }

        private fun report(
            society: Society,
            id: String,
        ): String =
            getReport(society.checker, id)
                .andReturn()
                .response
                .contentAsString

        private fun assertCode(
            code: String,
            result: ResultActionsDsl,
            status: Int,
        ) {
            assertEquals(code, result.expect(status).text("code"))
        }

        private fun version(id: String): Long =
            checkNotNull(
                dsl.fetchValue(
                    MEMBER_IMPORT_BATCH.ROW_VERSION,
                    MEMBER_IMPORT_BATCH.ID.eq(UUID.fromString(id)),
                ),
            )

        private fun fileStatus(id: String): String =
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(MEMBER_IMPORT_BATCH)
                .join(STORED_OBJECT)
                .on(STORED_OBJECT.ID.eq(MEMBER_IMPORT_BATCH.STORED_OBJECT_ID))
                .where(MEMBER_IMPORT_BATCH.ID.eq(UUID.fromString(id)))
                .fetchSingle()
                .value1()!!

        private fun audits(
            society: Society,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant).and(AUDIT_EVENT.ACTION.eq(action)),
            )

        /** No value of the file in the report, the audit log, the outbox, the jobs or the batch. */
        private fun assertNothingRepeated(
            society: Society,
            report: String,
        ) {
            val stored =
                listOf(
                    "SELECT to_jsonb(t)::text FROM public.audit_event t " +
                        "WHERE t.organisation_id = ?",
                    "SELECT to_jsonb(t)::text FROM public.member_import_batch t " +
                        "WHERE t.organisation_id = ?",
                ).flatMap {
                    dsl.fetch(it, society.tenant).map { row ->
                        row.get(0, String::class.java)
                    }
                } +
                    listOf("platform_runtime.outbox_record", "platform_runtime.jobrunr_jobs")
                        .flatMap { table ->
                            dsl
                                .fetch("SELECT to_jsonb(t)::text FROM $table t")
                                .map { it.get(0, String::class.java) }
                        }
            val all = (stored + report).joinToString("\n")
            listOf(NATIONAL_ID, PHONE, "M-SECRET", "Zawadi", "Umoja", "NOWHERE").forEach {
                assertFalse(it in all, "$it is repeated")
            }
        }

        private companion object {
            const val NATIONAL_ID = "19900131998877"
            const val PHONE = "+255712999888"
        }
    }
