package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.jooq.tables.records.DepositChargeRunRecord
import com.finaxis.platform.jooq.tables.records.StandingInstructionRecord
import com.finaxis.platform.jooq.tables.records.StandingInstructionRunRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CHARGE_RUN
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION_RUN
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the database itself keeps true of standing instructions, their due dates and the charges of
 * a month (`V134`), and what the application's role may not rewrite.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class StandingInstructionSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `an instruction says where its money goes, and only that`() {
        val give = giving()
        listOf<StandingInstructionRecord.() -> Unit>(
            { targetAccountId = null },
            { targetAccountId = fromAccountId },
            { targetType = "PAYOUT" },
        ).forEach { assertRefused("chk_standing_instruction_target") { give(it) } }
        assertRefused("chk_standing_instruction_target_obligation") {
            give { targetObligation = "LOAN" }
        }
        assertRefused("chk_standing_instruction_target_obligation") {
            give {
                targetType = "OBLIGATION"
                targetAccountId = null
                targetObligation = "DEPOSIT"
            }
        }
        assertRefused("chk_standing_instruction_signed_by") {
            give { signedBy = arrayOf(uuidV7()) }
        }
        assertRefused("chk_standing_instruction_amount") { give { amount = BigDecimal.ZERO } }
        assertRefused("chk_standing_instruction_family") { give { depositFamily = "BOSA" } }
        give {
            targetType = "OBLIGATION"
            targetAccountId = null
        }
    }

    @Test
    fun `an instruction is due while it is active, after the day it was given`() {
        val give = giving()
        assertRefused("chk_standing_instruction_dates") { give { givenOn = startsOn } }
        assertRefused("chk_standing_instruction_dates") {
            give { endsOn = startsOn!!.minusDays(1) }
        }
        assertRefused("chk_standing_instruction_status") { give { nextRunOn = null } }
        assertRefused("chk_standing_instruction_status") { give { status = "PAUSED" } }
        assertRefused("chk_standing_instruction_retries") { give { retries = 6 } }
        val given = give {}
        listOf(
            "UPDATE standing_instruction SET amount = 9 WHERE id = '${given.id}'",
            "UPDATE standing_instruction SET target_account_id = NULL WHERE id = '${given.id}'",
            "DELETE FROM standing_instruction WHERE id = '${given.id}'",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    @Test
    fun `a due date has one row, whose movement or refusal suits what became of it`() {
        val given = giving()({})
        assertRefused("chk_standing_instruction_run_status") { ran(given) { status = "DONE" } }
        assertRefused("chk_standing_instruction_run_status") { ran(given) { status = "FAILED" } }
        assertRefused("chk_standing_instruction_run_status") {
            ran(given) { failureCode = "deposits.balance_insufficient" }
        }
        assertRefused("chk_standing_instruction_run_failure_code") {
            ran(given) {
                status = "FAILED"
                failureCode = "What a person typed"
            }
        }
        assertRefused("chk_standing_instruction_run_attempts") { ran(given) { attempts = 0 } }
        val run = ran(given) {}
        assertRefused("uq_standing_instruction_run_due") { ran(given) {} }
        listOf(
            "UPDATE standing_instruction_run SET due_on = due_on - 1 WHERE id = '${run.id}'",
            "DELETE FROM standing_instruction_run WHERE id = '${run.id}'",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    @Test
    fun `a month is charged once for a product and branch, and how far that is stays`() {
        val society = fixture.society()
        val run = charged(society) {}
        assertRefused("uq_deposit_charge_run") { charged(society) {} }
        assertRefused("chk_deposit_charge_run_month") {
            charged(society) { chargeMonth = chargeMonth!!.withDayOfMonth(2) }
        }
        assertRefused("chk_deposit_charge_run_kind") { charged(society) { kind = "YEARLY" } }
        assertRefused("chk_deposit_charge_run_status") {
            charged(society) {
                kind = "BELOW_MINIMUM"
                status = "PAID"
            }
        }
        listOf(
            "UPDATE deposit_charge_run SET charge_month = NULL WHERE id = '${run.id}'",
            "DELETE FROM deposit_charge_run WHERE id = '${run.id}'",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    /** Writes that the monthly charge of this month is under way, changed as asked. */
    private fun charged(
        society: Society,
        change: DepositChargeRunRecord.() -> Unit,
    ): DepositChargeRunRecord =
        dsl.newRecord(DEPOSIT_CHARGE_RUN).apply {
            organisationId = society.id
            depositProductId = society.savings
            branchId = society.branch
            kind = "MONTHLY"
            chargeMonth = society.today.withDayOfMonth(1)
            status = "RUNNING"
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    /** Writes an instruction between two accounts of one member, changed as asked. */
    private fun giving(): Giving {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val from = fixture.openSavings(society, member)
        val to = fixture.openSavings(society, member)
        return Giving { change ->
            dsl.newRecord(STANDING_INSTRUCTION).apply {
                organisationId = society.id
                fromAccountId = from
                depositFamily = "FOSA"
                kind = "FIXED_AMOUNT"
                amount = BigDecimal.TEN
                targetType = "DEPOSIT_ACCOUNT"
                targetAccountId = to
                frequency = "MONTHLY"
                givenOn = society.today
                startsOn = society.today.plusDays(1)
                nextRunOn = society.today.plusDays(1)
                retries = 0
                status = "ACTIVE"
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }
        }
    }

    /** Writes that nothing was due when [given] was, changed as asked. */
    private fun ran(
        given: StandingInstructionRecord,
        change: StandingInstructionRunRecord.() -> Unit,
    ): StandingInstructionRunRecord =
        dsl.newRecord(STANDING_INSTRUCTION_RUN).apply {
            organisationId = given.organisationId
            standingInstructionId = given.id
            dueOn = given.nextRunOn
            status = "NOTHING_DUE"
            attempts = 1
            attemptedOn = given.nextRunOn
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
        val cause =
            generateSequence<Throwable>(refusal) { it.cause }
                .filterIsInstance<PSQLException>()
                .first()
        assertEquals(constraint, cause.serverErrorMessage?.constraint)
    }

    /** Writes an instruction, changed as asked. */
    private fun interface Giving {
        operator fun invoke(change: StandingInstructionRecord.() -> Unit): StandingInstructionRecord
    }
}
