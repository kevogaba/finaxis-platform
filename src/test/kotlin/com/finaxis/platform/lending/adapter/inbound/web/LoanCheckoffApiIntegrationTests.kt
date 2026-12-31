package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanReceiptsFixture
import com.finaxis.platform.lending.LoanReceiptsFixture.Setting
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests.Month
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests
import com.finaxis.platform.payments.adapter.inbound.web.id
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * A loan repaid by an employer (#616, ADR 0069 N15): the month's list asks for the next instalment,
 * the employer's payment becomes a repayment, and what was not deducted is shown with the loan.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class LoanCheckoffApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val requests = PaymentRequests(mockMvc, codec)
        private val checkoff = CheckoffRequests(requests, context, dsl)
        private val loans = LoanAccountFixture(context, dsl, database)
        private val fixture = LoanReceiptsFixture(checkoff.fixture, loans, database)
        private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.LOAN_VIEW))

        @Test
        fun `an employer's payment repays the instalment that the list asked for`() {
            val setting = fixture.setting()
            val (at, loan) = asked(setting)

            settle(at, "0001,1120", "1120")

            val repaid =
                dsl.fetchSingle(
                    LOAN_MOVEMENT,
                    LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id),
                    LOAN_MOVEMENT.MOVEMENT_TYPE.eq("REPAYMENT"),
                )
            assertEquals("RECEIPT", repaid.paidFrom)
            assertAmount("-118.36", repaid.interest)
            assertAmount("-1001.64", repaid.principal)
            assertEquals(emptyList(), deductions(setting, loan).map { it.text("kind") })
        }

        @Test
        fun `a month that was not deducted in full is shown with the loan`() {
            val setting = fixture.setting()
            val (at, loan) = asked(setting)

            settle(at, "0001,500", "500")

            val short = deductions(setting, loan).single()
            assertEquals("SHORT", short.text("kind"))
            assertEquals("01-07-2093", short.text("period"))
            assertEquals("1120.00", short.text("expected"))
            assertEquals("500.00", short.text("credited"))
            assertEquals("${at.employer}", short.text("employer_id"))

            val other = loans.office().tenant.id
            val stranger = loans.lending.officer(other, LendingPermissions.LOAN_VIEW)
            api
                .get(other, stranger, path(loan))
                .refused(404, "resource_not_found")
        }

        /** The month of the first instalment, for which one employee's loan was asked. */
        private fun asked(setting: Setting): Pair<Month, LoanAccount> {
            val member = loans.lending.member(setting.office.tenant)
            val loan = loans.paidOut(setting.office, member)
            val at = checkoff.month(setting.receiver, ahead = 1)
            checkoff.employee(at, "0001", member = member)

            checkoff.schedule(at)

            val line =
                dsl.fetchSingle(
                    CHECKOFF_SCHEDULE_LINE,
                    CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID.eq(at.cycle),
                )
            assertEquals("LOAN" to "${loan.id}", line.obligationType to line.obligationReference)
            assertAmount("1120", line.expectedAmount)
            loans.moveTo(
                setting.office,
                setting.office.tenant.today
                    .plusMonths(1),
            )
            return at to loan
        }

        /** Reads the employer's file [line], joins it to its payment of [amount] and credits it. */
        private fun settle(
            at: Month,
            line: String,
            amount: String,
        ) {
            val remittance = checkoff.remitted(at, line).id()
            val receipt = checkoff.pay(at, amount)
            with(requests) { checkoff.submit(at, remittance, receipt).expect(200) }
            val credited = with(requests) { checkoff.credit(at, remittance) }
            assertEquals("CREDITED", credited.text("status"))
        }

        private fun deductions(
            setting: Setting,
            loan: LoanAccount,
        ) = api
            .get(setting.office.tenant.id, viewer(setting), path(loan))
            .expect(200)
            .items()

        private fun viewer(setting: Setting) =
            loans.lending.officer(setting.office.tenant.id, LendingPermissions.LOAN_VIEW)

        private fun path(loan: LoanAccount) = "${ApiPaths.LOANS}/${loan.id}/deductions"

        private fun assertAmount(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, but was $actual")
    }
