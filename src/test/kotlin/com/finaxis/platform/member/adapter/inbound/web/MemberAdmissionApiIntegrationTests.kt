package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.MemberActCommand
import com.finaxis.platform.member.application.MemberAdmissionService
import com.finaxis.platform.member.application.query.MemberActor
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
import org.springframework.test.web.servlet.put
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
 * Full-stack proof of member admission (#543, ADR 0062 W2): who may admit, what is checked again,
 * the number without gaps and the entrance fee while none can be posted.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberAdmissionApiIntegrationTests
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
        @Autowired private lateinit var admissions: MemberAdmissionService

        @Test
        fun `the approver admits, and the member is active with a number and a clean standing`() {
            val society = society()
            val member = approved(society)

            val admitted = act(society.approver, member, "admit").expect(200)

            assertEquals(setOf("id", "status", "row_version"), admitted.fields())
            assertEquals("ACTIVE", admitted.text("status"))
            val number = checkNotNull(member(member).memberNumber)
            val read = read(society.officer, "$member")
            assertEquals(number, read.text("member_number"))
            assertEquals("16-01-2045", read.text("admitted_on"))
            val standing = read(society.officer, "$member/standing")
            assertEquals("ACTIVE", standing.text("status"))
            assertTrue(standing.required("kyc_current").asBoolean())
            assertEquals(emptyList(), standing.required("restrictions").toList())
            val history = read(society.officer, "$member/transitions").required("items").toList()
            assertEquals("ADMIT", history.first().text("transition"))
            assertEquals(1, audits(society.tenant.id, "member.admit"))
            assertTrue(queued("member.admitted", member))
            assertTrue("bylawVersionId" in admitLog(member))
            val changes = changes(society.tenant.id)
            assertTrue("member_number" in changes && "admitted_on" in changes)
            assertFalse(number in changes, "the number is masked in the change log")
        }

        @Test
        fun `whoever captured or submitted admits nothing`() {
            val society = society()
            // Before the author's first request: what a user may do is cached.
            val author = society.maker.principal.userId
            fixture.grantTenantPermissionsWithViews(
                society.tenant.id,
                author,
                MemberPermissions.APPROVE,
            )
            val member = approved(society)
            val insider =
                token(
                    society.tenant.id,
                    author,
                    setOf(MemberPermissions.APPROVE, MemberPermissions.VIEW),
                )

            val refused = act(insider, member, "admit").expect(403)

            assertEquals("member.checker_is_maker", refused.text("code"))
            assertEquals(1, denials(society, "member.admit"))
            assertEquals("APPROVED", status(member))
            assertEquals(1L, nextNumber(society))
        }

        @Test
        fun `only an approved application at the caller's branch is admitted`() {
            val society = society()
            val member = underReview(society)
            assertEquals(
                "member.not_approved",
                act(society.approver, member, "admit").expect(409).text("code"),
            )
            act(society.approver, member, "approve").expect(200)
            assertEquals(
                "member.stale",
                act(society.approver, member, "admit", attempt = Attempt(99))
                    .expect(409)
                    .text("code"),
            )
            val elsewhere = seedUser("member-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                MemberPermissions.APPROVE,
            )
            val remote =
                token(
                    society.tenant.id,
                    elsewhere,
                    setOf(MemberPermissions.APPROVE, MemberPermissions.VIEW),
                )
            act(remote, member, "admit").expect(403)
            act(remote, uuidV7(), "admit", attempt = Attempt(0)).expect(403)
            act(society.maker, member, "admit").expect(403)

            act(society.approver, member, "admit").expect(200)
            assertEquals(
                "member.not_approved",
                act(society.approver, member, "admit").expect(409).text("code"),
            )
        }

        @Test
        fun `a fee nothing can post refuses, and the fee is the one submitted under`() {
            val society = society(fee = "500")
            val charged = approvedWithProof(society)
            // By-laws without a fee take over the next day.
            later(society, fee = "0")

            val refused = act(society.approver, charged, "admit").expect(409)

            assertEquals("member.admission_fee_not_supported", refused.text("code"))
            assertEquals("APPROVED", status(charged))
            assertNull(member(charged).memberNumber)
            assertEquals(1L, nextNumber(society), "no number was spent")
        }

        @Test
        fun `a fee raised after submission does not reach the application`() {
            val society = society()
            val member = approved(society)
            later(society, fee = "500")

            act(society.approver, member, "admit").expect(200)

            assertEquals("17-01-2045", read(society.officer, "$member").text("admitted_on"))
        }

        @Test
        fun `admission needs by-laws in force that still admit the member type`() {
            val society = society()
            val member = approved(society)
            dateOnly(society.tenant.id, TODAY.minusDays(1))
            assertEquals(
                "member.bylaw_version_missing",
                act(society.approver, member, "admit").expect(409).text("code"),
            )
            dateOnly(society.tenant.id)
            later(society, fee = "0", types = listOf("GROUP"))

            assertEquals(
                "member.member_type_not_allowed",
                act(society.approver, member, "admit").expect(422).text("code"),
            )
            assertEquals("APPROVED", status(member))
        }

        @Test
        fun `admission needs the consent and an active home branch`() {
            val society = society()
            val member = approved(society)
            consent(society.officer, member, "PROCESSING", false).expect(201)
            assertEquals(
                "member.consent_required",
                act(society.approver, member, "admit").expect(422).text("code"),
            )
            consentToProcessing(society, member)
            database.ownerDsl
                .update(BRANCH)
                .set(BRANCH.STATUS, "SUSPENDED")
                .where(BRANCH.ID.eq(society.branch))
                .execute()

            assertEquals(
                "member.home_branch_not_active",
                act(society.approver, member, "admit").expect(422).text("code"),
            )
            assertEquals("APPROVED", status(member))
            assertEquals(1L, nextNumber(society))
        }

        @Test
        fun `a group is admitted only while enough signatories can still sign`() {
            val society = society()
            val holders =
                listOf("H1", "H2").map { number ->
                    draft(society).also { activate(it, number) }
                }
            val group = group(society, holders)

            setStatus(holders.first(), "SUSPENDED")
            assertEquals(
                "member.signatories_insufficient",
                act(society.approver, group, "admit").expect(422).text("code"),
            )
            setStatus(holders.first(), "ACTIVE")
            act(society.approver, group, "admit").expect(200)

            val standing = read(society.officer, "$group/standing")
            assertEquals("ACTIVE", standing.text("status"))
            assertTrue(standing.required("mandate").required("mandate_satisfied").asBoolean())
            assertNotNull(member(group).memberNumber)
        }

        @Test
        fun `a replayed admission takes one number`() {
            val society = society()
            val member = approved(society)
            val attempt = Attempt(version(member))

            val first = act(society.approver, member, "admit", attempt = attempt).expect(200)
            val replay = act(society.approver, member, "admit", attempt = attempt).expect(200)

            assertEquals(first, replay)
            assertEquals(2L, nextNumber(society))
            assertEquals(1, audits(society.tenant.id, "member.admit"))
        }

        @Test
        fun `admissions at once take consecutive numbers, and one member one`() {
            val society = society()
            val first = approved(society, "19900131AB", "+255712000111")
            val second = approved(society, "19900131CD", "+255712000222")

            val both = together(society, listOf(first, second))

            assertEquals(listOf(200, 200), both)
            assertEquals(3L, nextNumber(society))
            assertEquals(
                2,
                listOf(first, second).mapNotNull { member(it).memberNumber }.toSet().size,
            )

            val third = approved(society, "19900131EF", "+255712000333")
            assertEquals(listOf(200, 409), together(society, listOf(third, third)).sorted())
            assertEquals(4L, nextNumber(society))
        }

        @Test
        fun `a rolled back admission hands its number back`() {
            val society = society()
            val member = approved(society)
            val command =
                MemberActCommand(
                    MemberActor(society.approver.principal.userId, society.tenant.id),
                    member,
                    version(member),
                )

            withRequestContext {
                TenantDataScope.within(society.tenant.id) {
                    transactions.executeWithoutResult {
                        admissions.admit(command)
                        it.setRollbackOnly()
                    }
                }
            }

            assertEquals("APPROVED", status(member))
            assertNull(member(member).memberNumber)
            assertEquals(1L, nextNumber(society))
            assertFalse(queued("member.admitted", member))
            assertEquals(0, audits(society.tenant.id, "member.admit"))
        }

        /** The statuses of admitting every member of [members] at once. */
        private fun together(
            society: Society,
            members: List<UUID>,
        ): List<Int> {
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(members.size)
            val approver: AppPrincipalAuthenticationToken = society.approver
            return try {
                val futures =
                    members.map { member ->
                        val attempt = Attempt(version(member))
                        pool.submit(
                            Callable {
                                start.await()
                                act(approver, member, "admit", attempt = attempt)
                                    .andReturn()
                                    .response.status
                            },
                        )
                    }
                start.countDown()
                futures.map { it.get(WAIT, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        }

        /** Approved under by-laws that charge a fee, so with a referenced proof of payment. */
        private fun approvedWithProof(society: Society): UUID {
            val member = complete(society)
            val proof = document(society, member, "PROOF_OF_PAYMENT")
            mockMvc
                .patch("${ApiPaths.MEMBERS}/$member/documents/$proof") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"row_version":${version(member)},"payment_reference":"MPESA-1"}"""
                    with(authentication(society.maker))
                }.expect(200)
            submit(society, member).expect(200)
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            return member
        }

        /** Successor by-laws from the next business date, and the tenant moved to it. */
        private fun later(
            society: Society,
            fee: String,
            types: List<String> = listOf("INDIVIDUAL"),
        ) {
            inForce(society.tenant.id, society.rules.currency, fee, types, TODAY.plusDays(1))
            dateOnly(society.tenant.id, TODAY.plusDays(1))
        }

        /** An approved group that two of [holders] sign for. */
        private fun group(
            society: Society,
            holders: List<UUID>,
        ): UUID {
            val member =
                captureId(
                    society.maker,
                    """{"member_type":"GROUP","home_branch_id":"${society.branch}",
                        "name":"Umoja Traders"}""",
                )
            val stated =
                holders.joinToString(",") { """{"member_id":"$it","role":"Holder"}""" }
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/signatories") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":0,"mandate_rule":"ANY_TWO","signatories":[$stated]}"""
                    with(authentication(society.maker))
                }.expect(200)
            identifiers(society, member, "REGISTRATION_NUMBER" to REGISTRATION)
            document(society, member, "MANDATE")
            document(society, member, "REGISTRATION_CERTIFICATE")
            consentToProcessing(society, member)
            submit(society, member).expect(200)
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            return member
        }

        private fun activate(
            member: UUID,
            number: String,
        ) = admitted(member, number, "ACTIVE", null)

        private fun setStatus(
            member: UUID,
            status: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, status)
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        /** The `SACCO_MEMBER` counter: the number the next admission takes. */
        private fun nextNumber(society: Society): Long =
            checkNotNull(
                dsl
                    .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                    .from(REFERENCE_SEQUENCE)
                    .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(society.tenant.id))
                    .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("SACCO_MEMBER"))
                    .fetchSingle()
                    .value1(),
            )

        private fun admitLog(member: UUID): String =
            checkNotNull(
                dsl
                    .select(MEMBER_TRANSITION_LOG.METADATA_JSONB)
                    .from(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member))
                    .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq("ADMIT"))
                    .fetchSingle()
                    .value1(),
            ).data()

        private fun changes(organisation: UUID): String =
            dsl
                .selectFrom(CONFIGURATION_CHANGE)
                .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisation))
                .fetch()
                .formatCSV()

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
    }
