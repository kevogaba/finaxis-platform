package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanOffsetFixture
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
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
import kotlin.test.assertTrue

/** Loans paid from the borrower's own savings and shares (#611, ADR 0069 N12). */
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration::class)
@SpringBootTest
class LoanOffsetApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val fixture = LoanOffsetFixture(context, dsl, database, api)

        @Test
        fun `one officer asks and another approves, which pays the loan from savings`() {
            val at = fixture.office()
            val loan = loan(at, earned = "100")
            val savings = fixture.savings(at, loan.memberId, "5000")
            val (asker, checker) = fixture.officer(at) to fixture.officer(at)

            val offset = asked(at, asker, loan, savings, "600")
            assertAmount("5000", saved(savings))
            assertAmount("12000", fixture.balance(loan).principalOutstanding)
            fixture
                .approve(at, asker, loan.id, offset)
                .refused(403, "deposits.offset_self_decision")

            val key = uuidV7()
            repeat(2) {
                val answer = fixture.approve(at, checker, loan.id, offset, key).expect(200)
                assertEquals("ACTIVE", answer.text("loan_status"))
                assertEquals("${loan.id}", answer.text("loan_id"))
            }

            assertAmount("4400", saved(savings))
            assertAmount("11500", fixture.balance(loan).principalOutstanding)
            assertAmount("0", fixture.balance(loan).interestAccrued)
            val paid = fixture.movements(loan, "REPAYMENT")
            assertEquals(setOf<String?>("DEPOSITS"), paid.map { it.paidFrom }.toSet())
            assertEquals(2, paid.map { it.journalEntryId }.toSet().size)
            assertEquals(setOf("REQUESTED", "APPROVED"), steps(at))
            fixture
                .approve(at, checker, loan.id, offset)
                .refused(409, "lending.offset_not_waiting")
        }

        @Test
        fun `an offset of all that is owed closes the loan, its charge included`() {
            val at = fixture.office()
            val version =
                dsl.fetchSingle(LOAN_PRODUCT_VERSION, LOAN_PRODUCT_VERSION.ID.eq(at.version))
            LoanProductRows(dsl).charge(version) { timing = "AT_PAYOFF" }
            val loan = loan(at, earned = "100.504")
            val savings = fixture.savings(at, loan.memberId, "20000")
            val (asker, checker) = fixture.officer(at) to fixture.officer(at)

            val quote = clearance(at, checker, loan).text("total")
            assertEquals("12220.50", quote)
            fixture
                .ask(at, asker, loan.id, savings, "12220.51")
                .refused(409, "lending.loan_movement_exceeds_balance")
            val offset = asked(at, asker, loan, savings, quote)
            val answer = fixture.approve(at, checker, loan.id, offset).expect(200)

            assertEquals("CLOSED", answer.text("loan_status"))
            with(fixture.balance(loan)) {
                listOf(principalOutstanding, interestAccrued, feesDue, penaltyDue).forEach {
                    assertAmount("0", it)
                }
            }
            assertEquals(at.tenant.today, fixture.row(loan).closedOn)
            assertAmount("7779.50", saved(savings))
            assertEquals(3, fixture.movements(loan, "REPAYMENT").size)
        }

        @Test
        fun `shares pay a loan that was not repaid`() {
            val at = fixture.office()
            val loan = loan(at, earned = "100")
            val shares = fixture.shares(at, loan.memberId, "2000")
            val (asker, checker) = fixture.officer(at) to fixture.officer(at)

            val offset = asked(at, asker, loan, shares, "700", fixture.ofShares(checker))
            fixture.approve(at, checker, loan.id, offset).expect(200)

            val held = dsl.fetchSingle(SHARE_BALANCE, SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(shares))
            assertAmount("1300", held.paidAmount)
            assertAmount("11400", fixture.balance(loan).principalOutstanding)
            assertAmount("0", fixture.balance(loan).interestAccrued)
            assertEquals(
                setOf<String?>("SHARES"),
                fixture.movements(loan, "REPAYMENT").map { it.paidFrom }.toSet(),
            )
        }

        @Test
        fun `only the borrower's own account pays, and only the loan it was asked for`() {
            val at = fixture.office()
            val loan = loan(at)
            val other = loan(at)
            val savings = fixture.savings(at, loan.memberId, "5000")
            val officer = fixture.officer(at)

            fixture
                .ask(at, officer, other.id, savings, "10")
                .refused(409, "lending.offset_of_another_member")
            assertEquals(0, requests(at))
            val offset = asked(at, officer, loan, savings, "10")
            fixture
                .approve(at, fixture.officer(at), other.id, offset)
                .refused(409, "lending.offset_not_waiting")
            fixture
                .approve(at, officer, loan.id, uuidV7())
                .refused(409, "lending.offset_not_waiting")
        }

        @Test
        fun `a savings product that credits other accounts than the loan's pays nothing`() {
            val at = fixture.office()
            val loan = loan(at, fees = "50")
            val savings = fixture.savings(at, loan.memberId, "5000", elsewhere = true)
            val offset = asked(at, fixture.officer(at), loan, savings, "100")

            fixture
                .approve(at, fixture.officer(at), loan.id, offset)
                .refused(409, "lending.offset_mapping_invalid")

            assertAmount("5000", saved(savings))
            assertAmount("50", fixture.balance(loan).feesDue)
            assertAmount("12000", fixture.balance(loan).principalOutstanding)
        }

        @Test
        fun `a request states what the account needs and nothing else`() {
            val at = fixture.office()
            val loan = loan(at)
            val savings = fixture.savings(at, loan.memberId, "5000")
            val officer = fixture.officer(at)
            val kind = mapOf("share_offset_kind" to "DEFAULT_SEIZURE")

            listOf(kind, mapOf("payer" to "SHARES")).forEach {
                fixture
                    .ask(at, officer, loan.id, savings, "10", it)
                    .refused(422, "lending.offset_invalid")
            }
            val stranger = fixture.officer(fixture.office())
            fixture
                .ask(at, officer, loan.id, savings, "10", fixture.ofShares(stranger))
                .refused(422, "lending.offset_invalid")
            listOf("payer", "account_id", "amount", "notice_given_on").forEach {
                fixture.ask(at, officer, loan.id, savings, "10", mapOf(it to null)).expect(400)
            }
            fixture.ask(at, officer, loan.id, savings, "-1").expect(400)
        }

        @Test
        fun `it takes the code for the loan and the one for the account`() {
            val at = fixture.office()
            val loan = loan(at)
            val savings = fixture.savings(at, loan.memberId, "5000")
            val lender = fixture.officer(at, LendingPermissions.LOAN_OFFSET)
            val saver = fixture.officer(at, "savings.offset")

            listOf(lender, saver).forEach {
                fixture.ask(at, it, loan.id, savings, "10").expect(403)
            }
            val offset = asked(at, fixture.officer(at), loan, savings, "10")
            listOf(lender, saver).forEach {
                fixture.approve(at, it, loan.id, offset).expect(403)
            }
            fixture.ask(at, fixture.officer(at), uuidV7(), savings, "10").expect(404)
        }

        @Test
        fun `another tenant's account, loan and request are not there`() {
            val at = fixture.office()
            val loan = loan(at)
            val savings = fixture.savings(at, loan.memberId, "5000")
            val offset = asked(at, fixture.officer(at), loan, savings, "10")
            val foreign = fixture.office()
            val own = loan(foreign)
            val officer = fixture.officer(foreign)

            val unknown = fixture.ask(foreign, officer, own.id, uuidV7(), "10")
            val theirs = fixture.ask(foreign, officer, own.id, savings, "10")
            assertTrue(unknown.status in REFUSALS, "${unknown.status}")
            assertEquals(unknown.status, theirs.status)
            fixture.ask(foreign, officer, loan.id, savings, "10").expect(404)
            fixture
                .approve(foreign, officer, own.id, offset)
                .refused(409, "lending.offset_not_waiting")
        }

        @Test
        fun `the clearance says what is owed today`() {
            val at = fixture.office()
            val loan = loan(at, earned = "100.504", fees = "50")
            val reader = fixture.officer(at, LendingPermissions.LOAN_VIEW)

            val clearance = clearance(at, reader, loan)

            assertEquals(at.tenant.today.asApiDate(), clearance.text("on"))
            assertEquals("KES", clearance.text("currency_code"))
            assertEquals(0, clearance.required("charges").size())
            assertEquals("12150.50", clearance.text("total"))
            val owed = clearance.required("owed")
            assertEquals(
                listOf("12000.00", "100.50", "50.00", "0.00"),
                listOf("principal", "interest", "fees", "penalty").map(owed::text),
            )
            val stranger = fixture.officer(at, "member.view")
            api.get(at.tenant.id, stranger, clearanceOf(loan.id)).expect(403)
            api.get(at.tenant.id, reader, clearanceOf(uuidV7())).expect(404)
        }

        private fun loan(
            at: Office,
            earned: String = "0",
            fees: String = "0",
        ): LoanAccount {
            val loan = fixture.accounts.paidOut(at)
            if (fees != "0") fixture.accounts.owe(at, loan, fees)
            fixture.accounts.earn(loan, earned)
            return loan
        }

        @Suppress("LongParameterList") // What a request says, as the fixture takes it.
        private fun asked(
            at: Office,
            person: UUID,
            loan: LoanAccount,
            account: UUID,
            amount: String,
            more: Map<String, Any?> = emptyMap(),
        ): UUID {
            val answer = fixture.ask(at, person, loan.id, account, amount, more).expect(201)
            return UUID.fromString(answer.text("offset_id"))
        }

        private fun clearanceOf(loan: UUID) = "${ApiPaths.LOANS}/$loan/clearance"

        private fun clearance(
            at: Office,
            person: UUID,
            loan: LoanAccount,
        ) = api.get(at.tenant.id, person, clearanceOf(loan.id)).expect(200)

        private fun saved(account: UUID): BigDecimal? =
            dsl
                .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
                .ledgerBalance

        private fun requests(at: Office): Int =
            dsl.fetchCount(DEPOSIT_OFFSET, DEPOSIT_OFFSET.ORGANISATION_ID.eq(at.tenant.id))

        private fun steps(at: Office): Set<String> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_OFFSET))
                .fetch { row ->
                    listOf("REQUESTED", "APPROVED").single { it in "${row.metadataJsonb}" }
                }.toSet()

        private fun assertAmount(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

        private companion object {
            val REFUSALS = setOf(403, 404, 409, 422)
            val AUTHORITIES =
                setOf(LendingPermissions.LOAN_OFFSET, LendingPermissions.LOAN_VIEW)
        }
    }
