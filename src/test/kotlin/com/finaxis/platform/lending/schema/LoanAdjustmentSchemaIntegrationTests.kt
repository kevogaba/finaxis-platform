package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanAdjustmentRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.lending.LoanAccountFixture
import org.jooq.DSLContext
import org.jooq.Field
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
 * What `V145` adds (#614; ERD "Waivers"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanAdjustmentSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)
    private val at = fixture.office()
    private val loan = fixture.open(at)

    @Test
    fun `a waiver names its loan, its amount and a whole decision`() {
        val other = uuidV7()
        val refusals =
            listOf<Pair<String, LoanAdjustmentRecord.() -> Unit>>(
                "chk_loan_adjustment_kind" to { kind = "PRINCIPAL_WAIVER" },
                "chk_loan_adjustment_amount" to { amount = BigDecimal.ZERO },
                "chk_loan_adjustment_request_reason" to { requestReason = " " },
                "chk_loan_adjustment_decision" to { decidedBy = other },
                "chk_loan_adjustment_decision" to { status = "WITHDRAWN" },
                "chk_loan_adjustment_status" to { ended("LOST", other) },
                "chk_loan_adjustment_approved" to { ended("APPROVED", other) },
                "chk_loan_adjustment_decision_reason" to { ended("REJECTED", other) },
                "chk_loan_adjustment_second_actor" to {
                    ended("REJECTED", at.captor)
                    decisionReason = "No"
                },
                "chk_loan_adjustment_self_approved" to { selfApproved = true },
                "chk_loan_adjustment_withdrawn" to { ended("WITHDRAWN", other) },
                "chk_loan_adjustment_row_version" to { rowVersion = -1 },
                "fk_loan_adjustment_account" to { loanAccountId = uuidV7() },
            )
        refusals.forEach { (name, change) -> assertRefused(name) { waiver(change) } }

        waiver { ended("WITHDRAWN", at.captor) }
        waiver()
        assertRefused("uq_loan_adjustment_pending") { waiver() }
        waiver { kind = "FEE_WAIVER" }
    }

    @Test
    fun `the application role decides on a waiver, and changes nothing else`() {
        val mine = LOAN_ADJUSTMENT.ID.eq(waiver().id)
        val fixed: Map<Field<*>, Any> =
            mapOf(
                LOAN_ADJUSTMENT.AMOUNT to BigDecimal.ONE,
                LOAN_ADJUSTMENT.KIND to "FEE_WAIVER",
                LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID to uuidV7(),
                LOAN_ADJUSTMENT.PROPOSED_BY to uuidV7(),
            )
        fixed.forEach { (field, value) ->
            assertPrivilegeRefused(field.name) {
                dsl
                    .update(LOAN_ADJUSTMENT)
                    .set(mapOf(field to value))
                    .where(mine)
                    .execute()
            }
        }
        assertPrivilegeRefused("a waiver") {
            dsl.deleteFrom(LOAN_ADJUSTMENT).where(mine).execute()
        }
    }

    /** Has [by] end this waiver as [outcome]. */
    private fun LoanAdjustmentRecord.ended(
        outcome: String,
        by: UUID,
    ) {
        status = outcome
        decidedBy = by
        decidedAt = OffsetDateTime.now()
    }

    /** A request to waive a penalty of 10, but for [change]. */
    private fun waiver(change: LoanAdjustmentRecord.() -> Unit = {}) =
        dsl.newRecord(LOAN_ADJUSTMENT).apply {
            organisationId = at.tenant.id
            loanAccountId = loan.id
            kind = "PENALTY_WAIVER"
            amount = BigDecimal("10")
            requestReason = "The bank was closed"
            status = "PENDING"
            proposedBy = at.captor
            proposedAt = OffsetDateTime.now()
            selfApproved = false
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }.last { it is PSQLException }
        assertEquals(constraint, (cause as PSQLException).serverErrorMessage?.constraint)
    }
}
