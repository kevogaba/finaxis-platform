package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.adapter.outbound.persistence.LoanFeesProof
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/** Penalties, charges and interest that a member need not pay (#614, ADR 0069 N10, N14). */
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration::class)
@SpringBootTest
class LoanWaiverApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        private val database: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val fixture = LoanAccountFixture(context, dsl, database)
        private val reviews = LoanReviewFixture(context, dsl, database, api)

        @Test
        fun `a waiver by its requester is refused, and another person's takes it off the loan`() {
            val at = fixture.office()
            val loan = late(at)
            val asker = waiver(at, "1000")

            val id = asked(at, asker, loan, "PENALTY_WAIVER", "56.00")
            assertAmount("56", balance(loan).penaltyDue)
            act(at, asker, id, "approve").refused(403, "lending.self_decision")
            act(at, asker, id, "reject", REASON).refused(403, "lending.self_decision")

            val key = uuidV7()
            val checker = waiver(at, "1000")
            repeat(2) {
                api
                    .post(at.tenant.id, checker, "$PATH/$id/approve", key = key)
                    .expect(200)
            }

            assertAmount("0", balance(loan).penaltyDue)
            val movement =
                dsl.fetchSingle(
                    LOAN_MOVEMENT,
                    LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id),
                    LOAN_MOVEMENT.MOVEMENT_TYPE.eq("WAIVER"),
                )
            val answer = api.get(at.tenant.id, checker, "$PATH/$id").expect(200)
            assertEquals("${movement.id}", answer.text("movement_id"))
            assertEquals("APPROVED", answer.required("decision").text("status"))
            assertEquals("Paid by mistake elsewhere", answer.text("reason"))
            act(at, checker, id, "approve").expect(409)
            val today = at.tenant.today
            val proof = context.getBean(LoanFeesProof::class.java)
            assertEquals(0, proof.violations(at.tenant.id, today, today, 10))
        }

        @Test
        fun `an approver needs a limit that covers it, and no interest in the loan`() {
            val at = fixture.office()
            val loan = late(at)
            val id = asked(at, waiver(at, "1"), loan, "PENALTY_WAIVER", "56.00")

            listOf(reviews.officer(at, LendingPermissions.LOAN_WAIVER_APPROVE), waiver(at, "55.99"))
                .forEach {
                    act(at, it, id, "approve").refused(403, "lending.waiver_authority_limit")
                }
            val related = waiver(at, "1000")
            insider(at, loan.memberId, related)
            act(at, related, id, "approve").refused(403, "lending.waiver_decider_is_interested")

            assertEquals(3, denied(at))
            assertAmount("56", balance(loan).penaltyDue)
            act(at, waiver(at, "56"), id, "approve").expect(200)
        }

        @Test
        fun `a society may let the requester approve, who still needs the limit`() {
            val at = fixture.office()
            val loan = late(at)
            fixture.lending.switchOff(at.tenant, SWITCH)
            val asker = waiver(at, "56")
            val id = asked(at, asker, loan, "PENALTY_WAIVER", "56.00")

            act(at, asker, id, "approve").expect(200)

            val row = dsl.fetchSingle(LOAN_ADJUSTMENT, LOAN_ADJUSTMENT.ID.eq(id))
            assertEquals(true, row.selfApproved)
        }

        @Test
        fun `nobody waives more than is owed of the part, nor principal`() {
            val at = fixture.office()
            val loan = late(at)
            fixture.owe(at, loan, "100")
            fixture.earn(loan, "30.555")
            val officer = waiver(at, "1000")

            val excess = "lending.waiver_exceeds_waivable"
            ask(at, officer, loan.id, "PENALTY_WAIVER", "56.01").refused(409, excess)
            ask(at, officer, loan.id, "INTEREST_WAIVER", "30.56").refused(409, excess)
            ask(at, officer, loan.id, "PRINCIPAL_WAIVER", "1").expect(400)
            ask(at, officer, loan.id, "PENALTY_WAIVER", "0").refused(422, "lending.field_invalid")
            ask(at, officer, loan.id, "PENALTY_WAIVER", "1.005")
                .refused(422, "lending.field_invalid")
            ask(at, officer, loan.id, "PENALTY_WAIVER", "-1").expect(400)
            ask(at, officer, loan.id, "PENALTY_WAIVER", "1", reason = " ").expect(422)

            asked(at, officer, loan, "PENALTY_WAIVER", "56")
            ask(at, officer, loan.id, "PENALTY_WAIVER", "1").refused(409, "lending.pending_exists")
            val interest = asked(at, officer, loan, "INTEREST_WAIVER", "30.55")
            act(at, waiver(at, "1000"), interest, "approve").expect(200)
            assertAmount("0.005", balance(loan).interestAccrued)
        }

        @Test
        fun `a charge that fell due today can be waived before the day's end adds it`() {
            val at = fixture.office()
            val version =
                dsl.fetchSingle(LOAN_PRODUCT_VERSION, LOAN_PRODUCT_VERSION.ID.eq(at.version))
            LoanProductRows(dsl).charge(version) { timing = "PERIODIC" }
            val loan = fixture.paidOut(at)
            database.ownerDsl
                .update(LOAN_SCHEDULE_LINE)
                .set(LOAN_SCHEDULE_LINE.FEES_DUE, BigDecimal("120"))
                .where(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
                .execute()
            val officer = waiver(at, "1000")

            ask(at, officer, loan.id, "FEE_WAIVER", "1")
                .refused(409, "lending.waiver_exceeds_waivable")
            fixture.moveTo(at, at.tenant.today.plusMonths(1))
            val id = asked(at, officer, loan, "FEE_WAIVER", "120")
            act(at, waiver(at, "1000"), id, "approve").expect(200)

            assertAmount("0", balance(loan).feesDue)
        }

        @Test
        fun `less may be owed by the time somebody approves`() {
            val at = fixture.office()
            val loan = late(at)
            val id = asked(at, waiver(at, "1"), loan, "PENALTY_WAIVER", "56")
            val paid = LoanParts(penalty = BigDecimal("-10"))
            fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, paid)

            act(at, waiver(at, "1000"), id, "approve")
                .refused(409, "lending.waiver_exceeds_waivable")

            assertAmount("46", balance(loan).penaltyDue)
        }

        @Test
        fun `a waiver of all that is left closes the loan`() {
            val at = fixture.office()
            val loan = late(at)
            val paid = LoanParts(principal = BigDecimal("-12000"))
            fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, paid)
            val id = asked(at, waiver(at, "1"), loan, "PENALTY_WAIVER", "56")

            act(at, waiver(at, "1000"), id, "approve").expect(200)

            val row = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(loan.id))
            assertEquals("CLOSED" to at.tenant.today, row.status to row.closedOn)
            ask(at, waiver(at, "1"), loan.id, "PENALTY_WAIVER", "1").expect(409)
        }

        @Test
        fun `a request is rejected with a reason or taken back, and listed`() {
            val at = fixture.office()
            val loan = late(at)
            val (asker, checker) = waiver(at, "1") to waiver(at, "1000")

            val rejected = asked(at, asker, loan, "PENALTY_WAIVER", "56")
            act(at, checker, rejected, "reject", mapOf("reason" to "")).expect(422)
            act(at, checker, rejected, "withdraw").refused(403, "lending.not_proposer")
            act(at, checker, rejected, "reject", REASON).expect(200)
            val withdrawn = asked(at, asker, loan, "PENALTY_WAIVER", "5")
            act(at, asker, withdrawn, "withdraw").expect(200)
            val waiting = asked(at, asker, loan, "PENALTY_WAIVER", "6")

            val reader = reviews.officer(at, LendingPermissions.LOAN_VIEW)
            val of = "$PATH?loan_id=${loan.id}"
            assertEquals(listOf(waiting, withdrawn, rejected), listed(at, reader, of))
            assertEquals(listOf(rejected), listed(at, reader, "$of&status=REJECTED"))
            assertEquals(emptyList(), listed(at, reader, "$PATH?loan_id=${uuidV7()}"))
            act(at, reader, waiting, "approve").expect(403)
            ask(at, reader, loan.id, "FEE_WAIVER", "1").expect(403)
        }

        @Test
        fun `another tenant's loan and waiver are not there`() {
            val at = fixture.office()
            val loan = late(at)
            val id = asked(at, waiver(at, "1"), loan, "PENALTY_WAIVER", "56")
            val foreign = fixture.office()
            val officer = waiver(foreign, "1000")

            ask(foreign, officer, loan.id, "PENALTY_WAIVER", "1").expect(404)
            listOf("approve", "withdraw").forEach { act(foreign, officer, id, it).expect(404) }
            act(foreign, officer, id, "reject", REASON).expect(404)
            api.get(foreign.tenant.id, officer, "$PATH/$id").expect(404)
            assertEquals(emptyList(), listed(foreign, officer, PATH))
        }

        @Test
        fun `the member's export tells the reasons until they are erased`() {
            val at = fixture.office()
            val loan = late(at)
            val id = asked(at, waiver(at, "1"), loan, "PENALTY_WAIVER", "56")
            act(at, waiver(at, "1000"), id, "reject", REASON).expect(200)

            assertEquals(
                listOf("Paid by mistake elsewhere", REASON.getValue("reason")),
                notes(at, loan),
            )
            context.getBean(TransactionTemplate::class.java).executeWithoutResult {
                context.getBeansOfType(MemberDataEraser::class.java).values.forEach { eraser ->
                    eraser.erase(at.tenant.id, loan.memberId, at.captor)
                }
            }
            assertEquals(listOf("[erased]", "[erased]"), notes(at, loan))
        }

        /** A loan of 12,000 that owes a penalty of 56. */
        private fun late(at: Office): LoanAccount {
            val loan = fixture.paidOut(at)
            val penalty = LoanParts(penalty = BigDecimal("56"))
            fixture.move(at, loan, LoanPostingEvent.LOAN_PENALTY, penalty)
            return loan
        }

        /** Enters [login] in the register as that of [member], who works for the society. */
        private fun insider(
            at: Office,
            member: UUID,
            login: UUID,
        ) {
            val body =
                mapOf(
                    "member_id" to member,
                    "capacity" to "EMPLOYEE",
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
        }

        /** Somebody who may ask for waivers and approve them up to [amount]. */
        private fun waiver(
            at: Office,
            amount: String,
        ): UUID =
            reviews.limited(
                at,
                amount,
                AuthorityOperationClass.LOAN_WAIVE,
                LendingPermissions.LOAN_WAIVER_REQUEST,
                LendingPermissions.LOAN_WAIVER_APPROVE,
            )

        @Suppress("LongParameterList") // What a request says.
        private fun ask(
            at: Office,
            person: UUID,
            loan: UUID,
            kind: String,
            amount: String,
            reason: String = "Paid by mistake elsewhere",
        ) = api.post(
            at.tenant.id,
            person,
            "${ApiPaths.LOANS}/$loan/waivers",
            mapOf("kind" to kind, "amount" to amount, "reason" to reason),
        )

        private fun asked(
            at: Office,
            person: UUID,
            loan: LoanAccount,
            kind: String,
            amount: String,
        ): UUID = ask(at, person, loan.id, kind, amount).expect(201).id()

        private fun act(
            at: Office,
            person: UUID,
            id: UUID,
            act: String,
            body: Map<String, Any?>? = null,
        ) = api.post(at.tenant.id, person, "$PATH/$id/$act", body)

        private fun listed(
            at: Office,
            person: UUID,
            path: String,
        ): List<UUID> =
            api
                .get(at.tenant.id, person, path)
                .expect(200)
                .items()
                .map { it.id() }

        private fun notes(
            at: Office,
            loan: LoanAccount,
        ): List<String> =
            context
                .getBeansOfType(MemberHoldings::class.java)
                .values
                .flatMap { it.of(at.tenant.id, loan.memberId) }
                .single { it.kind == "LOAN" }
                .notes

        private fun denied(at: Office): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_WAIVER_APPROVE),
                AUDIT_EVENT.OUTCOME.eq("DENIED"),
            )

        private fun balance(loan: LoanAccount): LoanBalanceRecord =
            dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

        private fun assertAmount(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

        private companion object {
            const val PATH = ApiPaths.LOAN_WAIVERS
            const val SWITCH = "require_maker_checker_for_loan_waivers"
            val REASON = mapOf("reason" to "It was charged rightly")
            val AUTHORITIES =
                setOf(
                    LendingPermissions.LOAN_WAIVER_REQUEST,
                    LendingPermissions.LOAN_WAIVER_APPROVE,
                    LendingPermissions.LOAN_VIEW,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                )
        }
    }
