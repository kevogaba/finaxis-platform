package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanReceiptsFixture
import com.finaxis.platform.lending.LoanReceiptsFixture.Setting
import com.finaxis.platform.lending.application.interest.LoanInterestTask
import com.finaxis.platform.lending.text
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests
import com.finaxis.platform.payments.adapter.inbound.web.id
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

/**
 * Month-end loan repayments by check-off at twice the average volume (#619): a month of daily
 * interest, one employer's list, its file and the repayment of every loan, each step timed and the
 * money added up at the end.
 *
 * **Not part of `test`, `check` or `qualityGate`.** `./gradlew loanRepaymentPeak` runs it alone;
 * `docs/development/loan-repayment-peak-test.md` says how to choose the volume and read the result.
 */
@Tag("loan-peak")
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Each one is a bean of the test's own context.
class LoanRepaymentPeakTest(
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
    private val dsl: DSLContext,
    private val interest: LoanInterestTask,
) {
    private val requests = PaymentRequests(mockMvc, codec)
    private val checkoff = CheckoffRequests(requests, context, dsl)
    private val loans = LoanAccountFixture(context, dsl, database)
    private val fixture = LoanReceiptsFixture(checkoff.fixture, loans, database)

    @Test
    fun `twice the average month repays every loan, once`() {
        val members =
            Integer.getInteger("peak.members")
                ?: (2 * Integer.getInteger("peak.average-members", AVERAGE_MEMBERS))
        val setting = fixture.setting()
        val at = checkoff.month(setting.receiver, ahead = 1)
        repeat(members) {
            val member = loans.lending.member(setting.office.tenant, "L-${payroll(it)}")
            loans.paidOut(setting.office, member)
            checkoff.employee(at, payroll(it), member = member)
        }
        val due =
            setting.office.tenant.today
                .plusMonths(1)
        loans.moveTo(setting.office, due)

        timed("a month of interest", members) {
            interest.dayLeft(setting.office.tenant.id, due.minusDays(1))
        }
        timed("schedule", members) { checkoff.schedule(at) }
        val lines = Array(members) { "${payroll(it)},$INSTALMENT" }
        val file = timed("file", members) { checkoff.remitted(at, *lines) }.id()
        val total = INSTALMENT.toBigDecimal() * members.toBigDecimal()
        val payment = checkoff.pay(at, total.toPlainString())
        with(requests) { checkoff.submit(at, file, payment).expect(200) }
        val credited = timed("repaying", members) { checkoff.credit(at, file) }

        assertEquals("CREDITED", credited.text("status"))
        assertRepaid(setting, members, total)
        checkoff.credit(at, file)
        assertRepaid(setting, members, total)
    }

    /** Requires one repayment for each loan, of [total] together, and that no loan is late. */
    private fun assertRepaid(
        setting: Setting,
        members: Int,
        total: BigDecimal,
    ) {
        val organisation = setting.office.tenant.id
        val (loansRepaid, repayments, amount) =
            dsl
                .select(
                    DSL.countDistinct(LOAN_MOVEMENT.LOAN_ACCOUNT_ID),
                    DSL.count(),
                    DSL.sum(LOAN_MOVEMENT.PRINCIPAL.plus(LOAN_MOVEMENT.INTEREST)),
                ).from(LOAN_MOVEMENT)
                .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisation))
                .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq("REPAYMENT"))
                .fetchSingle()
        assertEquals(members to members, loansRepaid to repayments)
        assertEquals(0, total.compareTo(amount.negate()))
        assertEquals(
            0,
            dsl.fetchCount(
                LOAN_BALANCE,
                LOAN_BALANCE.ORGANISATION_ID.eq(organisation),
                LOAN_BALANCE.PAST_DUE_SINCE.isNotNull,
            ),
        )
    }

    /** Runs [step] and prints how long it took for [members] loans. */
    private fun <T> timed(
        name: String,
        members: Int,
        step: () -> T,
    ): T {
        val (value, spent) = measureTimedValue(step)
        println("loan-peak $name: $members loans in $spent")
        return value
    }

    private fun payroll(number: Int): String = "P" + number.toString().padStart(6, '0')

    private companion object {
        /** Borrowers one employer pays for in an average month, unless the run says otherwise. */
        const val AVERAGE_MEMBERS = 2_500
        const val INSTALMENT = "1120"
    }
}
