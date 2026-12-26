package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_CONSENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_IMPORT_BATCH
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.adapter.inbound.jobrunr.ApplyMemberImportJobRequest
import com.finaxis.platform.member.adapter.inbound.jobrunr.ApplyMemberImportJobRequestHandler
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberRegisterEraser
import com.finaxis.platform.member.application.dormancy.MemberDormancyStore
import com.finaxis.platform.member.application.imports.MemberImportDryRun
import com.finaxis.platform.member.application.privacy.MemberExportStore
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.Table
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of approving and applying a legacy member import (#549). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension::class)
class MemberImportApplyIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var dryRun: MemberImportDryRun

        @Autowired private lateinit var job: ApplyMemberImportJobRequestHandler

        @Autowired private lateinit var dormancy: MemberDormancyStore

        @Autowired private lateinit var recipients: RecipientDirectory

        @Autowired private lateinit var exports: MemberExportStore

        @Autowired private lateinit var eraser: JooqMemberRegisterEraser

        @Autowired private lateinit var database: SharedTestContainers.IsolatedPostgresDatabase

        private class Society(
            val tenant: UUID,
            val branch: UUID,
            val branchCode: String,
            val maker: AppPrincipalAuthenticationToken,
            val checker: AppPrincipalAuthenticationToken,
        )

        @Test
        fun `an approved file is applied once, with each member as the file states them`() {
            val society = society()
            val employer = employer(society, "ACME")
            val id = pending(society, soundFile(society))

            val approved = act(society.checker, id, "approve", version(id)).expect(200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals(0, count(society, MEMBER))
            apply(society, id)
            val counter = counter(society)
            // A retried or duplicated job changes nothing.
            apply(society, id)
            assertEquals(counter, counter(society))

            val batch = read(society.checker, "/$id").required("batch")
            assertEquals("APPLIED", batch.text("status"), batch.toString())
            assertEquals(listOf(society.maker.userId(), society.checker.userId()), batch.people())
            assertNotNull(batch.required("applied_at").asString())
            assertEquals(5, count(society, MEMBER))
            val active = member(society, "M-SECRET-1")
            assertEquals("ACTIVE", active.status)
            assertEquals(LocalDate.of(2020, 2, 1), active.admittedOn)
            assertEquals(UUID.fromString(id), active.importBatchId)
            assertEquals(society.maker.userId(), active.createdBy)
            assertNull(active.submittedBy)
            assertEquals("DORMANT", member(society, "M-SECRET-4").status)
            val exited = member(society, "M-SECRET-5")
            assertEquals("EXITED", exited.status)
            assertEquals(LocalDate.of(2024, 3, 31), exited.exitedOn)

            assertTrue(live(active.id!!).all { it })
            assertTrue(live(exited.id!!).none { it })
            assertEquals(1, count(society, MEMBER_RELATED_PARTY))
            assertEquals(2, count(society, MEMBER_SIGNATORY))
            assertEquals("ANY_TWO", member(society, "M-SECRET-3").mandateRule)
            val employment =
                dsl.fetchSingle(MEMBER_EMPLOYMENT, MEMBER_EMPLOYMENT.MEMBER_ID.eq(active.id))
            assertEquals(employer, employment.employerId)
            assertNull(employment.endedAt)
            val consent =
                dsl.fetchSingle(MEMBER_CONSENT, MEMBER_CONSENT.ORGANISATION_ID.eq(society.tenant))
            assertEquals(active.id, consent.memberId)
            assertEquals(LocalDate.of(2019, 5, 4), consent.givenOn)

            val due =
                dsl
                    .select(KYC_REVIEW.MEMBER_ID, KYC_REVIEW.DUE_ON)
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.ORGANISATION_ID.eq(society.tenant))
                    .fetchMap(KYC_REVIEW.MEMBER_ID, KYC_REVIEW.DUE_ON)
            assertEquals(4, due.size)
            assertFalse(exited.id in due)
            val today = businessDate(society)
            due.values.forEach {
                assertTrue(it!! >= today.plusDays(90) && it <= today.plusDays(90 + 366), "$it")
            }
            assertDormancyClockStartsToday(society, active.id!!)
            assertTrue(fileStatus(id) != "STORED")
            assertEquals(1, audits(society, "member.import_approve"))
            assertEquals(1, audits(society, "member.import_apply"))
            assertNothingRepeated(society)
        }

        /** The dormancy clock starts at the import, not on the joining date in the file. */
        private fun assertDormancyClockStartsToday(
            society: Society,
            memberId: UUID,
        ) {
            assertEquals(5, count(society, MEMBER_TRANSITION_LOG))
            assertEquals(
                mapOf(memberId to businessDate(society)),
                dormancy.lastBecameActive(society.tenant, setOf(memberId)),
            )
            val metadata =
                dsl
                    .select(MEMBER_TRANSITION_LOG.METADATA_JSONB)
                    .from(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(memberId))
                    .fetchSingle()
                    .value1()
            assertTrue("\"businessDate\"" in checkNotNull(metadata).data())
        }

        @Test
        fun `a failure at the last step leaves no member, and the job can run again`() {
            val society = society()
            employer(society, "ACME")
            val id = pending(society, soundFile(society))
            act(society.checker, id, "approve", version(id)).expect(200)
            val counter = counter(society)
            val block = "t_block_${society.tenant.toString().replace("-", "")}"
            database.ownerDsl.execute(
                "ALTER TABLE public.kyc_review ADD CONSTRAINT $block " +
                    "CHECK (organisation_id <> '${society.tenant}') NOT VALID",
            )
            try {
                assertFailsWith<Exception> { apply(society, id) }
            } finally {
                database.ownerDsl.execute("ALTER TABLE public.kyc_review DROP CONSTRAINT $block")
            }

            listOf<Table<*>>(
                MEMBER,
                MEMBER_IDENTIFIER,
                MEMBER_CONSENT,
                MEMBER_EMPLOYMENT,
                MEMBER_TRANSITION_LOG,
            ).forEach { assertEquals(0, count(society, it), it.name) }
            assertEquals(counter, counter(society))
            assertEquals("APPROVED", status(id))
            assertEquals("STORED", fileStatus(id))

            apply(society, id)

            assertEquals("APPLIED", status(id))
            assertEquals(5, count(society, MEMBER))
        }

        @Test
        fun `a file that no longer passes fails at apply and writes nothing`() {
            val society = society()
            employer(society, "ACME")
            val id = pending(society, soundFile(society))
            act(society.checker, id, "approve", version(id)).expect(200)
            database.ownerDsl
                .update(BRANCH)
                .set(BRANCH.STATUS, "SUSPENDED")
                .where(BRANCH.ID.eq(society.branch))
                .execute()

            apply(society, id)

            val batch = read(society.checker, "/$id").required("batch")
            assertEquals("FAILED", batch.text("status"))
            assertEquals("validation_failed", batch.text("failure_code"))
            assertTrue("ERROR,branch_not_active" in report(society, id))
            assertEquals(0, count(society, MEMBER))
            assertTrue(fileStatus(id) != "STORED")
            assertEquals(1, audits(society, "member.import_apply"))
            assertNothingRepeated(society)
        }

        @Test
        fun `the author approves only with the switch off, and may take an approval back`() {
            val society = society()
            employer(society, "ACME")
            val both =
                holder(
                    society.tenant,
                    MemberPermissions.IMPORT,
                    MemberPermissions.IMPORT_APPROVE,
                )
            val id = pending(society, soundFile(society), both)

            assertEquals(
                "member.import_checker_is_author",
                act(both, id, "approve", version(id)).expect(403).text("code"),
            )
            act(society.maker, id, "approve", version(id)).expect(403)
            assertEquals(
                "member.import_stale",
                act(society.checker, id, "approve", 99).expect(409).text("code"),
            )
            switchOff(society.tenant)
            act(both, id, "approve", version(id)).expect(200)
            assertEquals(
                1,
                dsl.fetchCount(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID
                        .eq(society.tenant)
                        .and(AUDIT_EVENT.ACTION.eq("member.import_approve"))
                        .and(
                            AUDIT_EVENT.METADATA_JSONB
                                .cast(
                                    String::class.java,
                                ).like("%selfApproved%"),
                        ),
                ),
            )
            assertEquals(
                "member.import_not_open",
                act(society.checker, id, "approve", version(id)).expect(409).text("code"),
            )

            assertEquals(
                "WITHDRAWN",
                act(both, id, "withdraw", version(id)).expect(200).text("status"),
            )
            apply(society, id)
            assertEquals("WITHDRAWN", status(id))
            assertEquals(0, count(society, MEMBER))
            upload(both, soundFile(society)).expect(201)
        }

        @Test
        fun `what the register already holds is refused at the dry run`() {
            val society = society()
            employer(society, "ACME")
            employer(society, "GONE", "INACTIVE")
            val first = pending(society, soundFile(society))
            act(society.checker, first, "approve", version(first)).expect(200)
            apply(society, first)

            val branch = society.branchCode
            val person = "INDIVIDUAL,ACTIVE,$branch,01-02-2020,"
            val file =
                """
                MEMBER,M-SECRET-1,$person,Zawadi,,Mollel
                MEMBER,N-1,$person,Neema,,Kiba
                MEMBER,N-2,$person,Baraka,,Kiba
                MEMBER,999999999999,$person,Imani,,Kiba
                MEMBER,N-3,GROUP,ACTIVE,$branch,01-02-2021,,,,,Umoja Group
                IDENTIFIER,N-1,NATIONAL_ID,$NATIONAL_ID
                EMPLOYMENT,N-1,ACME,PAY-SECRET-1,01-01-2021
                EMPLOYMENT,N-2,ACME,PAY-SECRET-9,01-01-2021
                EMPLOYMENT,999999999999,ACME,PAY-SECRET-9,01-01-2022
                EMPLOYMENT,N-2,NOBODY,,01-01-2021
                EMPLOYMENT,N-2,GONE,,01-01-2021
                SIGNATORY,N-3,M-SECRET-3,CHAIRPERSON
                SIGNATORY,N-3,NO-SUCH-1,TREASURER
                """.trimIndent()
            val id = upload(society.maker, file).expect(201).text("id")
            validate(society, id)

            assertEquals("INVALID", status(id))
            val report = report(society, id)
            listOf(
                "member_number_taken",
                "member_number_exhausts_counter",
                "identifier_already_held",
                "payroll_number_taken",
                "employer_unknown",
                "employer_not_active",
                "signatory_not_eligible",
            ).forEach { assertTrue("ERROR,$it" in report, "$it\n$report") }
            assertNothingRepeated(society)
        }

        @Test
        fun `a payroll number is one employment's`() {
            val society = society()
            employer(society, "ACME")
            val first = pending(society, soundFile(society))
            act(society.checker, first, "approve", version(first)).expect(200)
            apply(society, first)

            val person = "INDIVIDUAL,ACTIVE,${society.branchCode},01-02-2020,"
            val file =
                """
                MEMBER,N-1,$person,Neema,,Kiba
                EMPLOYMENT,N-1,ACME,PAY-SECRET-1,01-01-2022
                """.trimIndent()
            val id = upload(society.maker, file).expect(201).text("id")
            validate(society, id)

            assertTrue("ERROR,payroll_number_taken" in report(society, id))
        }

        @Test
        fun `a member imported as dead is never messaged, and nothing of them is logged`(
            output: CapturedOutput,
        ) {
            val society = society()
            val id = pending(society, exitedFile(society))
            act(society.checker, id, "approve", version(id)).expect(200)

            apply(society, id)

            assertEquals("APPLIED", status(id), report(society, id))
            val reasons =
                mapOf(
                    "004101" to "DECEASED",
                    "004102" to "VOLUNTARY",
                    "004103" to "EXPELLED",
                    "004104" to null,
                )
            reasons.forEach { (number, reason) ->
                val row = member(society, number)
                assertEquals(reason, row.importedExitReason, number)
                val recipient = recipient(society, row.id!!)
                if (reason == "DECEASED") {
                    assertNull(recipient)
                } else {
                    assertEquals(PHONE.dropLast(1) + number.last(), recipient?.phoneNumber, number)
                }
            }
            // Numeric legacy numbers in the tenant's format are kept, and the counter moves past.
            assertEquals(4104L, batchValue(id, MEMBER_IMPORT_BATCH.HIGHEST_LEGACY_NUMBER))
            assertEquals(4105L, counter(society))
            assertReasonIsExportedAndErased(society, member(society, "004101").id!!)
            listOf("Zawadi", "Mollel", "1990013199887", "25571299988").forEach {
                assertFalse(it in output.all, "$it is logged")
            }
        }

        private fun assertReasonIsExportedAndErased(
            society: Society,
            memberId: UUID,
        ) = TenantDataScope.within(society.tenant) {
            assertEquals(
                "DECEASED",
                exports.records(society.tenant, memberId).facts.importedExitReason,
            )
            eraser.erase(society.tenant, memberId, society.checker.userId())
            assertNull(
                dsl.fetchSingle(MEMBER, MEMBER.ID.eq(memberId)).importedExitReason,
            )
        }

        private fun recipient(
            society: Society,
            memberId: UUID,
        ) = recipients.resolve(
            RecipientQuery(
                society.tenant,
                RecipientKind.MEMBER,
                memberId,
                MemberEvents.EXITED,
                null,
            ),
        )

        /** Four members who left, each with a phone number, their legacy numbers all digits. */
        private fun exitedFile(society: Society): String {
            val exited = "INDIVIDUAL,EXITED,${society.branchCode},01-02-2018,31-03-2024"
            return listOf("DECEASED", "VOLUNTARY", "EXPELLED", "")
                .withIndex()
                .joinToString("\n") { (index, reason) ->
                    val n = index + 1
                    "MEMBER,00410$n,$exited,Zawadi,,Mollel${",".repeat(12)}$reason\n" +
                        "IDENTIFIER,00410$n,NATIONAL_ID,1990013199887$n\n" +
                        "IDENTIFIER,00410$n,PHONE,${PHONE.dropLast(1)}$n"
                }
        }

        private fun society(): Society {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val code =
                checkNotNull(dsl.fetchValue(BRANCH.BRANCH_CODE, BRANCH.ID.eq(branch)))
            return Society(
                tenant.id,
                branch,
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

        private fun AppPrincipalAuthenticationToken.userId(): UUID = principal.userId

        private fun employer(
            society: Society,
            code: String,
            status: String = "ACTIVE",
        ): UUID {
            val proposer = seedUser("employer-maker")
            val now = OffsetDateTime.now()
            return dsl
                .insertInto(EMPLOYER)
                .set(EMPLOYER.ORGANISATION_ID, society.tenant)
                .set(EMPLOYER.CODE, code)
                .set(EMPLOYER.NAME, "Employer $code")
                .set(EMPLOYER.STATUS, status)
                .set(EMPLOYER.PROPOSED_BY, proposer)
                .set(EMPLOYER.DECIDED_BY, seedUser("employer-checker"))
                .set(EMPLOYER.DECIDED_AT, now)
                .set(EMPLOYER.CREATED_AT, now)
                .set(EMPLOYER.UPDATED_AT, now)
                .returning(EMPLOYER.ID)
                .fetchSingle()
                .id!!
        }

        private fun switchOff(organisation: UUID) {
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
                .set(ORGANISATION_SETTING.SETTING_KEY, "require_maker_checker_for_member_import")
                .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"false\""))
                .set(ORGANISATION_SETTING.VALUE_TYPE, "BOOLEAN")
                .set(ORGANISATION_SETTING.EFFECTIVE_FROM, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.CREATED_AT, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.UPDATED_AT, OffsetDateTime.now())
                .execute()
        }

        /**
         * Two individuals, the group they sign for, a dormant member and one who left.
         */
        private fun soundFile(society: Society): String {
            val branch = society.branchCode
            val joined = "$branch,01-02-2020,"
            return """
                MEMBER,M-SECRET-1,INDIVIDUAL,ACTIVE,$joined,Zawadi,,Mollel,,31-01-1990,,,,,,,,04-05-2019,SIGNED_FORM
                MEMBER,M-SECRET-2,INDIVIDUAL,ACTIVE,$joined,Asha,,Juma,,15-03-1985
                MEMBER,M-SECRET-3,GROUP,ACTIVE,$joined,,,,Umoja Group,,,,,,,,ANY_TWO
                MEMBER,M-SECRET-4,INDIVIDUAL,DORMANT,$joined,Neema,,Kiba
                MEMBER,M-SECRET-5,INDIVIDUAL,EXITED,$branch,01-02-2018,31-03-2024,Juma,,Said
                IDENTIFIER,M-SECRET-1,NATIONAL_ID,$NATIONAL_ID
                IDENTIFIER,M-SECRET-1,PHONE,$PHONE
                IDENTIFIER,M-SECRET-5,NATIONAL_ID,19700101000001
                ADDRESS,M-SECRET-1,PHYSICAL,Plot 17 Kibo Road,,Arusha,,,TZ
                RELATED_PARTY,M-SECRET-1,NEXT_OF_KIN,Rehema Mollel,Sister
                EMPLOYMENT,M-SECRET-1,ACME,PAY-SECRET-1,01-01-2021
                SIGNATORY,M-SECRET-3,M-SECRET-1,CHAIRPERSON
                SIGNATORY,M-SECRET-3,M-SECRET-2,TREASURER
                """.trimIndent()
        }

        private fun pending(
            society: Society,
            file: String,
            maker: AppPrincipalAuthenticationToken = society.maker,
        ): String {
            val id = upload(maker, file).expect(201).text("id")
            validate(society, id)
            assertEquals("PENDING", status(id), report(society, id))
            return id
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
        ): ResultActionsDsl =
            mvc.post("${ApiPaths.MEMBER_IMPORTS}/$id/$act") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"row_version":$version}"""
                with(authentication(token))
            }

        private fun validate(
            society: Society,
            id: String,
        ) = TenantDataScope.within(society.tenant) {
            dryRun.run(society.tenant, UUID.fromString(id))
        }

        private fun apply(
            society: Society,
            id: String,
        ) = job.run(ApplyMemberImportJobRequest(society.tenant, UUID.fromString(id)))

        private fun read(
            token: AppPrincipalAuthenticationToken,
            path: String,
        ) = mvc.get("${ApiPaths.MEMBER_IMPORTS}$path") { with(authentication(token)) }.expect(200)

        private fun report(
            society: Society,
            id: String,
        ): String =
            mvc
                .get("${ApiPaths.MEMBER_IMPORTS}/$id/report") {
                    with(authentication(society.checker))
                }.andReturn()
                .response
                .contentAsString

        private fun <T> batchValue(
            id: String,
            field: org.jooq.TableField<*, T>,
        ): T =
            checkNotNull(
                dsl.fetchValue(field, MEMBER_IMPORT_BATCH.ID.eq(UUID.fromString(id))),
            )

        private fun version(id: String): Long = batchValue(id, MEMBER_IMPORT_BATCH.ROW_VERSION)!!

        private fun status(id: String): String = batchValue(id, MEMBER_IMPORT_BATCH.STATUS)!!

        private fun fileStatus(id: String): String =
            checkNotNull(
                dsl.fetchValue(
                    "SELECT o.status FROM public.member_import_batch b " +
                        "JOIN public.stored_object o ON o.id = b.stored_object_id WHERE b.id = ?",
                    UUID.fromString(id),
                ),
            ).toString()

        private fun count(
            society: Society,
            table: Table<*>,
        ): Int =
            dsl.fetchCount(
                table,
                table.field("organisation_id", UUID::class.java)!!.eq(society.tenant),
            )

        private fun member(
            society: Society,
            number: String,
        ) = dsl.fetchSingle(
            MEMBER,
            MEMBER.ORGANISATION_ID.eq(society.tenant).and(MEMBER.MEMBER_NUMBER.eq(number)),
        )

        private fun live(member: UUID): List<Boolean> =
            dsl
                .fetch(MEMBER_IDENTIFIER, MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .map { it.isLive!! }

        private fun counter(society: Society): Long =
            checkNotNull(
                dsl.fetchValue(
                    REFERENCE_SEQUENCE.NEXT_VALUE,
                    REFERENCE_SEQUENCE.ORGANISATION_ID
                        .eq(society.tenant)
                        .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("SACCO_MEMBER")),
                ),
            )

        private fun businessDate(society: Society): LocalDate =
            checkNotNull(
                dsl.fetchValue(
                    BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                    BUSINESS_DATE.ORGANISATION_ID.eq(society.tenant),
                ),
            )

        private fun audits(
            society: Society,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant).and(AUDIT_EVENT.ACTION.eq(action)),
            )

        /** No value of the file in the audit log, the change log, the outbox, jobs or batch. */
        private fun assertNothingRepeated(society: Society) {
            val stored =
                listOf("audit_event", "member_import_batch", "configuration_change")
                    .flatMap { table ->
                        dsl
                            .fetch(
                                "SELECT to_jsonb(t)::text FROM public.$table t " +
                                    "WHERE t.organisation_id = ?",
                                society.tenant,
                            ).map { it.get(0, String::class.java) }
                    } +
                    listOf("platform_runtime.outbox_record", "platform_runtime.jobrunr_jobs")
                        .flatMap { table ->
                            dsl
                                .fetch("SELECT to_jsonb(t)::text FROM $table t")
                                .map { it.get(0, String::class.java) }
                        }
            val all = stored.joinToString("\n")
            listOf(NATIONAL_ID, PHONE, "M-SECRET", "Zawadi", "Umoja", "PAY-SECRET", "Rehema")
                .forEach { assertFalse(it in all, "$it is repeated") }
        }

        private companion object {
            const val NATIONAL_ID = "19900131998877"
            const val PHONE = "+255712999888"
        }
    }
