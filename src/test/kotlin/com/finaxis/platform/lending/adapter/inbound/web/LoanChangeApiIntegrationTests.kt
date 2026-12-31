package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanPositions
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.application.interest.LoanInterestTask
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Loans that take the place of another and new schedules for a running one (#615, ADR 0069 N13).
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanChangeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
        private val positions: LoanPositions,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val fixture = LoanPayoutFixture(context, dsl, database, api)

        @Test
        fun `a top-up is a new loan that clears the old one and gives the member the rest`() {
            val at = office()
            val old = running(at)
            val new = decided(at, old, "TOP_UP", "80000.00")

            val paid = fixture.payOut(at, new, fixture.payer(at)).expect(201)

            val disbursement = paid.required("disbursement")
            assertEquals("50000.00", disbursement.text("cleared_amount"))
            assertEquals("30000.00", disbursement.text("net_amount"))
            val loan = loan(UUID.fromString(paid.text("loan_id")))
            assertNotEquals(old.loanNumber, loan.loanNumber)
            assertEquals(old.id, loan.replacesLoanId)
            assertOwed("80000", loan.id!!)
            assertEquals("CLOSED", loan(old.id!!).status)
            assertOwed("0", old.id!!)
            val clearing =
                dsl.fetchSingle(
                    LOAN_MOVEMENT,
                    LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(old.id),
                    LOAN_MOVEMENT.MOVEMENT_TYPE.eq("REPAYMENT"),
                )
            assertEquals("NEW_LOAN", clearing.paidFrom)
            assertEquals(emptyList(), findings(at))
        }

        @Test
        fun `a refinancing that the old loan takes whole sends nothing to the member`() {
            val at = office()
            val old = running(at)
            val new = decided(at, old, "REFINANCE", "50000.00")

            val paid = fixture.payOut(at, new, fixture.payer(at)).expect(201)

            val disbursement = paid.required("disbursement")
            assertEquals("0.00", disbursement.text("net_amount"))
            assertTrue(disbursement.path("channel").isNull)
            assertTrue(disbursement.path("payout_id").isNull)
            assertEquals("CLOSED", loan(old.id!!).status)
            assertEquals(emptyList(), findings(at))
        }

        @Test
        fun `a new loan that no longer clears the old one is not paid out`() {
            val at = office()
            val old = running(at)
            val new = decided(at, old, "TOP_UP", "50000.00")
            fixture.accounts.moveTo(at, at.tenant.today.plusDays(1))

            val payer = fixture.payer(at)
            fixture.payOut(at, new, payer).refused(409, "lending.refinance_amount_too_low")

            assertEquals("ACTIVE", loan(old.id!!).status)
        }

        @Test
        fun `one loan has one open change, which is of its own member and big enough`() {
            val at = office()
            val old = running(at)
            val someoneElse = fixture.accounts.lending.member(at.tenant)
            start(at, old, "TOP_UP", "80000.00", member = someoneElse)
                .refused(422, "lending.changed_loan_invalid")
            val stranger = office()
            start(at, running(stranger), "TOP_UP", "80000.00", member = old.memberId!!)
                .refused(422, "lending.changed_loan_invalid")
            start(at, old, "NEW", "80000.00").refused(422, "lending.changed_loan_invalid")

            val small = start(at, old, "RESCHEDULE", "49999.00").expect(201).text("id")
            fixture.reviews
                .submit(at, UUID.fromString(small))
                .refused(409, "lending.amount_below_what_is_owed")
            start(at, old, "TOP_UP", "80000.00").refused(409, "lending.loan_change_pending")
        }

        @Test
        fun `terms that allow no top-up pay no loan off, but the loan may be rescheduled`() {
            val at = fixture.office()
            val old = running(at)

            start(at, old, "TOP_UP", "80000.00").refused(409, "lending.top_up_not_allowed")
            start(at, old, "RESCHEDULE", "50000.00").expect(201)
        }

        @Test
        fun `a reschedule keeps the loan and every schedule stays readable`() {
            val at = office()
            val old = running(at)
            val id = decided(at, old, "RESCHEDULE", "50000.00", instalments = 6)
            val payer = fixture.payer(at)
            fixture.payOut(at, id, payer).refused(409, "lending.application_wrong_kind")

            val applied = apply(at, id, payer).expect(200)

            assertEquals("DISBURSED", applied.text("status"))
            assertEquals(old.id.toString(), applied.text("loan_id"))
            assertEquals(old.loanNumber, loan(old.id!!).loanNumber)
            assertOwed("50000", old.id!!)
            val now = schedule(at, old, "")
            assertEquals(6, now.size)
            assertEquals(12, schedule(at, old, "?schedule_version=1").size)
            assertEquals(now, schedule(at, old, "?schedule_version=2"))
            read(
                at,
                old,
                "schedule?schedule_version=3",
            ).refused(404, "lending.loan_schedule_not_found")
            val change = read(at, old, "changes").expect(200).items().single()
            assertEquals("RESCHEDULE", change.text("kind"))
            assertEquals("1" to "2", versions(change))
            assertEquals(1, positions.of(at.tenant.id, old.id!!)?.timesRescheduled)
            assertEquals(emptyList(), findings(at))
            apply(at, id, payer).refused(409, "lending.application_wrong_state")
        }

        @Test
        fun `a restructure adds the arrears to the principal and the loan is late no more`() {
            val at = office()
            val old = running(at)
            val lateOn =
                at.tenant.today
                    .plusMonths(1)
                    .plusDays(10)
            fixture.accounts.moveTo(at, lateOn)
            context
                .getBean(LoanInterestTask::class.java)
                .dayLeft(at.tenant.id, lateOn.minusDays(1))
            val id = decided(at, old, "RESTRUCTURE", "52000.00")
            val before = balance(old.id!!)

            apply(at, id, fixture.payer(at)).expect(200)

            val after = balance(old.id!!)
            assertTrue(before.interestDue!!.signum() > 0)
            assertAmount(
                before.principalOutstanding!! + before.interestDue!!,
                after.principalOutstanding,
            )
            assertAmount(BigDecimal.ZERO, after.interestDue)
            assertEquals(0, after.daysPastDue)
            val change = read(at, old, "changes").expect(200).items().single()
            assertEquals("10", change.text("days_past_due_before"))
            assertTrue(change.text("capitalised_movement_id").isNotBlank())
            assertAmount(
                after.principalOutstanding!!,
                schedule(at, old, "").sumOf { BigDecimal(it.text("principal_due")) },
            )
            assertEquals(emptyList(), findings(at))
        }

        @Test
        fun `a loan that owes more than was decided keeps its schedule`() {
            val at = office()
            val old = running(at)
            val id = decided(at, old, "RESTRUCTURE", "50100.00")
            fixture.accounts.moveTo(at, at.tenant.today.plusMonths(1))

            val payer = fixture.payer(at)
            apply(at, id, payer).refused(409, "lending.amount_below_what_is_owed")

            assertEquals(1, loan(old.id!!).scheduleVersion)
            assertOwed("50000", old.id!!)
        }

        @Test
        fun `whoever approved a new schedule last does not apply it, and money has another way`() {
            val at = office()
            val old = running(at)
            val offered =
                fixture.accepted(at, old.memberId!!, about = fixture.about("RESCHEDULE", old.id!!))
            apply(at, offered.id, offered.approver).expect(403)

            val money = fixture.accepted(at)
            apply(at, money.id, fixture.payer(at)).refused(409, "lending.application_wrong_kind")
        }

        private fun office(): Office = fixture.office { topUpAllowed = true }

        /** A loan of 50,000 that was paid out today. */
        private fun running(at: Office): LoanAccountRecord {
            val offered = fixture.accepted(at)
            fixture.payOut(at, offered.id, fixture.payer(at)).expect(201)
            return dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.LOAN_APPLICATION_ID.eq(offered.id))
        }

        /** An accepted application of [kind] about [loan]. */
        private fun decided(
            at: Office,
            loan: LoanAccountRecord,
            kind: String,
            amount: String,
            instalments: Int = 12,
        ): UUID =
            fixture
                .accepted(
                    at,
                    loan.memberId!!,
                    mapOf("amount" to amount, "instalments" to instalments),
                    fixture.about(kind, loan.id!!),
                ).id

        private fun start(
            at: Office,
            loan: LoanAccountRecord,
            kind: String,
            amount: String,
            member: UUID = loan.memberId!!,
        ): LendingApi.Answer =
            api.post(
                at.tenant.id,
                at.captor,
                LoanReviewFixture.PATH,
                mapOf(
                    "member_id" to member,
                    "loan_product_id" to at.product,
                    "answers" to LoanApplicationFixture.ANSWERS + mapOf("amount" to amount),
                ) + fixture.about(kind, loan.id!!),
            )

        private fun apply(
            at: Office,
            id: UUID,
            person: UUID,
        ): LendingApi.Answer =
            api.post(
                at.tenant.id,
                person,
                "${LoanReviewFixture.PATH}/$id/new-schedule",
                mapOf("row_version" to fixture.reviews.version(id)),
            )

        private fun read(
            at: Office,
            loan: LoanAccountRecord,
            path: String,
        ): LendingApi.Answer =
            api.get(at.tenant.id, at.captor, "${ApiPaths.LOANS}/${loan.id}/$path")

        private fun schedule(
            at: Office,
            loan: LoanAccountRecord,
            query: String,
        ): List<JsonNode> = read(at, loan, "schedule$query").expect(200).items()

        private fun versions(change: JsonNode): Pair<String, String> =
            change.text("from_schedule_version") to change.text("to_schedule_version")

        private fun loan(id: UUID): LoanAccountRecord =
            dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(id))

        private fun balance(id: UUID): LoanBalanceRecord =
            dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(id))

        private fun assertOwed(
            principal: String,
            id: UUID,
        ) = assertAmount(BigDecimal(principal), balance(id).principalOutstanding)

        private fun assertAmount(
            expected: BigDecimal,
            actual: BigDecimal?,
        ) = assertEquals(0, expected.compareTo(actual), "$expected, $actual")

        private fun findings(at: Office): List<String> =
            context
                .getBean(NamedParameterJdbcTemplate::class.java)
                .query(
                    Files.readString(Path.of("docs/operations/sql/loan-positions.sql")),
                    mapOf("organisation_id" to at.tenant.id),
                ) { row, _ -> row.getString("finding") }

        private companion object {
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.LOAN_DISBURSE,
                    LendingPermissions.LOAN_VIEW,
                )
        }
    }
