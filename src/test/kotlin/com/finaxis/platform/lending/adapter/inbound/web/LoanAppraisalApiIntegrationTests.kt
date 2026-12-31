package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.application.applications.LoanOfferExpiryTask
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.depositOf
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of the appraisal and the offer (#608, ADR 0069 N4, N5): what an appraisal goes
 * by, who may approve against it, and an offer that stays as it was made.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanAppraisalApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
        private val expiry: LoanOfferExpiryTask,
    ) {
        private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.APPLICATION_CAPTURE))
        private val reviews = LoanReviewFixture(context, dsl, database, api)

        @Test
        fun `an appraisal takes the stricter rule and shows what it goes by`() {
            val at =
                reviews.office(
                    bylaws =
                        mapOf(
                            "loan_minimum_net_pay_percent" to "40",
                            "loan_deposit_multiple" to "4",
                        ),
                ) {
                    appraisalRules =
                        JSONB.valueOf(
                            """[{"type":"NET_PAY","limit":"33"},""" +
                                """{"type":"DEPOSIT_MULTIPLE","limit":"3"}]""",
                        )
                }
            val id = reviews.handedIn(at)
            reviews.read(at, id, "/appraisal").refused(403, "forbidden")
            val viewer =
                reviews.offices.lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_VIEW,
                    LendingPermissions.LOAN_FINANCES_VIEW,
                )
            val before = reviews.read(at, id, "/appraisal", viewer).expect(200)
            assertTrue(before.required("provisional").asBoolean())
            assertEquals(
                listOf(
                    "DEPOSIT_MULTIPLE 3 PRODUCT false",
                    "NET_PAY 40 BYLAW true",
                    "SINGLE_BORROWER 5 LAW true",
                    "IN_DEFAULT null LAW true",
                ),
                before.findings(),
            )
            val figures = before.required("figures")
            assertEquals("80000.00", figures.text("monthly_income"))
            assertEquals("2500.00", figures.text("other_instalments"))
            assertEquals("0.00", figures.text("deposits"))

            reviews.appraise(at, id)
            val stored = reviews.read(at, id, "/appraisal", viewer).expect(200)
            assertEquals(before.findings(), stored.findings())
            assertFalse(stored.required("provisional").asBoolean())
            // 80,000 less 12,000, 2,500 and what is left of 40 percent carries 33,500 a month.
            val large = reviews.read(at, id, "/appraisal?amount=400000.00", viewer).expect(200)
            assertTrue("NET_PAY 40 BYLAW false" in large.findings())
            val application = reviews.read(at, id).expect(200).required("application")
            assertEquals(
                listOf("OVER_MULTIPLE"),
                application.required("flags").values().map(JsonNode::asString),
            )
        }

        @Test
        fun `a multiple of deposits goes by BOSA deposits and never by savings`() {
            val at =
                reviews.office {
                    appraisalRules =
                        JSONB.valueOf("""[{"type":"DEPOSIT_MULTIPLE","limit":"3"}]""")
                }
            val member = reviews.offices.lending.member(at.tenant)
            dsl.depositOf(at, member, "FOSA", "900000")
            dsl.depositOf(at, member, "BOSA", "15000")
            val id = reviews.handedIn(at, member = member)
            val viewer =
                reviews.offices.lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_VIEW,
                    LendingPermissions.LOAN_FINANCES_VIEW,
                )

            val appraisal = reviews.read(at, id, "/appraisal", viewer).expect(200)

            assertEquals("15000.00", appraisal.required("figures").text("deposits"))
            // Three times 15,000 carries no loan of 50,000.
            assertTrue("DEPOSIT_MULTIPLE 3 PRODUCT false" in appraisal.findings())
            val less = reviews.read(at, id, "/appraisal?amount=45000.00", viewer).expect(200)
            assertTrue("DEPOSIT_MULTIPLE 3 PRODUCT true" in less.findings())
        }

        @Test
        fun `only a stage that may do so approves against a failed rule, and names it`() {
            val rules = JSONB.valueOf("""[{"type":"SHARES","limit":"1000"}]""")
            val plain = reviews.office { appraisalRules = rules }
            val refused = reviews.handedIn(plain)
            reviews.appraise(plain, refused)
            val board = reviews.officer(plain, LendingPermissions.LOAN_BOARD_APPROVE)
            reviews
                .decide(plain, refused, board, "APPROVE")
                .refused(409, "lending.appraisal_failed")
            reviews
                .decide(plain, refused, board, "APPROVE", OVERRIDE)
                .refused(422, "lending.decision_invalid")

            val may = LoanProductFixture.BOARD.copy(mayOverrideAppraisal = true)
            val at = reviews.office(listOf(may)) { appraisalRules = rules }
            val id = reviews.handedIn(at)
            reviews.appraise(at, id)
            val person = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            reviews
                .decide(at, id, person, "APPROVE")
                .refused(422, "lending.decision_invalid")
            reviews
                .decide(at, id, person, "APPROVE", OVERRIDE - "reason")
                .refused(422, "lending.reason_required")
            reviews.decide(at, id, person, "APPROVE", OVERRIDE).expect(200)
            val decision =
                reviews
                    .read(at, id)
                    .expect(200)
                    .required("stages")
                    .values()
                    .last()
                    .required("decisions")
                    .values()
                    .single()
            assertEquals("Shares are bought next week", decision.text("reason"))
            val overridden = decision.required("overridden_rules").values().single()
            assertEquals("SHARES", overridden.asString())
        }

        @Test
        fun `an appraisal stays of its day, and is refused once its figures are erased`() {
            val recommend =
                LoanProductFixture.BOARD.copy(sequence = 1, type = LoanStageType.RECOMMENDATION)
            val at = reviews.office(listOf(recommend, LoanProductFixture.BOARD.copy(sequence = 2)))
            val id = reviews.handedIn(at)
            reviews.appraise(at, id)
            val viewer =
                reviews.offices.lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_VIEW,
                    LendingPermissions.LOAN_FINANCES_VIEW,
                )
            val made = reviews.read(at, id, "/appraisal", viewer).expect(200)
            move(at, 20)
            val officer = reviews.officer(at, LendingPermissions.LOAN_RECOMMEND)
            reviews.decide(at, id, officer, "RECOMMEND").expect(200)
            assertEquals(made, reviews.read(at, id, "/appraisal", viewer).expect(200))

            dsl
                .update(LOAN_APPLICATION)
                .setNull(LOAN_APPLICATION.APPRAISAL_FACTS_ENC)
                .where(LOAN_APPLICATION.ID.eq(id))
                .execute()
            reviews
                .read(at, id, "/appraisal", viewer)
                .refused(409, "lending.appraisal_erased")
        }

        @Test
        fun `nobody approves above what the law lets one member owe`() {
            val may = LoanProductFixture.BOARD.copy(mayOverrideAppraisal = true)
            val at = reviews.office(listOf(may), capital = "999999")
            val id = reviews.handedIn(at)
            val appraiser = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            reviews
                .decide(at, id, appraiser, "CONFIRM")
                .refused(409, "lending.appraisal_failed")
            val less = mapOf("amount" to "49000.00", "reason" to "Within the limit")
            reviews.decide(at, id, appraiser, "CONFIRM", less).expect(200)

            val without = reviews.offices.office()
            reviews.offices.products.approveBylaws(without.tenant, emptyMap())
            val other = reviews.handedIn(without)
            reviews
                .decide(
                    without,
                    other,
                    reviews.officer(without, LendingPermissions.LOAN_APPRAISE),
                    "CONFIRM",
                ).refused(409, "lending.core_capital_missing")
        }

        @Test
        fun `the offer holds the whole loan, never changes, and lapses when nobody accepts it`() {
            val at = reviews.office { offerDays = 10 }
            val id = reviews.handedIn(at)
            reviews.read(at, id, "/offer").expect(404)
            reviews.appraise(at, id)
            val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            reviews.decide(at, id, board, "APPROVE").expect(200)

            val offer = reviews.read(at, id, "/offer").expect(200)
            assertEquals("50000.00", offer.text("approved_amount"))
            assertEquals(
                at.tenant.today
                    .plusDays(10)
                    .asApiDate(),
                offer.text("expires_on"),
            )
            assertEquals(12, offer.required("schedule").values().size)
            assertTrue(Regex("[0-9a-f]{64}").matches(offer.text("digest")))
            assertEquals(offer, reviews.read(at, id, "/offer").expect(200))

            // The last day still counts.
            move(at, 10)
            expiry.dayLeft(at.tenant.id, at.tenant.today.plusDays(9))
            assertEquals("OFFERED", status(at, id))
            move(at, 1)
            repeat(2) { expiry.dayLeft(at.tenant.id, at.tenant.today.plusDays(10)) }
            assertEquals("EXPIRED", status(at, id))
            assertEquals(
                1,
                dsl.fetchCount(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                    AUDIT_EVENT.ACTION.eq("loan_offer.expire"),
                ),
            )
        }

        /** Moves the business date of the tenant on. */
        private fun move(
            at: Office,
            days: Int,
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(
                    BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                    BUSINESS_DATE.CURRENT_BUSINESS_DATE.plus(days),
                ).where(BUSINESS_DATE.ORGANISATION_ID.eq(at.tenant.id))
                .execute()
        }

        private fun status(
            at: Office,
            id: UUID,
        ): String =
            reviews
                .read(at, id)
                .expect(200)
                .required("application")
                .text("status")

        private fun JsonNode.findings(): List<String> =
            required("findings").values().map {
                listOf("rule", "limit", "source", "passed").joinToString(" ") { field ->
                    it.required(field).asString("null")
                }
            }

        private companion object {
            val OVERRIDE =
                mapOf(
                    "overridden_rules" to listOf("SHARES"),
                    "reason" to "Shares are bought next week",
                )
        }
    }
