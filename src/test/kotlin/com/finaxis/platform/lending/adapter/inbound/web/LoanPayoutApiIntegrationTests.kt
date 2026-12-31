package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import com.finaxis.platform.payments.domain.PaymentPermissions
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

/**
 * Full-stack proof of how a loan reaches the member (#610, ADR 0069 N8, N13): with the product's
 * charges, whole or in parts, by somebody who did not approve it.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanPayoutApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        private val database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val api =
            LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val payouts =
            LendingApi(mockMvc, codec, setOf(PaymentPermissions.PAYOUT_PREPARE))
        private val fixture = LoanPayoutFixture(context, dsl, database, api)

        @Test
        fun `a loan is paid out with the charges of its product`() {
            val at = fixture.office()
            fixture.charge(at) { value = BigDecimal("2") }
            fixture.charge(at) {
                code = "COVER"
                basis = "FLAT"
                value = BigDecimal("500")
                timing = "CAPITALISED"
                role = "INSURANCE_PAYABLE"
            }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            val answer = fixture.payOut(at, id, payer).expect(201)

            assertEquals("DISBURSED", answer.text("status"))
            val paid = answer.required("disbursement")
            assertEquals(
                listOf("1", "50500.00", "1500.00", "0.00", "49000.00", "BANK", "PAID"),
                listOf(
                    "tranche_number",
                    "gross_amount",
                    "charges_amount",
                    "cleared_amount",
                    "net_amount",
                    "channel",
                    "status",
                ).map(paid::text),
            )
            val loan = loanOf(id)
            assertEquals("ACTIVE", loan.status)
            assertAmount("50500", loan.approvedPrincipal)
            assertAmount("50500", owed(loan.id))
            assertAmount("50500", scheduled(loan))
            assertEquals(
                listOf("CHARGE" to "500", "CHARGE" to "1000", "DISBURSEMENT" to "49000"),
                movements(loan.id).sortedBy { it.principal }.map {
                    it.movementType to it.principal!!.stripTrailingZeros().toPlainString()
                },
            )
            val payout = dsl.fetchSingle(PAYOUT_INSTRUCTION, ofTenant(at))
            assertEquals("payout:${paid.id()}", payout.sourceReference)
            assertEquals("BANK", payout.channel)
            assertAmount("49000", payout.amount)

            val reader = fixture.reviews.officer(at, LendingPermissions.LOAN_VIEW)
            val path = "${ApiPaths.LOANS}/${loan.id}/disbursements"
            val listed = api.get(at.tenant.id, reader, path).expect(200).items()
            assertEquals(listOf(paid.id()), listed.map { it.id() })
            listOf("gross_amount", "charges_amount", "net_amount", "payout_id", "status").forEach {
                assertEquals(paid.required(it), listed.single().required(it), it)
            }
        }

        @Test
        fun `nobody changes the charges when they pay a loan out`() {
            val at = fixture.office()
            fixture.charge(at) { value = BigDecimal("2") }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            listOf("charges", "charges_amount", "net_amount").forEach {
                fixture.payOut(at, id, payer, more = mapOf(it to "0.00")).expect(400)
            }
            val paid = fixture.payOut(at, id, payer).expect(201).required("disbursement")
            assertEquals("1000.00", paid.text("charges_amount"))
        }

        @Test
        fun `a loan goes into the member's savings at once`() {
            val at = fixture.office()
            val offered = fixture.accepted(at)
            val savings = fixture.savings(at, offered.member)

            val paid =
                fixture
                    .payOut(at, offered.id, fixture.payer(at), "SAVINGS")
                    .expect(201)
                    .required("disbursement")

            assertEquals("$savings", paid.text("deposit_account_id"))
            assertTrue(paid.required("payout_id").isNull)
            val balance =
                dsl.fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(savings))
            assertAmount("50000", balance.ledgerBalance)
            assertAmount("50000", owed(loanOf(offered.id).id))
            assertEquals(0, dsl.fetchCount(PAYOUT_INSTRUCTION, ofTenant(at)))
        }

        @Test
        fun `without savings that take it nothing is paid out`() {
            val at = fixture.office()
            val offered = fixture.accepted(at)
            val payer = fixture.payer(at)
            val code = "lending.savings_unavailable"

            fixture.payOut(at, offered.id, payer, "SAVINGS").refused(409, code)
            fixture.savings(at, offered.member, elsewhere = true)
            fixture.payOut(at, offered.id, payer, "SAVINGS").refused(409, code)

            assertEquals(
                0,
                dsl.fetchCount(LOAN_ACCOUNT, LOAN_ACCOUNT.LOAN_APPLICATION_ID.eq(offered.id)),
            )
            // It can still go another way.
            fixture.payOut(at, offered.id, payer).expect(201)
        }

        @Test
        fun `there is a cheque and mobile money, and no cash`() {
            val at = fixture.office()
            val payer = fixture.payer(at)
            listOf("CHEQUE", "MOBILE_MONEY").forEach { channel ->
                val paid = fixture.payOut(at, fixture.accepted(at).id, payer, channel).expect(201)
                assertEquals(channel, paid.required("disbursement").text("channel"))
            }
            fixture.payOut(at, fixture.accepted(at).id, payer, "CASH").expect(400)
            // Nor does the payout become one while it waits.
            val waiting = dsl.fetchValues(PAYOUT_INSTRUCTION.ID, ofTenant(at)).first()
            val clerk =
                fixture.accounts.lending.officer(at.tenant.id, PaymentPermissions.PAYOUT_PREPARE)

            fun by(channel: String) =
                payouts.post(
                    at.tenant.id,
                    clerk,
                    "${ApiPaths.PAYOUTS}/$waiting/channel",
                    mapOf("channel" to channel, "row_version" to 0),
                )
            by("CASH").refused(409, "payments.payout_channel_not_allowed")
            by("BANK").expect(200)
        }

        @Test
        fun `a product that allows it pays in parts, with the charges once`() {
            val at = fixture.office { tranchesAllowed = true }
            fixture.charge(at) { value = BigDecimal("1") }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            assertEquals(
                listOf("1", "20000.00", "500.00", "19500.00"),
                part(at, id, payer, "20000"),
            )
            assertAmount("20000", owed(loanOf(id).id))
            assertAmount("20000", scheduled(loanOf(id)))
            assertEquals(listOf("2", "10000.00", "0.00", "10000.00"), part(at, id, payer, "10000"))
            assertAmount("30000", scheduled(loanOf(id)))
            listOf("20000.01", "0.00", "0.001").forEach {
                fixture
                    .payOut(at, id, payer, more = mapOf("amount" to it))
                    .refused(422, "lending.payout_amount_invalid")
            }
            assertEquals(listOf("3", "20000.00", "0.00", "20000.00"), part(at, id, payer, null))
            assertAmount("50000", owed(loanOf(id).id))
            assertEquals(3, loanOf(id).scheduleVersion)
            fixture.payOut(at, id, payer).refused(409, "lending.loan_fully_paid_out")
        }

        @Test
        fun `another part waits until nothing is overdue`() {
            val at = fixture.office { tranchesAllowed = true }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)
            part(at, id, payer, "20000")
            database.ownerDsl
                .update(LOAN_SCHEDULE_LINE)
                .set(LOAN_SCHEDULE_LINE.PERIOD_FROM, at.tenant.today.minusDays(40))
                .set(LOAN_SCHEDULE_LINE.DUE_ON, at.tenant.today.minusDays(10))
                .where(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loanOf(id).id))
                .and(LOAN_SCHEDULE_LINE.INSTALMENT_NUMBER.eq(1))
                .execute()

            fixture.payOut(at, id, payer).refused(409, "lending.loan_instalment_overdue")
        }

        @Test
        fun `a product that does not allow parts pays all of it`() {
            val at = fixture.office()
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            fixture
                .payOut(at, id, payer, more = mapOf("amount" to "49999.99"))
                .refused(422, "lending.tranches_not_allowed")
            fixture.payOut(at, id, payer, more = mapOf("amount" to "50000.00")).expect(201)
            fixture.payOut(at, id, payer).refused(409, "lending.loan_fully_paid_out")
        }

        @Test
        fun `whoever approved it last or has an interest in it does not pay it out`() {
            val at = fixture.office()
            val lending = fixture.reviews.offices.lending
            val both =
                lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_BOARD_APPROVE,
                    LendingPermissions.LOAN_DISBURSE,
                )
            val offered = fixture.offered(at, approver = both)
            fixture.accept(at, offered.id).expect(200)
            val own = insider(at, offered.member)

            fixture
                .payOut(at, offered.id, both)
                .refused(403, "lending.payer_approved_loan")
            fixture
                .payOut(at, offered.id, own)
                .refused(403, "lending.payer_is_interested")
            assertEquals(2, denied(at))
            fixture
                .payOut(
                    at,
                    offered.id,
                    fixture.reviews.officer(at, LendingPermissions.LOAN_APPRAISE),
                ).refused(403, "forbidden")
            fixture.payOut(at, offered.id, fixture.payer(at)).expect(201)
        }

        @Test
        fun `only an accepted loan of a member in good standing is paid out, once`() {
            val at = fixture.office()
            val payer = fixture.payer(at)
            val offered = fixture.offered(at)
            fixture
                .payOut(at, offered.id, payer)
                .refused(409, "lending.application_wrong_state")
            fixture.accept(at, offered.id).expect(200)
            suspended(offered.member, "SUSPENDED")
            fixture
                .payOut(at, offered.id, payer)
                .refused(409, "lending.member_not_eligible")
            suspended(offered.member, "ACTIVE")

            val path = "${LoanReviewFixture.PATH}/${offered.id}/payouts"
            val version = fixture.reviews.version(offered.id)
            val key = uuidV7()
            val answers =
                List(2) {
                    val body = mapOf("row_version" to version, "channel" to "BANK")
                    api.post(at.tenant.id, payer, path, body, key).expect(201)
                }
            assertEquals(answers[0], answers[1])
            api
                .post(
                    at.tenant.id,
                    payer,
                    path,
                    mapOf("row_version" to version, "channel" to "BANK"),
                ).refused(409, "lending.application_stale")
            assertEquals(1, dsl.fetchCount(PAYOUT_INSTRUCTION, ofTenant(at)))
        }

        @Test
        fun `the law's limits are asked again when the money leaves`() {
            val at = fixture.office()
            val id = fixture.accepted(at).id
            // Five percent of this is less than the loan.
            fixture.reviews.coreCapital(at.tenant, "900000")

            fixture
                .payOut(at, id, fixture.payer(at))
                .refused(409, "lending.appraisal_failed")
        }

        /** Pays [amount] of [id] out; its number, gross amount, charges and net amount. */
        private fun part(
            at: Office,
            id: UUID,
            payer: UUID,
            amount: String?,
        ): List<String> {
            val paid =
                fixture
                    .payOut(at, id, payer, more = mapOf("amount" to amount))
                    .expect(201)
                    .required("disbursement")
            return listOf("tranche_number", "gross_amount", "charges_amount", "net_amount")
                .map(paid::text)
        }

        /** Somebody who may pay loans out and is [member] by the register. */
        private fun insider(
            at: Office,
            member: UUID,
        ): UUID {
            val login = fixture.payer(at)
            val path = ApiPaths.LOAN_INSIDERS
            val body =
                mapOf(
                    "member_id" to member,
                    "capacity" to "EMPLOYEE",
                    "user_account_id" to login,
                    "effective_from" to at.tenant.today.asApiDate(),
                )
            val entry =
                api
                    .post(at.tenant.id, at.tenant.maker, path, body)
                    .expect(201)
                    .id()
            api.post(at.tenant.id, at.tenant.checker, "$path/$entry/approve").expect(200)
            return login
        }

        private fun suspended(
            member: UUID,
            status: String,
        ) = dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, status)
            .where(MEMBER.ID.eq(member))
            .execute()

        private fun loanOf(application: UUID) =
            dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.LOAN_APPLICATION_ID.eq(application))

        private fun owed(loan: UUID?): BigDecimal? =
            dsl
                .fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan))
                .principalOutstanding

        /** The principal that the running schedule of [loan] asks for. */
        private fun scheduled(loan: LoanAccountRecord): BigDecimal =
            dsl
                .fetch(
                    LOAN_SCHEDULE_LINE,
                    LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id),
                    LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(loan.scheduleVersion),
                ).sumOf { it.principalDue!! }

        private fun movements(loan: UUID?) =
            dsl.fetch(LOAN_MOVEMENT, LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan)).toList()

        private fun ofTenant(at: Office) = PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(at.tenant.id)

        private fun denied(at: Office): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_PAY_OUT),
                AUDIT_EVENT.OUTCOME.eq("DENIED"),
            )

        private fun assertAmount(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

        private companion object {
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.LOAN_DISBURSE,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                )
        }
    }
