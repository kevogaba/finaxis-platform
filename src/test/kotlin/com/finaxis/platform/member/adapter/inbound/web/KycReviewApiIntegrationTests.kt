package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.MemberActCommand
import com.finaxis.platform.member.application.MemberAdmissionService
import com.finaxis.platform.member.application.kyc.KycReviewSchedule
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of the periodic KYC review (#546, ADR 0062 W4). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class KycReviewApiIntegrationTests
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

        @Autowired private lateinit var schedule: KycReviewSchedule

        @Test
        fun `admission opens the first review and rolls back with it`() {
            val society = society(refreshMonths = 12)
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
            assertEquals(0, reviews(member))

            act(society.approver, member, "admit").expect(200)

            val review = list(society, member).single()
            assertEquals("DUE", review.text("status"))
            assertEquals("16-01-2046", review.text("due_on"))
            val standing = read(society.officer, "$member/standing")
            assertEquals("16-01-2046", standing.text("kyc_due_on"))
            assertTrue(standing.required("kyc_current").asBoolean())
            val queued = queue(society.officer).single()
            assertEquals(member(member).memberNumber, queued.text("member_number"))
            assertFalse(queued.required("overdue").asBoolean())
        }

        @Test
        fun `an overdue review expires KYC until a second person approves it`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)

            dateOnly(society.tenant.id, DUE)
            assertTrue(standing(society, member).required("kyc_current").asBoolean())
            assertEquals(0, queue(society.officer, "?overdue=true").size)
            dateOnly(society.tenant.id, DUE.plusDays(1))
            val late = standing(society, member)
            assertFalse(late.required("kyc_current").asBoolean())
            assertEquals(
                listOf("KYC_EXPIRED"),
                late.required("restrictions").toList().map { it.asString() },
            )
            assertEquals(1, queue(society.officer, "?overdue=true").size)
            assertEquals(0, queue(society.officer, "?overdue=false").size)
            assertEquals(0, queue(society.officer, "?due_before=16-01-2046").size)
            assertEquals(1, queue(society.officer, "?due_before=17-01-2046").size)

            val submitted = step(society.maker, member, review, "submit").expect(200)
            assertEquals(setOf("id", "member_id", "status", "row_version"), submitted.fields())
            assertEquals("PENDING_APPROVAL", submitted.text("status"))
            assertEquals(1, queue(society.officer, "?status=PENDING_APPROVAL").size)
            assertFalse(standing(society, member).required("kyc_current").asBoolean())

            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            step(checker, member, review, "approve").expect(200)

            val rows = list(society, member)
            assertEquals(listOf("DUE", "COMPLETED"), rows.map { it.text("status") })
            assertEquals("17-01-2047", rows[0].text("due_on"))
            assertEquals("CONFIRMED", rows[1].text("outcome"))
            assertEquals(emptyList(), rows[0].people())
            assertEquals(listOf(society.maker.userId(), checker.userId()), rows[1].people())
            assertEquals("17-01-2046", rows[1].text("completed_on"))
            assertTrue(standing(society, member).required("kyc_current").asBoolean())
            assertEquals(1, audits(society.tenant.id, "member.kyc_review_submit"))
            assertEquals(1, audits(society.tenant.id, "member.kyc_review_approve"))
        }

        @Test
        fun `the submitter decides nothing and only the submitter withdraws`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            val both =
                society.holder(MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)
            val other = society.holder(MemberPermissions.CHANGE_APPROVE)

            assertCode("member.kyc_review_not_pending", step(other, member, review, "approve"), 409)
            step(both, member, review, "submit").expect(200)
            assertCode("member.kyc_review_not_due", step(both, member, review, "submit"), 409)
            assertCode(
                "member.kyc_review_stale",
                act(other, member, "kyc-reviews/$review/approve", attempt = Attempt(0)),
                409,
            )
            assertCode(
                "member.kyc_review_checker_is_submitter",
                step(both, member, review, "approve"),
                403,
            )
            assertCode(
                "member.kyc_review_checker_is_submitter",
                sendBack(both, member, review, "No"),
                403,
            )
            assertCode(
                "member.kyc_review_not_submitter",
                step(society.maker, member, review, "withdraw"),
                403,
            )
            assertEquals(1, denials(society, "member.kyc_review_approve"))
            assertEquals(1, denials(society, "member.kyc_review_return"))
            assertEquals(1, denials(society, "member.kyc_review_withdraw"))

            step(both, member, review, "withdraw").expect(200)
            step(both, member, review, "submit").expect(200)
            // JSON escapes. NUL never reaches the command: decoding refuses it. The others
            // are a zero-width space and a Hangul filler, which show nothing.
            assertCode("invalid_json", sendBack(other, member, review, "No\\u0000"), 400)
            listOf("\\u200B", "\\u3164 \\u200B").forEach {
                assertCode("member.reason_required", sendBack(other, member, review, it), 422)
            }
            sendBack(other, member, review, "Check the address").expect(200)
            val returned = list(society, member).single()
            assertEquals("DUE", returned.text("status"))
            assertEquals("Check the address", returned.text("return_reason"))
            assertTrue(returned.required("submitted_by").isNull)
            step(both, member, review, "submit").expect(200)
            assertTrue(list(society, member).single().required("return_reason").isNull)
        }

        @Test
        fun `with the switch off the submitter approves and returns, audited as their own`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            dsl.switchSecondPersonOff(society.tenant.id, SWITCH)
            val both =
                society.holder(MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)

            step(both, member, review, "submit").expect(200)
            sendBack(both, member, review, "Check the address").expect(200)
            step(both, member, review, "submit").expect(200)
            step(both, member, review, "approve").expect(200)

            listOf("member.kyc_review_return", "member.kyc_review_approve").forEach {
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(society.tenant.id, it))
            }
        }

        @Test
        fun `with the switch off the permission and the conditions still apply`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            dsl.switchSecondPersonOff(society.tenant.id, SWITCH)

            step(society.maker, member, review, "submit").expect(200)
            step(society.maker, member, review, "approve").expect(403)
            sendBack(society.maker, member, review, "No").expect(403)
            step(society.maker, member, review, "withdraw").expect(200)
            val both =
                society.holder(MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)
            step(both, member, review, "submit").expect(200)
            propose(society, member)
            assertCode("member.change_pending", step(both, member, review, "approve"), 409)
        }

        @Test
        fun `a pending change or an expired document stops a review`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            propose(society, member)

            assertCode("member.change_pending", step(society.maker, member, review, "submit"), 409)
            assertEquals(listOf("member.change_pending"), blockedBy(society, member))

            approveChange(member, society.holder(MemberPermissions.VIEW).principal.userId)
            dsl
                .update(MEMBER_DOCUMENT)
                .set(MEMBER_DOCUMENT.EXPIRES_ON, TODAY.minusDays(1))
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
                .execute()
            step(society.maker, member, review, "submit").expect(422)
            assertEquals(emptyList(), blockedBy(society, member))
            val unmet = reviewReadiness(society, member).required("requirements").toList()
            assertEquals(setOf("member.document_expired"), unmet.map { it.text("code") }.toSet())

            dsl
                .update(MEMBER_DOCUMENT)
                .set(MEMBER_DOCUMENT.EXPIRES_ON, TODAY)
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
                .execute()
            step(society.maker, member, review, "submit").expect(200)
            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            assertEquals(0, reviewReadiness(society, member).required("requirements").size())
            step(checker, member, review, "approve").expect(200)
            assertEquals("UPDATED", list(society, member)[1].text("outcome"))
        }

        @Test
        fun `an expired photo or receipt does not stop a review`() {
            val society = society(refreshMonths = 12)
            val member = complete(society)
            submit(society, member).expect(200)
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            act(society.approver, member, "admit").expect(200)
            val review = review(member)
            val dated =
                dsl
                    .update(MEMBER_DOCUMENT)
                    .set(MEMBER_DOCUMENT.EXPIRES_ON, TODAY.minusDays(1))
                    .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
                    .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.`in`("PHOTO", "PROOF_OF_PAYMENT"))
                    .execute()
            assertEquals(2, dated)

            step(society.maker, member, review, "submit").expect(200)
        }

        @Test
        fun `a member who is leaving is not reviewed, and another branch sees nothing`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            val elsewhere = seedUser("review-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                MemberPermissions.CAPTURE,
            )
            val remote =
                token(
                    society.tenant.id,
                    elsewhere,
                    setOf(MemberPermissions.CAPTURE, MemberPermissions.VIEW),
                )
            get(remote, "${ApiPaths.MEMBERS}/$member/kyc-reviews").expect(403)
            step(remote, member, review, "submit").expect(403)
            assertEquals(0, queue(remote).size)
            get(society.officer, "${ApiPaths.KYC_REVIEWS}?status=COMPLETED").expect(400)

            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "EXITING")
                .where(MEMBER.ID.eq(member))
                .execute()
            assertCode(
                "member.kyc_review_not_allowed",
                step(society.maker, member, review, "submit"),
                409,
            )
        }

        @Test
        fun `an interval published later spreads the members who have no review`() {
            val society = society()
            val member = admitted(society)
            val other = admitted(society, "19900131CD", "+255712000222")
            assertEquals(0, reviews(member))
            assertEquals(0, open(society))

            bind(society.tenant.id, society.rules, refreshMonths = 12)
            assertEquals(2, open(society))
            assertEquals(0, open(society))

            val floor = TODAY.plusDays(90)
            listOf(member, other).forEach {
                val due = dueOn(it)
                assertFalse(due.isBefore(floor), "$due is before $floor")
                assertTrue(due.isBefore(floor.plusMonths(12)), "$due is past the spread")
            }

            // The interval is gone: an open review stays, and approving it opens no other.
            bind(society.tenant.id, society.rules)
            val review = review(member)
            step(society.maker, member, review, "submit").expect(200)
            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            step(checker, member, review, "approve").expect(200)
            assertEquals(1, reviews(member))
            assertNull(standing(society, member).get("kyc_due_on")?.takeUnless { it.isNull })
        }

        private fun admitted(
            society: Society,
            nationalId: String = "19900131AB",
            phone: String = society.rules.phone,
        ): UUID {
            val member = approved(society, nationalId, phone)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun open(society: Society): Int =
            withRequestContext {
                schedule.openMissing(society.tenant.id, society.approver.principal.userId)
            }

        private fun reviews(member: UUID): Int =
            dsl.fetchCount(KYC_REVIEW, KYC_REVIEW.MEMBER_ID.eq(member))

        private fun review(member: UUID): UUID =
            checkNotNull(
                dsl
                    .select(KYC_REVIEW.ID)
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.MEMBER_ID.eq(member))
                    .fetchOne(KYC_REVIEW.ID),
            )

        private fun dueOn(member: UUID): LocalDate =
            checkNotNull(
                dsl
                    .select(KYC_REVIEW.DUE_ON)
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.MEMBER_ID.eq(member))
                    .fetchOne(KYC_REVIEW.DUE_ON),
            )

        private fun step(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            review: UUID,
            route: String,
        ): ResultActionsDsl =
            act(token, member, path(review, route), attempt = Attempt(version(review, member)))

        private fun sendBack(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            review: UUID,
            reason: String,
        ): ResultActionsDsl =
            act(
                token,
                member,
                path(review, "return"),
                reason,
                Attempt(version(review, member)),
            )

        private fun path(
            review: UUID,
            route: String,
        ) = "kyc-reviews/$review/$route"

        private fun version(
            review: UUID,
            member: UUID,
        ): Long =
            checkNotNull(
                dsl
                    .select(KYC_REVIEW.ROW_VERSION)
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.ID.eq(review))
                    .and(KYC_REVIEW.MEMBER_ID.eq(member))
                    .fetchOne(KYC_REVIEW.ROW_VERSION),
            )

        private fun assertCode(
            code: String,
            result: ResultActionsDsl,
            status: Int,
        ) = assertEquals(code, result.expect(status).text("code"))

        private fun standing(
            society: Society,
            member: UUID,
        ): JsonNode = read(society.officer, "$member/standing")

        private fun reviewReadiness(
            society: Society,
            member: UUID,
        ): JsonNode = read(society.officer, "$member/kyc-reviews/readiness")

        private fun blockedBy(
            society: Society,
            member: UUID,
        ): List<String> =
            reviewReadiness(society, member).required("blocked_by").toList().map { it.asString() }

        private fun list(
            society: Society,
            member: UUID,
        ): List<JsonNode> = read(society.officer, "$member/kyc-reviews").required("items").toList()

        private fun queue(
            token: AppPrincipalAuthenticationToken,
            query: String = "",
        ): List<JsonNode> =
            get(token, "${ApiPaths.KYC_REVIEWS}$query")
                .expect(200)
                .required("items")
                .toList()

        private fun propose(
            society: Society,
            member: UUID,
        ) {
            send(
                society.maker,
                "${ApiPaths.MEMBERS}/$member/changes",
                """{"row_version":${version(member)},"addresses":[{"address_type":"PHYSICAL",
                    "line1":"Plot 18","locality":"Moshi","country_code":"KE"}]}""",
            ).expect(201)
        }

        /** Writes the second person's approval: applying a change is #545c's. */
        private fun approveChange(
            member: UUID,
            approver: UUID,
        ) {
            dsl
                .update(MEMBER_REVISION)
                .set(MEMBER_REVISION.STATUS, "APPROVED")
                .set(MEMBER_REVISION.DECIDED_BY, approver)
                .set(MEMBER_REVISION.DECIDED_AT, OffsetDateTime.now())
                .where(MEMBER_REVISION.MEMBER_ID.eq(member))
                .execute()
        }

        private companion object {
            const val SWITCH = "require_maker_checker_for_kyc_reviews"
            val DUE: LocalDate = LocalDate.of(2046, 1, 16)
        }
    }
