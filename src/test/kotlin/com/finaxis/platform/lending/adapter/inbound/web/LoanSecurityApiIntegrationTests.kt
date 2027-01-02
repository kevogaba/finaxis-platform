package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.records.DepositHoldRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanOffsetFixture
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.repayment.LoanObligations
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Loans secured by the borrower's own deposits (#613, ADR 0069 N11): pledged when the offer is
 * accepted, freed as the loan is repaid, and never backing a second loan.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanSecurityApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        private val database: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val fixture = LoanPayoutFixture(context, dsl, database, api)

        @Test
        fun `deposits are pledged at acceptance and back no second loan`() {
            val at = office("DEPOSITS" to 80)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = savings(at, member, "60000")
            val first = offered(at, member)
            val second = offered(at, member)
            assertEquals(emptyList(), pledged(savings))
            assertEquals("DEPOSITS MET ", security(at, second))

            fixture.accept(at, first).expect(200)

            assertPledged("40000", savings, first)
            assertEquals("DEPOSITS MET ", security(at, first))
            assertEquals("DEPOSITS NOT_MET DEPOSITS_TOO_LOW", security(at, second))
            fixture.accept(at, second).refused(409, "lending.security_not_met")
            assertEquals("OFFERED", status(second))
            assertPledged("40000", savings, first)

            hold(savings, "100000")
            fixture.accept(at, second).expect(200)
            assertPledged("40000", savings, second)
        }

        @Test
        fun `deposits that do not cover the loan are not confirmed`() {
            val at = office("DEPOSITS" to 100)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = savings(at, member, "49999.99")
            val id = fixture.reviews.handedIn(at, member = member)
            fixture.reviews.appraise(at, id)

            confirm(at, id).refused(409, "lending.security_not_met")

            hold(savings, "50000")
            confirm(at, id).expect(200)
        }

        @Test
        fun `an application that needs collateral waits and says why`() {
            val at = office("DEPOSITS" to 50, "COLLATERAL" to 50)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            savings(at, member, "60000")
            val id = fixture.reviews.handedIn(at, member = member)
            fixture.reviews.appraise(at, id)

            val refusal = confirm(at, id).expect(409)

            assertEquals("lending.security_provider_missing", refusal.text("code"))
            assertTrue("COLLATERAL" in refusal.text("detail"))
            assertEquals("IN_REVIEW", status(id))
            assertEquals("DEPOSITS MET , COLLATERAL NOT_AVAILABLE ", security(at, id))
        }

        @Test
        fun `a pledge follows what is owed and is freed when the loan is cleared`() {
            val at = office("DEPOSITS" to 100)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = savings(at, member, "50000")
            val id = offered(at, member)
            fixture.accept(at, id).expect(200)
            val loan = paidOut(at, id)

            val part = pay(at, loan, "20000", "receipt-1")
            assertPledged("30000", savings, id)
            undo(at, part, "receipt-1")
            assertPledged("50000", savings, id)

            val rest = pay(at, loan, "50000", "receipt-2")
            assertEquals(emptyList(), pledged(savings))
            assertEquals(emptyList(), findings(at))
            // Money that is gone by now does not stop the undoing.
            hold(savings, "10000")
            undo(at, rest, "receipt-2")
            assertPledged("10000", savings, id)
        }

        @Test
        fun `an accepted loan given up before its payout frees the deposits`() {
            val at = office("DEPOSITS" to 100)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = savings(at, member, "50000")
            val id = offered(at, member)
            fixture.accept(at, id).expect(200)

            withdraw(at, id).expect(200)

            assertEquals("WITHDRAWN", status(id))
            assertEquals(emptyList(), pledged(savings))
            fixture.reviews
                .read(at, id, SECURITY)
                .refused(409, "lending.application_wrong_state")

            // The operator's query finds a pledge that was left on it.
            assertEquals(emptyList(), findings(at))
            val now = OffsetDateTime.now()
            dsl.newRecord(DEPOSIT_HOLD).apply {
                organisationId = at.tenant.id
                depositAccountId = savings
                holdKind = "LOAN_COLLATERAL"
                amount = BigDecimal.TEN
                obligationReference = "$id:$savings"
                status = "ACTIVE"
                createdAt = now
                updatedAt = now
                insert()
            }
            assertEquals(listOf("PLEDGE_LEFT"), findings(at))
        }

        @Test
        fun `nobody gives up a loan that was paid out`() {
            val at = office("DEPOSITS" to 100)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = savings(at, member, "50000")
            val id = offered(at, member)
            fixture.accept(at, id).expect(200)
            paidOut(at, id)

            withdraw(at, id).refused(409, "lending.application_wrong_state")
            assertPledged("50000", savings, id)
        }

        @Test
        fun `pledged savings pay the very loan they secure`() {
            val at = office("DEPOSITS" to 100, law = mapOf("deposit_offset_notice_days" to "0"))
            val offsets = LoanOffsetFixture(context, dsl, database, api)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = offsets.savings(at, member, "50000")
            val id = offered(at, member)
            fixture.accept(at, id).expect(200)
            val loan = paidOut(at, id)
            val (asker, checker) = offsets.officer(at) to offsets.officer(at)

            val offset =
                offsets.ask(at, asker, loan.id, savings, "20000").expect(201).text("offset_id")
            offsets.approve(at, checker, loan.id, UUID.fromString(offset)).expect(200)

            assertPledged("30000", savings, id)
            assertEquals(
                0,
                BigDecimal("30000").compareTo(offsets.balance(loan).principalOutstanding),
            )
        }

        @Test
        fun `a loan paid from its security stays covered as far as the deposits reach`() {
            val at = office("DEPOSITS" to 80, law = mapOf("deposit_offset_notice_days" to "0"))
            val offsets = LoanOffsetFixture(context, dsl, database, api)
            val member =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            val savings = offsets.savings(at, member, "60000")
            val id = offered(at, member)
            fixture.accept(at, id).expect(200)
            val loan = paidOut(at, id)
            assertPledged("40000", savings, id)
            val (asker, checker) = offsets.officer(at) to offsets.officer(at)

            // 20,000 of the 60,000 are free, so the offset needs nothing of the pledge.
            val offset =
                offsets.ask(at, asker, loan.id, savings, "20000").expect(201).text("offset_id")
            offsets.approve(at, checker, loan.id, UUID.fromString(offset)).expect(200)

            assertPledged("24000", savings, id)
        }

        @Test
        fun `the security of an application is read at its own branch only`() {
            val at = office("DEPOSITS" to 100)
            val id = fixture.reviews.handedIn(at)
            val stranger = office("DEPOSITS" to 100)

            fixture.reviews.read(stranger, id, SECURITY).expect(404)
            val nobody =
                fixture.reviews.offices.lending
                    .officer(at.tenant.id, "member.view")
            fixture.reviews.read(at, id, SECURITY, nobody).expect(403)
        }

        private fun office(
            vararg asked: Pair<String, Int>,
            law: Map<String, String> = emptyMap(),
        ): Office {
            val security =
                asked.joinToString(prefix = "[", postfix = "]") { (kind, cover) ->
                    """{"kind":"$kind","cover_percent":"$cover"}"""
                }
            return fixture.office(law = law) {
                route = arrayOf("APPRAISAL", "SECURITY_CONFIRMATION")
                this.security = JSONB.valueOf(security)
            }
        }

        private fun savings(
            at: Office,
            member: UUID,
            amount: String,
        ): UUID = fixture.savings(at, member).also { hold(it, amount) }

        /** Makes [amount] what the account [savings] holds. */
        private fun hold(
            savings: UUID,
            amount: String,
        ) {
            dsl
                .update(DEPOSIT_BALANCE)
                .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal(amount))
                .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(savings))
                .execute()
        }

        private fun offered(
            at: Office,
            member: UUID,
        ): UUID {
            val id = fixture.reviews.handedIn(at, member = member)
            fixture.reviews.appraise(at, id)
            confirm(at, id).expect(200)
            val board = fixture.reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            fixture.reviews.decide(at, id, board, "APPROVE").expect(200)
            return id
        }

        private fun confirm(
            at: Office,
            id: UUID,
        ): LendingApi.Answer {
            val officer = fixture.reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            return fixture.reviews.decide(at, id, officer, "CONFIRM")
        }

        private fun withdraw(
            at: Office,
            id: UUID,
        ): LendingApi.Answer {
            val body =
                mapOf("row_version" to fixture.reviews.version(id), "reason" to "Not needed")
            return api.post(
                at.tenant.id,
                at.captor,
                "${LoanReviewFixture.PATH}/$id/withdraw",
                body,
            )
        }

        private fun paidOut(
            at: Office,
            id: UUID,
        ): LoanAccount {
            fixture.payOut(at, id, fixture.payer(at)).expect(201)
            return fixture.accounts.posting(at) {
                val loans = context.getBean(LoanMovementService::class.java)
                checkNotNull(loans.ofApplication(at.tenant.id, id, at.captor))
            }
        }

        /** Pays [amount] on [loan] as a receipt does, and returns the journal. */
        private fun pay(
            at: Office,
            loan: LoanAccount,
            amount: String,
            reference: String,
        ): UUID {
            val payment =
                ObligationPayment(
                    at.tenant.id,
                    at.captor,
                    loan.memberId,
                    "${loan.id}",
                    BigDecimal(amount),
                    reference,
                )
            val outcome = fixture.accounts.posting(at) { obligations().apply(payment) }
            return (outcome as ObligationOutcome.Applied).journalEntryId
        }

        private fun undo(
            at: Office,
            journal: UUID,
            reference: String,
        ) {
            val lending = fixture.reviews.offices.lending
            val person = lending.officer(at.tenant.id, "journal.reverse")
            fixture.accounts.posting(at, person = person) {
                obligations().reverse(
                    ObligationReversal(at.tenant.id, person, reference, journal, "Wrong"),
                )
            }
        }

        private fun obligations() = context.getBean(LoanObligations::class.java)

        /** Each kind of security of [id] with its state and reasons. */
        private fun security(
            at: Office,
            id: UUID,
        ): String =
            fixture.reviews
                .read(at, id, SECURITY)
                .expect(200)
                .required("security")
                .values()
                .joinToString { finding ->
                    val reasons = finding.get("reasons").values().joinToString { it.asString() }
                    "${finding.text("kind")} ${finding.text("state")} $reasons"
                }

        private fun findings(at: Office): List<String> =
            context
                .getBean(NamedParameterJdbcTemplate::class.java)
                .query(
                    Files.readString(Path.of("docs/operations/sql/loan-positions.sql")),
                    mapOf("organisation_id" to at.tenant.id),
                ) { row, _ -> row.getString("finding") }

        private fun status(id: UUID): String? =
            dsl.fetchSingle(LOAN_APPLICATION, LOAN_APPLICATION.ID.eq(id)).status

        private fun pledged(savings: UUID): List<DepositHoldRecord> =
            dsl
                .selectFrom(DEPOSIT_HOLD)
                .where(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(savings))
                .and(DEPOSIT_HOLD.STATUS.eq("ACTIVE"))
                .fetch()

        /** Requires that [savings] backs the loan of [application] with [amount]. */
        private fun assertPledged(
            amount: String,
            savings: UUID,
            application: UUID,
        ) {
            val hold =
                pledged(savings).single { it.obligationReference == "$application:$savings" }
            assertEquals("LOAN_COLLATERAL", hold.holdKind)
            assertEquals(0, BigDecimal(amount).compareTo(hold.amount), "$amount, ${hold.amount}")
        }

        private companion object {
            const val SECURITY = "/security"
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.LOAN_DISBURSE,
                    LendingPermissions.LOAN_OFFSET,
                    LendingPermissions.LOAN_VIEW,
                )
        }
    }
