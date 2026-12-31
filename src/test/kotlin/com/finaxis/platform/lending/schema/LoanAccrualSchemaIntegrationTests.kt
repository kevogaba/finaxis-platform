package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.jooq.tables.records.LoanAccrualRunRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LoanAccountFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What `V144` adds (#612; ERD "Daily interest"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanAccrualSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    /** A society with a loan that was paid out. */
    private inner class Setting {
        val at = fixture.office()
        val loan: UUID = fixture.paidOut(at).id
        val journal: UUID =
            dsl.fetchSingle(LOAN_MOVEMENT, LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan)).journalEntryId!!

        /** A finished run of [day] that posted nothing. */
        fun run(
            day: LocalDate,
            change: LoanAccrualRunRecord.() -> Unit = {},
        ): UUID =
            dsl
                .newRecord(LOAN_ACCRUAL_RUN)
                .apply {
                    organisationId = at.tenant.id
                    accruedOn = day
                    loanProductVersionId = at.version
                    branchId = at.tenant.branch
                    status = "POSTED"
                    totalAccrued = BigDecimal.ZERO
                    carriedIn = BigDecimal.ZERO
                    carriedOut = BigDecimal.ZERO
                    createdAt = OffsetDateTime.now()
                    updatedAt = OffsetDateTime.now()
                    change()
                    insert()
                }.id!!
    }

    @Test
    fun `a version has one run a day in a branch, and one at a time is worked out`() {
        val (setting, other) = Setting() to Setting()
        setting.run(DAY)

        assertRefused("uq_loan_accrual_run") { setting.run(DAY) }
        setting.run(DAY.plusDays(1)) { running() }
        assertRefused("uq_loan_accrual_run_running") {
            setting.run(DAY.plusDays(2)) { running() }
        }
        val foreign =
            mapOf<String, LoanAccrualRunRecord.() -> Unit>(
                "fk_loan_accrual_run_version" to { loanProductVersionId = other.at.version },
                "fk_loan_accrual_run_branch" to { branchId = other.at.tenant.branch },
                "fk_loan_accrual_run_last_loan" to { lastLoanId = other.loan },
                "fk_loan_accrual_run_journal_entry" to { posted("1.5", other.journal) },
            )
        foreign.forEach { (name, change) ->
            assertRefused(name) { setting.run(DAY.plusDays(2), change) }
        }
    }

    @Test
    fun `a finished day has a journal exactly when it posted, and carries less than one on`() {
        val setting = Setting()
        val refusals =
            listOf<Pair<String, LoanAccrualRunRecord.() -> Unit>>(
                "chk_loan_accrual_run_status" to { status = "DONE" },
                "chk_loan_accrual_run_finished" to { carriedOut = null },
                "chk_loan_accrual_run_finished" to { status = "RUNNING" },
                "chk_loan_accrual_run_journal" to { posted("1.5", null) },
                "chk_loan_accrual_run_journal" to { journalEntryId = setting.journal },
                "chk_loan_accrual_run_journal" to { totalAccrued = BigDecimal("-1") },
                "chk_loan_accrual_run_carried" to {
                    carriedIn = BigDecimal.ONE
                    carriedOut = BigDecimal.ONE
                },
                "chk_loan_accrual_run_loans" to { loans = -1 },
            )
        refusals.forEach { (name, change) ->
            assertRefused(name) { setting.run(DAY, change) }
        }

        setting.run(DAY) { posted("1.5", setting.journal) }
        // What an undone payout had earned may outweigh a day, which then posts nothing.
        setting.run(DAY.plusDays(1)) {
            totalAccrued = BigDecimal("-3")
            carriedOut = BigDecimal("-3")
        }
    }

    @Test
    fun `the application role never rewrites whose day a run is, nor deletes one`() {
        val row = LOAN_ACCRUAL_RUN.ID.eq(Setting().run(DAY))
        val update = { dsl.update(LOAN_ACCRUAL_RUN) }

        assertPrivilegeRefused("an update of the day") {
            update().set(LOAN_ACCRUAL_RUN.ACCRUED_ON, DAY.plusDays(1)).where(row).execute()
        }
        assertPrivilegeRefused("an update of what the day began with") {
            update().set(LOAN_ACCRUAL_RUN.CARRIED_IN, BigDecimal.ZERO).where(row).execute()
        }
        assertPrivilegeRefused("a delete") {
            dsl.deleteFrom(LOAN_ACCRUAL_RUN).where(row).execute()
        }
        assertEquals(1, update().set(LOAN_ACCRUAL_RUN.LOANS, 1).where(row).execute())
    }

    private fun LoanAccrualRunRecord.running() {
        status = "RUNNING"
        carriedOut = null
    }

    /** The day came to [total], of which one unit was posted by [journal]. */
    private fun LoanAccrualRunRecord.posted(
        total: String,
        journal: UUID?,
    ) {
        totalAccrued = BigDecimal(total)
        carriedOut = totalAccrued!! - BigDecimal.ONE
        journalEntryId = journal
    }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException>(constraint) { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }
        val refused = cause.filterIsInstance<PSQLException>().first()
        assertEquals(constraint, refused.serverErrorMessage?.constraint)
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2093, 6, 1)
    }
}
