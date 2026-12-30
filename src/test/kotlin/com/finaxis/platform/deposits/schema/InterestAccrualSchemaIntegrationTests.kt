package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.jooq.tables.records.DepositMovementRecord
import com.finaxis.platform.jooq.tables.records.InterestAccrualRunRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * What `V130` adds (#592; ERD "Savings interest"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterestAccrualSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a product has one run a day in a branch, and one at a time is worked out`() {
        val (books, other) = Books("INTEREST-RUN") to Books("INTEREST-OTHER")
        books.run(DAY)

        assertRefused("uq_interest_accrual_run") { books.run(DAY) }
        books.run(DAY.plusDays(1)) { running() }
        assertRefused("uq_interest_accrual_run_running") {
            books.run(DAY.plusDays(2)) { running() }
        }
        assertRefused("fk_interest_accrual_run_product") {
            books.run(DAY.plusDays(2)) { depositProductId = other.savings }
        }
        assertRefused("fk_interest_accrual_run_branch") {
            books.run(DAY.plusDays(2)) { branchId = other.tenant.branchId }
        }
        assertRefused("fk_interest_accrual_run_journal_entry") {
            books.run(DAY.plusDays(2)) { posted("1.5", other.journal) }
        }
        assertRefused("fk_interest_accrual_run_last_account") {
            books.run(DAY.plusDays(2)) { lastAccountId = other.account }
        }
    }

    @Test
    fun `a finished day has a journal exactly when it posted`() {
        val books = Books("INTEREST-RUN")
        assertRefused("chk_interest_accrual_run_status") { books.run(DAY) { status = "DONE" } }
        assertRefused("chk_interest_accrual_run_finished") {
            books.run(DAY) { carriedOut = null }
        }
        assertRefused("chk_interest_accrual_run_finished") {
            books.run(DAY) { status = "RUNNING" }
        }
        assertRefused("chk_interest_accrual_run_journal") {
            books.run(DAY) { posted("1.5", null) }
        }
        assertRefused("chk_interest_accrual_run_journal") {
            books.run(DAY) { journalEntryId = books.journal }
        }
        assertRefused("chk_interest_accrual_run_journal") {
            books.run(DAY) { totalAccrued = BigDecimal("-1") }
        }
    }

    @Test
    fun `a day carries on what an earlier one could not post`() {
        val books = Books("INTEREST-RUN")
        assertRefused("chk_interest_accrual_run_carried") {
            books.run(DAY) { carriedIn = BigDecimal.ONE }
        }
        assertRefused("chk_interest_accrual_run_not_taken_back") {
            books.run(DAY) { notTakenBack = BigDecimal("-0.01") }
        }

        books.run(DAY) { posted("1.5", books.journal) }
        // What undone deposits had earned may outweigh a day, which then posts nothing.
        books.run(DAY.plusDays(1)) {
            totalAccrued = BigDecimal("-3")
            carriedOut = BigDecimal("-3")
        }
    }

    @Test
    fun `only interest, an opening and its undoing move what an account is owed`() {
        val books = Books("INTEREST-RUN")
        val rule = "chk_deposit_movement_accrued_interest_change"
        listOf(null, "-9.99", "10").forEach {
            assertRefused(rule) { books.movement("INTEREST", "10", it) }
        }
        assertRefused(rule) { books.movement("OPENING", "10", "-1") }
        assertRefused(rule) { books.movement("CREDIT", "10", "1") }
        assertRefused(rule) { books.movement("WITHDRAWAL", "-10", "-1") }

        books.movement("INTEREST", "10", "-11.76")
        books.movement("CREDIT", "10", null)
        val opening = books.movement("OPENING", "10", "2.5")
        assertRefused(rule) {
            books.movement("REVERSAL", "-10", "2.5") { reversesMovementId = opening }
        }
        books.movement("REVERSAL", "-10", "-2.5") { reversesMovementId = opening }
    }

    @Test
    fun `the application role never rewrites whose day a run is, nor deletes one`() {
        val row = INTEREST_ACCRUAL_RUN.ID.eq(Books("INTEREST-RUN").run(DAY))
        val update = { dsl.update(INTEREST_ACCRUAL_RUN) }

        assertPrivilegeRefused("an update of the day") {
            update().set(INTEREST_ACCRUAL_RUN.ACCRUED_ON, DAY.plusDays(1)).where(row).execute()
        }
        assertPrivilegeRefused("an update of what the day began with") {
            update().set(INTEREST_ACCRUAL_RUN.CARRIED_IN, BigDecimal.ZERO).where(row).execute()
        }
        assertPrivilegeRefused("a delete") {
            dsl.deleteFrom(INTEREST_ACCRUAL_RUN).where(row).execute()
        }
        assertEquals(
            1,
            update().set(INTEREST_ACCRUAL_RUN.STATUS, "PAYMENT_DUE").where(row).execute(),
        )
    }

    private fun InterestAccrualRunRecord.running() {
        status = "RUNNING"
        carriedOut = null
    }

    /** The day came to [total], of which half a shilling is carried on. */
    private fun InterestAccrualRunRecord.posted(
        total: String,
        journal: UUID?,
    ) {
        totalAccrued = BigDecimal(total)
        carriedOut = BigDecimal("0.5")
        journalEntryId = journal
    }

    /** One tenant with a member's savings account and a journal. */
    private inner class Books(
        label: String,
    ) {
        val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        val journal: UUID = journals.insertBalancedJournal(tenant)
        val savings = product()
        val account = account()

        fun run(
            day: LocalDate,
            change: InterestAccrualRunRecord.() -> Unit = {},
        ): UUID {
            val row = dsl.newRecord(INTEREST_ACCRUAL_RUN)
            row.organisationId = organisation
            row.accruedOn = day
            row.depositProductId = savings
            row.branchId = tenant.branchId
            row.status = "POSTED"
            row.carriedIn = BigDecimal.ZERO
            row.carriedOut = BigDecimal.ZERO
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.change()
            row.insert()
            return row.id!!
        }

        fun movement(
            type: String,
            amount: String,
            interest: String?,
            change: DepositMovementRecord.() -> Unit = {},
        ): UUID {
            val row = dsl.newRecord(DEPOSIT_MOVEMENT)
            row.organisationId = organisation
            row.depositAccountId = account
            row.depositFamily = "FOSA"
            row.movementType = type
            row.amount = BigDecimal(amount)
            row.accruedInterestChange = interest?.let(::BigDecimal)
            row.valueDate = DAY
            row.sourceReference = "$type:$interest"
            row.journalEntryId = journal
            row.createdAt = OffsetDateTime.now()
            row.change()
            row.insert()
            return row.id!!
        }

        private fun product(): UUID {
            val row = dsl.newRecord(DEPOSIT_PRODUCT)
            row.organisationId = organisation
            row.code = "SAV"
            row.name = "Savings"
            row.depositFamily = "FOSA"
            row.productType = "ORDINARY"
            row.currencyCode = "KES"
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.insert()
            return row.id!!
        }

        private fun account(): UUID {
            val row = dsl.newRecord(DEPOSIT_ACCOUNT)
            row.organisationId = organisation
            row.memberId =
                members.member(organisation, tenant.branchId, MemberSchemaFixture.Row("M-1"))
            row.depositProductId = savings
            row.depositFamily = "FOSA"
            row.branchId = tenant.branchId
            row.accountNumber = "S-M-1-SAV"
            row.status = "OPEN"
            row.openedOn = DAY
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.insert()
            return row.id!!
        }
    }

    private fun assertRefused(
        constraint: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (ex: DataAccessException) {
            val cause = ex.mostSpecificCause as PSQLException
            assertEquals(constraint, cause.serverErrorMessage?.constraint, cause.message)
            return
        }
        fail("expected $constraint")
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2098, 1, 1)
    }
}
