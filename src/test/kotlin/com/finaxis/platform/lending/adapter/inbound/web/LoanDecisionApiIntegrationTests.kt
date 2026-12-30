package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_DECISION
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.AmountBand
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.domain.StageScope
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Full-stack proof of who decides on a loan (#608, ADR 0069 N2, N3): the stages in their order,
 * each with as many people as it asks for, and never the same person twice.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanDecisionApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)
        private val reviews = LoanReviewFixture(context, dsl, database, api)

        @Test
        fun `a large loan needs the officer, the committee and the board, in that order`() {
            val at = reviews.office(LADDER)
            val id = reviews.handedIn(at, mapOf("amount" to "400000.00"))
            val officer = reviews.officer(at, LendingPermissions.LOAN_RECOMMEND)
            val board = List(2) { reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE) }
            val committee =
                List(2) { reviews.officer(at, LendingPermissions.LOAN_COMMITTEE_APPROVE) }

            reviews.decide(at, id, officer, "RECOMMEND").refused(403, "forbidden")
            reviews.appraise(at, id)
            reviews.decide(at, id, board[0], "APPROVE").refused(403, "forbidden")
            reviews.decide(at, id, officer, "RECOMMEND").expect(200)
            reviews.decide(at, id, committee[0], "APPROVE").expect(200)
            assertEquals(
                listOf(
                    "APPRAISAL PASSED",
                    "RECOMMENDATION PASSED",
                    "COMMITTEE OPEN",
                    "BOARD WAITING",
                ),
                reviews.stages(at, id),
            )
            reviews
                .decide(at, id, committee[0], "APPROVE")
                .refused(403, "lending.decider_took_part")
            reviews.decide(at, id, committee[1], "APPROVE").expect(200)
            reviews.decide(at, id, board[0], "APPROVE").expect(200)
            val last = reviews.decide(at, id, board[1], "APPROVE").expect(200)
            assertEquals("OFFERED", last.text("status"))
            assertEquals(6, dsl.fetchCount(LOAN_DECISION, LOAN_DECISION.LOAN_APPLICATION_ID.eq(id)))
        }

        @Test
        fun `an approver decides only up to their own limit, and somebody without one never`() {
            val at = reviews.office(LADDER)
            val id = reviews.handedIn(at, mapOf("amount" to "50000.00"))
            reviews.appraise(at, id)
            val officer = reviews.officer(at, LendingPermissions.LOAN_RECOMMEND)
            reviews.decide(at, id, officer, "RECOMMEND").expect(200)

            val unlimited = reviews.officer(at, LendingPermissions.LOAN_APPROVE)
            listOf(reviews.approver(at, "49999.99"), unlimited).forEach {
                reviews
                    .decide(at, id, it, "APPROVE")
                    .refused(403, "lending.authority_limit_exceeded")
            }
            assertEquals(2, denied(at, "loan.approve"))
            // Refusing a loan needs no limit.
            val approved = reviews.decide(at, id, reviews.approver(at, "50000"), "APPROVE")
            assertEquals("OFFERED", approved.expect(200).text("status"))
        }

        @Test
        fun `nobody who took part or has an interest decides at any stage`() {
            val officer = LADDER[1].copy(sequence = 1, band = LoanProductFixture.BOARD.band)
            val at = reviews.office(listOf(officer, LoanProductFixture.BOARD.copy(sequence = 2)))
            val member = reviews.offices.lending.member(at.tenant)
            val every =
                reviews.offices.lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_APPRAISE,
                    LendingPermissions.LOAN_APPROVE,
                    LendingPermissions.LOAN_BOARD_APPROVE,
                    LendingPermissions.APPLICATION_CAPTURE,
                )
            val captor = at.copy(captor = every)
            val own = reviews.handedIn(captor, member = member)
            reviews.decide(at, own, every, "CONFIRM").refused(403, "lending.decider_took_part")

            // The applicant, by the register's login, and somebody related to them.
            val applicant = insider(at, member, null)
            val spouse = insider(at, reviews.offices.lending.member(at.tenant), member)
            val id = reviews.handedIn(at, member = member)
            listOf(applicant, spouse).forEach {
                reviews
                    .decide(at, id, it, "CONFIRM")
                    .refused(403, "lending.decider_is_interested")
            }
            // Whoever appraised it may not approve it, and may not refuse it either.
            reviews.decide(at, id, every, "CONFIRM").expect(200)
            listOf("APPROVE", "REJECT").forEach {
                reviews
                    .decide(at, id, every, it, REFUSAL.filterKeys { _ -> it == "REJECT" })
                    .refused(403, "lending.decider_took_part")
            }
            reviews
                .decide(
                    at,
                    id,
                    reviews.approver(at, "90000"),
                    "APPROVE",
                    mapOf("no_interest_declared" to false),
                ).refused(422, "lending.interest_not_declared")
            assertEquals(2, denied(at, "loan.approve"))
        }

        @Test
        fun `a lower amount counts from there on and leaves out stages it needs no more`() {
            val at = reviews.office(LADDER)
            val id = reviews.handedIn(at, mapOf("amount" to "400000.00"))
            reviews.appraise(at, id)
            val officer = reviews.officer(at, LendingPermissions.LOAN_RECOMMEND)
            val lower = mapOf("amount" to "90000.00")
            reviews
                .decide(at, id, officer, "RECOMMEND", lower)
                .refused(422, "lending.reason_required")
            reviews
                .decide(at, id, officer, "RECOMMEND", mapOf("amount" to "400000.01"))
                .refused(422, "lending.decision_invalid")
            reviews
                .decide(at, id, officer, "RECOMMEND", lower + ("reason" to "Enough for one cow"))
                .expect(200)
            assertEquals(
                listOf(
                    "APPRAISAL PASSED",
                    "RECOMMENDATION PASSED",
                    "COMMITTEE SKIPPED",
                    "BOARD SKIPPED",
                    "APPROVAL OPEN",
                ),
                reviews.stages(at, id),
            )
            reviews.decide(at, id, reviews.approver(at, "90000"), "APPROVE").expect(200)
            val application = reviews.read(at, id).expect(200).required("application")
            assertEquals("400000.00", application.text("requested_amount"))
            assertEquals("90000.00", application.text("approved_amount"))
        }

        @Test
        fun `a refusal ends the application, and a return starts a new round`() {
            val at = reviews.office()
            val refused = reviews.handedIn(at)
            reviews.appraise(at, refused)
            val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            reviews
                .decide(at, refused, board, "REJECT", REFUSAL - "refusal_code")
                .refused(422, "lending.decision_invalid")
            assertEquals(
                "REJECTED",
                reviews.decide(at, refused, board, "REJECT", REFUSAL).expect(200).text("status"),
            )
            val ended = reviews.read(at, refused).expect(200)
            val application = ended.required("application")
            assertEquals("INCOME_TOO_LOW", application.text("refusal_code"))
            assertEquals(at.tenant.today.asApiDate(), application.text("decided_on"))
            reviews
                .decide(at, refused, board, "APPROVE")
                .refused(409, "lending.application_wrong_state")

            val returned = reviews.handedIn(at)
            val appraiser = reviews.appraise(at, returned)
            val reason = mapOf("reason" to "The pay slip is of last year")
            assertEquals(
                "DRAFT",
                reviews.decide(at, returned, board, "RETURN", reason).expect(200).text("status"),
            )
            reviews.submit(at, returned).expect(200)
            // The second round is decided anew, by the same people if need be.
            reviews.decide(at, returned, appraiser, "CONFIRM").expect(200)
            reviews.decide(at, returned, board, "APPROVE").expect(200)
            assertEquals(
                listOf("APPRAISAL PASSED", "BOARD RETURNED", "APPRAISAL PASSED", "BOARD PASSED"),
                reviews.stages(at, returned),
            )
        }

        /** The login of an entry of the register for [member], related to [relative] if any. */
        private fun insider(
            at: Office,
            member: UUID,
            relative: UUID?,
        ): UUID {
            val login = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            val body =
                mapOf(
                    "member_id" to member,
                    "capacity" to if (relative == null) "EMPLOYEE" else "RELATED",
                    "related_to_member_id" to relative,
                    "relationship" to relative?.let { "SPOUSE" },
                    "user_account_id" to login,
                    "effective_from" to at.tenant.today.asApiDate(),
                )
            val path = ApiPaths.LOAN_INSIDERS
            val entry =
                api
                    .post(at.tenant.id, at.tenant.maker, path, body)
                    .expect(201)
                    .id()
            api.post(at.tenant.id, at.tenant.checker, "$path/$entry/approve").expect(200)
            return login
        }

        private fun denied(
            at: Office,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                AUDIT_EVENT.ACTION.eq(action),
                AUDIT_EVENT.OUTCOME.eq("DENIED"),
            )

        private companion object {
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                )
            val REFUSAL =
                mapOf("reason" to "The pay does not carry it", "refusal_code" to "INCOME_TOO_LOW")
            val SMALL = AmountBand(BigDecimal.ZERO, BigDecimal("100000"))

            /**
             * Above 100,000 the committee decides and above 300,000 the board as well, which also
             * decides on a loan to an insider.
             */
            val LADDER =
                listOf(
                    LoanProductFixture.BOARD.copy(type = LoanStageType.RECOMMENDATION),
                    LoanProductFixture.BOARD.copy(
                        sequence = 2,
                        type = LoanStageType.APPROVAL,
                        band = SMALL,
                        scope = StageScope.BRANCH,
                    ),
                    LoanProductFixture.BOARD.copy(
                        sequence = 2,
                        type = LoanStageType.COMMITTEE,
                        band = AmountBand(BigDecimal("100000"), null),
                        quorum = 2,
                    ),
                    LoanProductFixture.BOARD.copy(
                        sequence = 3,
                        band = AmountBand(BigDecimal("300000"), null),
                        quorum = 2,
                    ),
                    LoanProductFixture.BOARD.copy(sequence = 4, flags = setOf(LoanFlag.INSIDER)),
                )
        }
    }
