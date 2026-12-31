package com.finaxis.platform.lending.application.message

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.messaging.MessageWordsQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanRefusalCode
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a member is told of their loans, and how often (#617, ADR 0069 N4). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Each one is a bean of the test's own context.
class LoanMessagesIntegrationTests(
    private val dsl: DSLContext,
    private val daily: LoanReminderDaily,
    private val refusals: LoanRefusalWords,
    private val dueDates: LoanDueDateWords,
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
    private val fixture = LoanPayoutFixture(context, dsl, database, api)
    private val reviews = fixture.reviews
    private val accounts = fixture.accounts

    @Test
    fun `a member hears of the application, the offer and the money, each once`() {
        val at = fixture.office()
        val loan = fixture.accepted(at)
        fixture.payOut(at, loan.id, fixture.payer(at)).expect(201)

        assertEquals(
            setOf(
                "member.loan.received",
                "member.loan.offered",
                "member.loan.paid_out",
            ),
            told(loan.member).map { it.substringBefore(':') }.toSet(),
        )
        told(loan.member).forEach {
            // The key becomes part of a job's log: ids and codes only.
            assertEquals(3, it.split(':').size)
            assertEquals(loan.id, UUID.fromString(it.split(':')[1]))
        }
    }

    @Test
    fun `a refusal is told in the words of the list and never in the approver's own`() {
        val at = fixture.office()
        val member = reviews.offices.lending.member(at.tenant)
        val id = reviews.handedIn(at, member = member)
        reviews.appraise(at, id)
        val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
        val refusal = mapOf("reason" to "Typed by hand", "refusal_code" to "INCOME_TOO_LOW")
        reviews.decide(at, id, board, "REJECT", refusal).expect(200)

        assertEquals(
            setOf("member.loan.received", "member.loan.refused"),
            told(member).map { it.substringBefore(':') }.toSet(),
        )
        assertEquals(
            mapOf("reason" to "your income does not cover the instalments"),
            refusals.of(about(at, member, id, "en")),
        )
        assertEquals(
            mapOf("reason" to "kipato chako hakitoshi kulipa marejesho"),
            refusals.of(about(at, member, id, "sw")),
        )
        assertNull(refusals.of(about(fixture.office(), member, id, "en")))
    }

    @Test
    fun `every reason has words in both languages`() {
        LoanRefusalCode.entries.forEach { code ->
            assertEquals(
                2,
                listOf("en", "sw").map { LoanRefusalWords.inWords(code, it) }.toSet().size,
            )
        }
    }

    @Test
    fun `an instalment is announced once, three days before, unless it is paid`() {
        val at = accounts.office()
        val loan = accounts.paidOut(at)
        val paid = accounts.paidOut(at)
        dsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.SCHEDULED_PAID, BigDecimal("1120"))
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(paid.id))
            .execute()
        val dueOn = at.tenant.today.plusMonths(1)

        accounts.moveTo(at, dueOn.minusDays(4))
        daily.run()
        assertEquals(emptyList(), told(loan.memberId))

        listOf(3L, 2L, 0L).forEach { daysBefore ->
            accounts.moveTo(at, dueOn.minusDays(daysBefore))
            daily.run()
        }

        assertEquals(listOf("loan-due:${loan.id}:$dueOn"), told(loan.memberId))
        assertEquals(emptyList(), told(paid.memberId))
        assertEquals(
            mapOf("due_date" to "%td-%<tm-%<tY".format(Locale.ROOT, dueOn)),
            dueDates.of(reminder(at, loan, dueOn)),
        )
        assertNull(dueDates.of(reminder(at, paid, dueOn)), "paid since it was asked for")
        accounts.moveTo(at, dueOn.plusDays(1))
        assertNull(dueDates.of(reminder(at, loan, dueOn)), "its day is over")
        accounts.moveTo(at, dueOn)
        dsl
            .update(LOAN_ACCOUNT)
            .set(LOAN_ACCOUNT.STATUS, "CLOSED")
            .set(LOAN_ACCOUNT.CLOSED_ON, dueOn)
            .where(LOAN_ACCOUNT.ID.eq(loan.id))
            .execute()
        assertNull(dueDates.of(reminder(at, loan, dueOn)))
    }

    @Test
    fun `whoever is late hears of it at once and then once a month`() {
        val at = accounts.office()
        val loan = accounts.paidOut(at)
        val late = at.tenant.today.plusMonths(1)
        dsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.DAYS_PAST_DUE, 1)
            .set(LOAN_BALANCE.PAST_DUE_SINCE, late)
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
            .execute()
        val days = listOf(late.plusDays(1), late.plusDays(2), late.plusDays(1).plusMonths(1))

        days.forEach {
            accounts.moveTo(at, it)
            repeat(2) { daily.run() }
        }

        assertEquals(
            days.map { "loan-arrears:${loan.id}:${YearMonth.from(it)}" }.toSet(),
            told(loan.memberId).filter { it.startsWith("loan-arrears") }.toSet(),
        )
    }

    private fun about(
        at: Office,
        member: UUID,
        subject: UUID,
        language: String,
    ) = MessageWordsQuery(at.tenant.id, member, subject, "key", language)

    private fun reminder(
        at: Office,
        loan: LoanAccount,
        day: LocalDate,
    ) = about(at, loan.memberId, loan.id, "en").copy(dedupeKey = LoanMessages.dueKey(loan.id, day))

    /** The keys of what [member] was to be told, each once whatever the channels. */
    private fun told(member: UUID): List<String> =
        dsl
            .select(NOTIFICATION_DISPATCH.DEDUPE_KEY)
            .from(NOTIFICATION_DISPATCH)
            .where(NOTIFICATION_DISPATCH.RECIPIENT_ID.eq(member))
            .fetch(NOTIFICATION_DISPATCH.DEDUPE_KEY)
            .map { checkNotNull(it).substringBeforeLast(':') }
            .distinct()

    private companion object {
        val AUTHORITIES =
            setOf(
                LendingPermissions.APPLICATION_CAPTURE,
                LendingPermissions.LOAN_APPRAISE,
                LendingPermissions.LOAN_BOARD_APPROVE,
                LendingPermissions.LOAN_DISBURSE,
            )
    }
}
