package com.finaxis.platform.lending.application.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.application.interest.LoanDayEndChecks
import com.finaxis.platform.lending.application.interest.LoanInterestTask
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** What lending tells the rest of the platform of a member with loans (#616, ADR 0069 N15). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Each one is a bean of the test's own context.
class LoanBorrowersIntegrationTests(
    private val dsl: DSLContext,
    private val clearance: LoanExitClearance,
    private val guarantors: GuarantorEligibility,
    private val dayEnd: LoanDayEndChecks,
    private val interest: LoanInterestTask,
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)
    private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.APPLICATION_CAPTURE))
    private val reviews = LoanReviewFixture(context, dsl, database, api)

    @Test
    fun `nobody leaves with a loan, or while one is being decided`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        assertEquals(setOf("loan_running"), blockers(at, loan.memberId))
        val stranger = fixture.office()
        assertEquals(emptySet(), blockers(stranger, loan.memberId))

        dsl
            .update(LOAN_ACCOUNT)
            .set(LOAN_ACCOUNT.STATUS, "CLOSED")
            .set(LOAN_ACCOUNT.CLOSED_ON, at.tenant.today)
            .where(LOAN_ACCOUNT.ID.eq(loan.id))
            .execute()
        assertEquals(emptySet(), blockers(at, loan.memberId))

        val applicant = reviews.offices.lending.member(at.tenant)
        reviews.handedIn(at, member = applicant)
        assertEquals(setOf("loan_application_open"), blockers(at, applicant))
    }

    @Test
    fun `whoever is late on a loan of their own guarantees nobody else's`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        assertEquals(false, LATE in reasons(at, loan.memberId))

        // The daily run has not come yet.
        val due = at.tenant.today.plusMonths(1)
        fixture.moveTo(at, due)
        assertEquals(false, LATE in reasons(at, loan.memberId))
        fixture.moveTo(at, due.plusDays(1))
        assertEquals(true, LATE in reasons(at, loan.memberId))
    }

    @Test
    fun `interest that is behind is told at the day's end and holds nothing`() {
        val at = fixture.office()
        fixture.paidOut(at)
        val today = at.tenant.today
        assertEquals(0, open(at, today))
        assertEquals(1, open(at, today.plusDays(1)))

        fixture.moveTo(at, today.plusDays(1))
        interest.dayLeft(at.tenant.id, today)

        assertEquals(0, open(at, today.plusDays(1)))
    }

    private fun open(
        at: Office,
        day: LocalDate,
    ): Long {
        val check = dayEnd.of(at.tenant.id, day).single()
        assertEquals("loan_interest_posted" to false, check.code to check.blocking)
        return check.open
    }

    private fun reasons(
        at: Office,
        member: UUID,
    ): Set<String> = checkNotNull(guarantors.check(at.tenant.id, member)).reasons

    private fun blockers(
        at: Office,
        member: UUID,
    ): Set<String> =
        clearance.blockers(
            MemberExitFacts(
                organisationId = at.tenant.id,
                memberId = member,
                exitId = uuidV7(),
                homeBranchId = at.tenant.branch,
                kind = MemberExitKind.VOLUNTARY,
                effectiveOn = at.tenant.today,
                noticeGivenOn = at.tenant.today,
            ),
        )

    private companion object {
        const val LATE = LoanGuarantorCheck.LOAN_IN_ARREARS
    }
}
