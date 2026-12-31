package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanMovementRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.application.accounts.LoanAccount
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.UpdatableRecord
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
 * What `V141` adds (#609; ERD "The loan"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanAccountSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    /** A society with a loan that was paid out. */
    private inner class Setting {
        val at = fixture.office()
        val loan: LoanAccount = fixture.paidOut(at)
        val payout: LoanMovementRecord =
            dsl.fetchSingle(LOAN_MOVEMENT, LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
    }

    @Test
    fun `a movement has the signs of its type`() {
        val setting = Setting()
        val refusals =
            listOf<LoanMovementRecord.() -> Unit>(
                { principal = BigDecimal("-1") },
                { fees = BigDecimal.ONE },
                { repayment(BigDecimal.ONE) },
                {
                    movementType = "FEE"
                    principal = BigDecimal.ZERO
                    penalty = BigDecimal.ONE
                },
                {
                    movementType = "ARREARS_CAPITALISED"
                    interest = BigDecimal("-2")
                },
            )
        refusals.forEach { change ->
            assertRefused("chk_loan_movement_signs") { movement(setting, change) }
        }
        movement(setting) { repayment(BigDecimal("-1")) }
    }

    @Test
    fun `only a repayment that leaves something owed makes a later schedule`() {
        val setting = Setting()
        listOf<LoanMovementRecord.() -> Unit>(
            { madeScheduleVersion = 2 },
            {
                repayment(BigDecimal("-1"))
                madeScheduleVersion = 1
            },
            {
                repayment(BigDecimal("-1"))
                clearsLoan = true
                madeScheduleVersion = 2
            },
        ).forEach { change ->
            assertRefused("chk_loan_movement_made_schedule") { movement(setting, change) }
        }
        movement(setting) {
            repayment(BigDecimal("-1"))
            madeScheduleVersion = 2
        }
    }

    @Test
    fun `a movement says where it comes from and what it undid`() {
        val setting = Setting()
        val refusals =
            mapOf<String, LoanMovementRecord.() -> Unit>(
                "chk_loan_movement_type" to { movementType = "GIFT" },
                "chk_loan_movement_not_empty" to {
                    movementType = "OPENING"
                    principal = BigDecimal.ZERO
                },
                "chk_loan_movement_paid_from" to { paidFrom = "RECEIPT" },
                "chk_loan_movement_clears" to { clearsLoan = true },
                "chk_loan_movement_reversal" to { movementType = "REVERSAL" },
                "chk_loan_movement_source" to { sourceReference = "" },
                "uq_loan_movement_source" to { sourceReference = setting.payout.sourceReference },
                "fk_loan_movement_journal_entry" to { journalEntryId = uuidV7() },
            )
        refusals.forEach { (name, change) ->
            assertRefused(name) { movement(setting, change) }
        }
        val other = fixture.paidOut(setting.at)
        assertRefused("fk_loan_movement_reverses") {
            movement(setting) {
                loanAccountId = other.id
                undoing(setting.payout.id)
            }
        }
        movement(setting) { undoing(setting.payout.id) }
        assertRefused("uq_loan_movement_reverses") {
            movement(setting) { undoing(setting.payout.id) }
        }
    }

    @Test
    fun `a loan and its schedule hold together`() {
        val setting = Setting()
        val loan = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(setting.loan.id))
        val foreign = fixture.office()
        val refusals =
            listOf(
                Triple("uq_loan_account_number", LOAN_ACCOUNT.APPROVED_PRINCIPAL, BigDecimal.TEN),
                Triple("chk_loan_account_status", LOAN_ACCOUNT.STATUS, "LOST"),
                Triple("chk_loan_account_dates", LOAN_ACCOUNT.STATUS, "CLOSED"),
                Triple(
                    "chk_loan_account_principal",
                    LOAN_ACCOUNT.APPROVED_PRINCIPAL,
                    BigDecimal.ZERO,
                ),
                Triple("fk_loan_account_branch", LOAN_ACCOUNT.BRANCH_ID, foreign.tenant.branch),
                Triple(
                    "fk_loan_account_version",
                    LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID,
                    foreign.version,
                ),
                Triple("fk_loan_account_replaces", LOAN_ACCOUNT.REPLACES_LOAN_ID, uuidV7()),
            )
        refusals.forEach { (name, field, value) ->
            assertRefused(name) {
                copy(loan, field, value) {
                    if (!name.startsWith("uq")) loanNumber = "L-$name"
                    if (status == "LOST") closedOn = disbursedOn
                }
            }
        }

        val line =
            dsl
                .selectFrom(LOAN_SCHEDULE_LINE)
                .where(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(setting.loan.id))
                .limit(1)
                .fetchSingle()
        assertRefused("uq_loan_schedule_line_instalment") {
            copy(line, LOAN_SCHEDULE_LINE.FEES_DUE, BigDecimal.ONE)
        }
        assertRefused("chk_loan_schedule_line_order") {
            copy(line, LOAN_SCHEDULE_LINE.PERIOD_FROM, line.dueOn)
        }
        assertRefused("chk_loan_schedule_line_amounts") {
            copy(line, LOAN_SCHEDULE_LINE.PRINCIPAL_DUE, BigDecimal("-1"))
        }
        // The grace of a loan without interest: nothing is due and nothing is earned.
        copy(line, LOAN_SCHEDULE_LINE.PRINCIPAL_DUE, BigDecimal.ZERO) {
            instalmentNumber = 200
            interestDue = BigDecimal.ZERO
            feesDue = BigDecimal.ZERO
            interestEarned = BigDecimal.ZERO
        }
    }

    @Test
    fun `nothing owed is below zero, and lateness is told whole`() {
        val setting = Setting()
        val refusals =
            listOf<Triple<String, Field<*>, Any>>(
                Triple("parts", LOAN_BALANCE.PENALTY_DUE, BigDecimal("-0.01")),
                Triple("due", LOAN_BALANCE.INTEREST_DUE, BigDecimal("-1")),
                Triple("scheduled", LOAN_BALANCE.SCHEDULED_PRINCIPAL_PAID, BigDecimal.ONE),
                Triple("past_due", LOAN_BALANCE.DAYS_PAST_DUE, 1),
                Triple("delinquent", LOAN_BALANCE.DELINQUENT_SINCE, setting.at.tenant.today),
            )
        refusals.forEach { (name, field, value) ->
            assertRefused("chk_loan_balance_$name") {
                dsl
                    .update(LOAN_BALANCE)
                    .set(mapOf(field to value))
                    .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(setting.loan.id))
                    .execute()
            }
        }
    }

    @Test
    fun `the application role rewrites progress only, and deletes nothing`() {
        val setting = Setting()
        val mine = LOAN_ACCOUNT.ID.eq(setting.loan.id)
        val fixed: Map<Field<*>, Any> =
            mapOf(
                LOAN_ACCOUNT.LOAN_NUMBER to "L-1",
                LOAN_ACCOUNT.MEMBER_ID to setting.loan.memberId,
                LOAN_ACCOUNT.BRANCH_ID to setting.loan.branchId,
                LOAN_ACCOUNT.ANNUAL_RATE to BigDecimal.ONE,
                LOAN_ACCOUNT.APPROVED_PRINCIPAL to BigDecimal.ONE,
            )
        fixed.forEach { (field, value) ->
            assertPrivilegeRefused(field.name) {
                dsl
                    .update(LOAN_ACCOUNT)
                    .set(mapOf(field to value))
                    .where(mine)
                    .execute()
            }
        }
        assertPrivilegeRefused("a movement") {
            dsl.update(LOAN_MOVEMENT).set(LOAN_MOVEMENT.FEES, BigDecimal.ONE).execute()
        }
        assertPrivilegeRefused("an instalment") {
            dsl
                .update(
                    LOAN_SCHEDULE_LINE,
                ).set(LOAN_SCHEDULE_LINE.FEES_DUE, BigDecimal.ONE)
                .execute()
        }
        listOf(LOAN_ACCOUNT, LOAN_SCHEDULE_LINE, LOAN_MOVEMENT, LOAN_BALANCE).forEach { table ->
            assertPrivilegeRefused(table.name) { dsl.deleteFrom(table).execute() }
        }
    }

    private fun LoanMovementRecord.repayment(amount: BigDecimal) {
        movementType = "REPAYMENT"
        paidFrom = "RECEIPT"
        principal = amount
    }

    private fun LoanMovementRecord.undoing(movement: UUID?) {
        movementType = "REVERSAL"
        reversesMovementId = movement
    }

    /** Another payout like the one of [setting], but for [change]. */
    private fun movement(
        setting: Setting,
        change: LoanMovementRecord.() -> Unit,
    ) {
        dsl.newRecord(LOAN_MOVEMENT).apply {
            organisationId = setting.at.tenant.id
            loanAccountId = setting.loan.id
            movementType = "DISBURSEMENT"
            principal = BigDecimal.ONE
            interest = BigDecimal.ZERO
            fees = BigDecimal.ZERO
            penalty = BigDecimal.ZERO
            valueDate = setting.at.tenant.today
            sourceReference = "schema-${uuidV7()}"
            clearsLoan = false
            scheduleVersion = 1
            journalEntryId = setting.payout.journalEntryId
            createdAt = OffsetDateTime.now()
            change()
            insert()
        }
    }

    /** Inserts [row] again as a new one, with [value] in [field] and what [change] says. */
    private fun <R : UpdatableRecord<R>> copy(
        row: R,
        field: Field<*>,
        value: Any?,
        change: R.() -> Unit = {},
    ) {
        val copied = row.copy()
        copied.fromMap(mapOf("id" to uuidV7(), "guid" to uuidV7(), field.name to value))
        copied.change()
        dsl.executeInsert(copied)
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
