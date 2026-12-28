package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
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
import org.springframework.test.web.servlet.patch
import tools.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of the member application (#543, ADR 0062 W2): what submission asks, the
 * second person at every step, what a return, rejection and withdrawal give up, and that no
 * permanent record holds a name, number or reason.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberApplicationApiIntegrationTests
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
        fun `an individual goes from draft to approved under Tanzanian rules`() {
            approvedUnder(tanzania)
        }

        @Test
        fun `an individual goes from draft to approved under Kenyan rules`() {
            approvedUnder(kenya)
        }

        private fun approvedUnder(rules: Rules) {
            val society = society(rules)
            val member = complete(society)

            assertEquals(emptyList(), readiness(society, member))
            val submitted = submit(society, member).expect(200)
            assertEquals(setOf("id", "status", "row_version"), submitted.fields())
            assertEquals("SUBMITTED", submitted.text("status"))
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            // Whoever verified may approve (decision 4).
            val grant = seedUser("member-both")
            fixture.grantTenantPermissionsWithViews(
                society.tenant.id,
                grant,
                MemberPermissions.APPROVE,
            )
            val checker = token(society.tenant.id, grant, setOf(MemberPermissions.APPROVE, VIEW))
            assertEquals("APPROVED", act(checker, member, "approve").expect(200).text("status"))

            val row = member(member)
            assertNull(row.memberNumber)
            assertNull(row.admittedOn)
            assertNotNull(row.submittedAt)
            val read = read(society.officer, "$member")
            assertEquals(
                society.maker.principal.userId
                    .toString(),
                read.text("created_by"),
            )
            assertEquals(
                society.maker.principal.userId
                    .toString(),
                read.text("submitted_by"),
            )
            assertEquals(grant.toString(), read.text("decided_by"))
            assertEquals(listOf(society.maker.principal.userId, grant), read.people())
            assertTrue(liveIdentifiers(member) > 0)
            assertNotNull(bylawVersionOnSubmitLog(member))
            val history = read(society.officer, "$member/transitions").required("items").toList()
            assertEquals(
                listOf("APPROVE", "VERIFY", "SUBMIT"),
                history.map { it.text("transition") },
            )
            history.forEach { assertEquals("${it.people().single()}", it.text("actor_id")) }
            listOf("member.submit", "member.complete_verification", "member.approve").forEach {
                assertEquals(1, audits(society.tenant.id, it), it)
            }
            listOf("submitted", "approved").forEach {
                assertTrue(queued("member.application.$it", member), it)
            }
        }

        @Test
        fun `submission names what is missing, first the first, and readiness lists all of it`() {
            val society = society(fee = "500")
            val member = draft(society)
            val missing =
                listOf(
                    "member.date_of_birth_required",
                    "member.address_required",
                    "member.gender_required",
                    "member.marital_status_required",
                    "member.occupation_required",
                    "member.identity_identifier_required",
                    "member.tax_identifier_required",
                    "member.document_required",
                    "member.document_required",
                    "member.payment_proof_required",
                    "member.next_of_kin_required",
                    "member.consent_required",
                )
            assertEquals(missing, readiness(society, member))
            val options = read(society.maker, "capture-options")
            assertTrue(options.required("member_types").toList().isNotEmpty())
            assertEquals("en", options.text("default_language"))

            details(society, member)
            assertRefused(society, member, "member.identity_identifier_required")
            identifiers(society, member, "NATIONAL_ID" to "19900131AB")
            assertRefused(society, member, "member.tax_identifier_required")
            identifiers(
                society,
                member,
                "NATIONAL_ID" to "19900131AB",
                "TAX_ID" to "A19900131AB",
            )
            assertEquals(listOf("NO_PHONE"), warnings(society, member))
            listOf("PHOTO", "ID_SCAN").forEach {
                assertRefused(society, member, "member.document_required")
                assertEquals(it, violatedField(submit(society, member).expect(422)))
                document(society, member, it)
            }
            // The pack lists the proof of payment too; it is asked for by the fee, not the pack.
            assertRefused(society, member, "member.payment_proof_required")
            val proof = document(society, member, "PROOF_OF_PAYMENT")
            assertRefused(society, member, "member.payment_reference_required")
            mockMvc
                .patch("${ApiPaths.MEMBERS}/$member/documents/$proof") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"row_version":${version(member)},"payment_reference":"MPESA-1"}"""
                    with(authentication(society.maker))
                }.expect(200)
            assertRefused(society, member, "member.next_of_kin_required")
            nextOfKin(society, member)
            assertRefused(society, member, "member.consent_required")
            consentToProcessing(society, member)
            submit(society, member).expect(200)
            assertEquals("SUBMITTED", status(member))
        }

        @Test
        fun `a Tanzanian application is refused without a tax number`() {
            val society = society(tanzania)
            val member = complete(society)
            identifiers(society, member, "NATIONAL_ID" to "19900131AB", "PHONE" to tanzania.phone)

            assertRefused(society, member, "member.tax_identifier_required")
            assertEquals("DRAFT", status(member))
        }

        @Test
        fun `a Tanzanian application is refused when a passport is its only identity`() {
            val society = society(tanzania)
            val member = complete(society)
            identifiers(
                society,
                member,
                "PASSPORT" to "AB123456",
                "TAX_ID" to "A19900131AB",
                "PHONE" to tanzania.phone,
            )

            assertRefused(society, member, "member.identity_identifier_required")
            assertEquals("NATIONAL_ID", violatedField(submit(society, member).expect(422)))
            assertEquals("DRAFT", status(member))
        }

        @Test
        fun `nominee shares that total 99_99 are refused at submission`() {
            val society = society()
            val member = complete(society)
            amend(
                society.maker,
                "$member/related-parties",
                """{"row_version":${version(member)},"related_parties":[
                    {"relation_kind":"NEXT_OF_KIN","full_name":"Neema Kin",
                    "relationship":"Sister"},${nominee("Amani", "50.00")},
                    ${nominee("Baraka", "49.99")}]}""",
            ).expect(200)

            assertRefused(society, member, "member.allocation_incomplete")
            assertEquals("DRAFT", status(member))
        }

        private fun nominee(
            name: String,
            percent: String,
        ) = """{"relation_kind":"NOMINEE","full_name":"$name Nominee","relationship":"Child",
            "contact":"0712000111","allocation_percent":"$percent","date_of_birth":"31-01-1990",
            "identification_type":"NATIONAL_ID","identification_number":"1990-0131 $name"}"""

        @Test
        fun `without the pack's KYC keys nothing is submitted`() {
            // The seeded packs hold no KYC key; a tenant bound to one of them cannot submit.
            val bare = society(kycKeys = false)
            val member = complete(bare)

            assertEquals(MISSING_VALUE, submit(bare, member).expect(409).text("code"))
            val blocked =
                read(bare.maker, "$member/readiness").required("blocked_by").toList()
            assertEquals(listOf(MISSING_VALUE), blocked.map { it.asString() })
            assertEquals("DRAFT", status(member))
        }

        @Test
        fun `two members with one identity number cannot both be submitted`() {
            val society = society()
            val first = complete(society, "19900131AB")
            val second = complete(society, "19900131AB")
            val results = together(society, listOf(first, second))

            assertEquals(listOf(200, 409), results.map { it.first }.sorted())
            val lost = results.indexOfFirst { it.first == 409 }
            val holder = listOf(first, second)[1 - lost]
            val refused = results[lost].second
            assertTrue("member.identifier_duplicate" in refused, refused)
            val named = violatedField(apiJsonCodec.mapper.readTree(refused))
            assertTrue(named in setOf("NATIONAL_ID", "PHONE"), refused)
            assertFalse("712000111" in refused)
            assertFalse(holder.toString() in refused, "the holder of the number is not named")
            assertFalse("19900131" in refused)
            assertEquals(1, denials(society, "member.submit"))
        }

        @Test
        fun `a returned application is amended, submitted and checked again`() {
            val society = society()
            val member = underReview(society)
            act(society.approver, member, "return", "Check the spelling").expect(200)

            assertEquals("DRAFT", status(member))
            assertEquals(0, liveIdentifiers(member))
            assertEquals(setOf("UNVERIFIED"), verificationStates(member))
            val read = read(society.officer, "$member")
            assertEquals("Check the spelling", read.text("status_reason"))
            val history = read(society.officer, "$member/transitions").required("items").toList()
            assertEquals("Check the spelling", history.first().text("reason"))

            submit(society, member).expect(200)
            // The reason stays on the row but is past once the application moved on.
            assertTrue(
                read(society.officer, "$member").path("status_reason").let {
                    it.isNull ||
                        it.isMissingNode
                },
            )
            assertEquals(
                "member.identifier_not_verified",
                act(society.verifier, member, "complete-verification").expect(422).text("code"),
            )
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            assertTrue(queued("member.application.returned", member))

            // Every entry keeps its own reason: the later one does not replace the earlier.
            act(society.approver, member, "withdraw", "Moved away").expect(200)
            val reasons =
                read(society.officer, "$member/transitions")
                    .required("items")
                    .values()
                    .filter { !it.path("reason").isNull && !it.path("reason").isMissingNode }
                    .map { it.text("transition") to it.text("reason") }
            assertEquals(
                listOf(
                    "WITHDRAW_APPROVED" to "Moved away",
                    "RETURN" to "Check the spelling",
                ),
                reasons,
            )
        }

        @Test
        fun `rejecting and withdrawing free the identity number`() {
            val society = society()
            val rejected = underReview(society, "19900131AB")
            act(society.approver, rejected, "reject", "Not eligible").expect(200)
            assertEquals("REJECTED", status(rejected))
            assertEquals(0, liveIdentifiers(rejected))
            assertNull(member(rejected).memberNumber)
            assertTrue(queued("member.application.rejected", rejected))

            val withdrawn = underReview(society, "19900131AB")
            act(society.approver, withdrawn, "approve").expect(200)
            act(society.approver, withdrawn, "withdraw", "Applicant left").expect(200)
            assertEquals("WITHDRAWN", status(withdrawn))
            assertEquals(0, liveIdentifiers(withdrawn))
            assertEquals(1, audits(society.tenant.id, "member.withdraw"))

            // The number is free again, and the author gives up a draft of their own.
            val third = complete(society, "19900131AB")
            submit(society, third).expect(200)
            val given = draft(society)
            act(society.maker, given, "withdraw", "Duplicate").expect(200)
            assertEquals(2, audits(society.tenant.id, "member.withdraw"))
            val history = read(society.officer, "$given/transitions").required("items").toList()
            assertEquals("WITHDRAW", history.first().text("transition"))
        }

        @Test
        fun `whoever captured or submitted decides nothing about it`() {
            val society = society()
            // Before the author's first request: what a user may do is cached.
            val author = society.maker.principal.userId
            fixture.grantTenantPermissionsWithViews(
                society.tenant.id,
                author,
                MemberPermissions.IDENTITY_VERIFY,
                MemberPermissions.APPROVE,
            )
            val member = complete(society)
            submit(society, member).expect(200)
            val insider =
                token(
                    society.tenant.id,
                    author,
                    setOf(MemberPermissions.IDENTITY_VERIFY, MemberPermissions.APPROVE, VIEW),
                )

            assertEquals(
                "member.verifier_is_maker",
                act(insider, member, "complete-verification").expect(403).text("code"),
            )
            listOf("return", "reject").forEach {
                assertEquals(
                    "member.checker_is_maker",
                    act(insider, member, it, "Mine").expect(403).text("code"),
                    it,
                )
            }
            assertEquals(
                "member.checker_is_maker",
                act(insider, member, "approve").expect(403).text("code"),
            )
            assertEquals("SUBMITTED", status(member))
            listOf("complete_verification", "return", "reject", "approve").forEach {
                assertEquals(1, denials(society, "member.$it"), it)
            }
        }

        @Test
        fun `an act is refused at another branch and in the wrong state`() {
            val society = society()
            val member = complete(society)
            val elsewhere = seedUser("member-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                MemberPermissions.APPROVE,
            )
            val remote =
                token(society.tenant.id, elsewhere, setOf(MemberPermissions.APPROVE, VIEW))

            act(remote, member, "withdraw", "No").expect(403)
            act(remote, uuidV7(), "approve", attempt = Attempt(0)).expect(403)
            assertEquals(
                "member.not_under_review",
                act(society.approver, member, "approve").expect(409).text("code"),
            )
            assertEquals(
                "member.not_returnable",
                act(society.approver, member, "return", "No").expect(409).text("code"),
            )
            assertEquals(
                "member.stale",
                act(society.maker, member, "submit", attempt = Attempt(99))
                    .expect(409)
                    .text("code"),
            )
            submit(society, member).expect(200)
            assertEquals(
                "member.not_withdrawable",
                act(society.approver, member, "withdraw", "No").expect(409).text("code"),
            )
            assertEquals("member.not_draft", submit(society, member).expect(409).text("code"))
            get(society.maker, "${ApiPaths.MEMBERS}/$member/readiness").expect(409)
        }

        @Test
        fun `a replayed submission happens once`() {
            val society = society()
            val member = complete(society)
            val attempt = Attempt(version(member))

            val first = act(society.maker, member, "submit", attempt = attempt)
            val replay = act(society.maker, member, "submit", attempt = attempt)

            assertEquals(first.expect(200), replay.expect(200))
            assertEquals(1, audits(society.tenant.id, "member.submit"))
        }

        @Test
        fun `no permanent record or queued message holds a name, number or reason`() {
            val society = society()
            val member = underReview(society, "19900131QX")
            act(society.approver, member, "return", "PLANTEDREASON").expect(200)
            submit(society, member).expect(200)
            verifyAll(society, member, nationalId = "19900131QX")
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "reject", "PLANTEDREASON").expect(200)

            val organisation = society.tenant.id
            val records =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
                    .fetch()
                    .formatCSV() +
                    dsl
                        .selectFrom(CONFIGURATION_CHANGE)
                        .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisation))
                        .fetch()
                        .formatCSV() +
                    dsl
                        .selectFrom(MEMBER_TRANSITION_LOG)
                        .where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(organisation))
                        .fetch()
                        .formatCSV() +
                    dsl.fetch("SELECT * FROM outbox_record").formatCSV() +
                    dsl.fetch("SELECT * FROM notification_dispatch").formatCSV()
            listOf("PLANTEDREASON", "19900131QX", "Zawadi", "712000111").forEach {
                assertFalse(it in records, it)
            }
        }

        /** Submits every member of [members] at once, and returns each status and body. */
        private fun together(
            society: Society,
            members: List<UUID>,
        ): List<Pair<Int, String>> {
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(members.size)
            return try {
                val futures =
                    members.map { member ->
                        val attempt = Attempt(version(member))
                        pool.submit(
                            Callable {
                                start.await()
                                outcome(society, member, attempt)
                            },
                        )
                    }
                start.countDown()
                futures.map { it.get(WAIT, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        }

        private fun outcome(
            society: Society,
            member: UUID,
            attempt: Attempt,
        ): Pair<Int, String> {
            val response =
                act(society.maker, member, "submit", attempt = attempt).andReturn().response
            return response.status to response.contentAsString
        }

        private fun assertRefused(
            society: Society,
            member: UUID,
            code: String,
        ) {
            assertEquals(code, submit(society, member).expect(422).text("code"))
            assertEquals(code, readiness(society, member).first())
        }

        private fun violatedField(problem: JsonNode): String =
            problem.required("violations").get(0).text("field")

        private fun warnings(
            society: Society,
            member: UUID,
        ): List<String> =
            read(society.maker, "$member/readiness")
                .required("warnings")
                .toList()
                .map { it.asString() }

        private fun verificationStates(member: UUID): Set<String> =
            dsl
                .select(MEMBER_IDENTIFIER.VERIFICATION_STATUS)
                .from(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.`in`("NATIONAL_ID", "TAX_ID"))
                .fetch()
                .mapNotNull { it.value1() }
                .toSet()

        private fun bylawVersionOnSubmitLog(member: UUID): String? =
            dsl
                .select(MEMBER_TRANSITION_LOG.METADATA_JSONB)
                .from(MEMBER_TRANSITION_LOG)
                .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member))
                .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq("SUBMIT"))
                .fetchSingle()
                .value1()
                ?.data()
                ?.takeIf { "bylawVersionId" in it }

        private fun queued(
            event: String,
            member: UUID,
        ): Boolean =
            dsl
                .fetch(
                    "SELECT 1 FROM notification_dispatch " +
                        "WHERE recipient_id = ? AND event_code = ?",
                    member,
                    event,
                ).isNotEmpty

        private companion object {
            const val VIEW = MemberPermissions.VIEW
            const val MISSING_VALUE = "regulatory.parameter_missing"
        }
    }
