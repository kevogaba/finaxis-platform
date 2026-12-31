package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanApplicationRecord
import com.finaxis.platform.jooq.tables.records.LoanRestructureRecord
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_RESTRUCTURE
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
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What `V146` adds (#615; ERD "Changes"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanRestructureSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)
    private val at = fixture.office()
    private val loan = fixture.open(at)
    private var number = 0L

    @Test
    fun `a new schedule names its loan, its application and a later version`() {
        val refusals =
            listOf<Pair<String, LoanRestructureRecord.() -> Unit>>(
                "chk_loan_restructure_kind" to { kind = "TOP_UP" },
                "chk_loan_restructure_versions" to { toScheduleVersion = 1 },
                "chk_loan_restructure_versions" to { fromScheduleVersion = 0 },
                "chk_loan_restructure_days_past_due" to { daysPastDueBefore = -1 },
                "chk_loan_restructure_capitalised" to { capitalisedMovementId = uuidV7() },
                "chk_loan_restructure_row_version" to { rowVersion = -1 },
                "fk_loan_restructure_account" to { loanAccountId = uuidV7() },
                "fk_loan_restructure_application" to { loanApplicationId = uuidV7() },
                "fk_loan_restructure_movement" to {
                    kind = "RESTRUCTURE"
                    capitalisedMovementId = uuidV7()
                },
            )
        refusals.forEach { (name, change) -> assertRefused(name) { restructure(change) } }

        val first = restructure()
        assertRefused("uq_loan_restructure_application") {
            restructure {
                loanApplicationId = first.loanApplicationId
                toScheduleVersion = 3
            }
        }
        assertRefused("uq_loan_restructure_version") { restructure() }
    }

    @Test
    fun `an application that changes a loan names it, and one loan has one that is open`() {
        assertRefused("chk_loan_application_kind") {
            application {
                kind = "EXTENSION"
                changesLoanId = loan.id
            }
        }
        assertRefused("chk_loan_application_changes_loan") { application { kind = "TOP_UP" } }
        assertRefused("chk_loan_application_changes_loan") {
            application { changesLoanId = loan.id }
        }
        val topUp: LoanApplicationRecord.() -> Unit = {
            kind = "TOP_UP"
            changesLoanId = loan.id
        }
        application(topUp)
        assertRefused("uq_loan_application_open_change") { application(topUp) }
    }

    @Test
    fun `the application role adds what was done to a loan and never rewrites it`() {
        val mine = LOAN_RESTRUCTURE.ID.eq(restructure().id)
        assertPrivilegeRefused("the kind") {
            dsl
                .update(LOAN_RESTRUCTURE)
                .set(LOAN_RESTRUCTURE.KIND, "RESTRUCTURE")
                .where(mine)
                .execute()
        }
        assertPrivilegeRefused("a new schedule") {
            dsl.deleteFrom(LOAN_RESTRUCTURE).where(mine).execute()
        }
    }

    /** The record of a second schedule of the loan, but for [change]. */
    private fun restructure(change: LoanRestructureRecord.() -> Unit = {}) =
        dsl.newRecord(LOAN_RESTRUCTURE).apply {
            organisationId = at.tenant.id
            loanAccountId = loan.id
            loanApplicationId = application()
            kind = "RESCHEDULE"
            fromScheduleVersion = 1
            toScheduleVersion = 2
            daysPastDueBefore = 0
            appliedOn = at.tenant.today
            appliedBy = at.captor
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun application(change: LoanApplicationRecord.() -> Unit = {}): UUID =
        dsl
            .newRecord(LOAN_APPLICATION)
            .apply {
                organisationId = at.tenant.id
                applicationNumber = ++number
                origin = "STAFF"
                kind = "NEW"
                memberId = loan.memberId
                branchId = at.tenant.branch
                capturedBy = at.captor
                loanProductVersionId = at.version
                requestedAmount = BigDecimal("5000")
                instalments = 12
                status = "DRAFT"
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }.id!!

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }.last { it is PSQLException }
        assertEquals(constraint, (cause as PSQLException).serverErrorMessage?.constraint)
    }
}
