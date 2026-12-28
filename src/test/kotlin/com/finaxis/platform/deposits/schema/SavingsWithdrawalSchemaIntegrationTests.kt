package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.jooq.tables.records.SavingsWithdrawalRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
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
 * What `V132` adds (#595; ERD "Withdrawals"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SavingsWithdrawalSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `a notice has its days and nothing of a payment`() {
        val society = fixture.society()
        val account = fixture.openSavings(society, fixture.member(society, "M-0001"))

        fun insert(change: SavingsWithdrawalRecord.() -> Unit) = notice(society, account, change)

        assertRefused("chk_savings_withdrawal_amount") { insert { amount = BigDecimal.ZERO } }
        assertRefused("chk_savings_withdrawal_status") { insert { status = "PAID" } }
        assertRefused("chk_savings_withdrawal_notice") { insert { availableOn = null } }
        assertRefused("chk_savings_withdrawal_notice") {
            insert { availableOn = society.today.minusDays(1) }
        }
        assertRefused("chk_savings_withdrawal_channel") {
            insert { paid(uuidV7()).also { channel = "POST" } }
        }
        assertRefused("chk_savings_withdrawal_signed_by") {
            insert { paid(uuidV7()).also { signedBy = emptyArray() } }
        }
        listOf<SavingsWithdrawalRecord.() -> Unit>(
            { channel = "CASH" },
            { payoutId = uuidV7() },
            { status = "POSTED" },
        ).forEach { assertRefused("chk_savings_withdrawal_paid") { insert(it) } }
        insert { status = "CANCELLED" }
        insert { }
    }

    @Test
    fun `a payment is one movement of the same savings account, and one payout`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val (account, other) = List(2) { fixture.openSavings(society, member) }
        fixture.credit(society, member, CreditTarget.Account(account), "1000")
        val movement =
            dsl
                .fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account))
                .id!!

        assertRefused("fk_savings_withdrawal_movement") {
            notice(society, other) { paid(movement) }
        }
        val paid = notice(society, account) { paid(movement) }
        assertRefused("uq_savings_withdrawal_movement") {
            notice(society, account) { paid(movement) }
        }
        assertRefused("uq_savings_withdrawal_payout") {
            notice(society, account) {
                paid(movement)
                movementId = uuidV7()
                payoutId = paid.payoutId
            }
        }
        val bosa = fixture.open(society, member, BosaPolicy, society.bosa)
        assertRefused("fk_savings_withdrawal_account") { notice(society, bosa) { } }
        assertRefused("chk_savings_withdrawal_family") {
            notice(society, bosa) { depositFamily = "BOSA" }
        }
    }

    @Test
    fun `the application rewrites neither the money nor the notice, and deletes nothing`() {
        val society = fixture.society()
        val account = fixture.openSavings(society, fixture.member(society, "M-0001"))
        val id = notice(society, account) { }.id
        listOf(
            "UPDATE savings_withdrawal SET amount = 1 WHERE id = '$id'",
            "UPDATE savings_withdrawal SET available_on = notice_given_on WHERE id = '$id'",
            "UPDATE payout_instruction SET teller_decides = TRUE",
            "DELETE FROM savings_withdrawal WHERE id = '$id'",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    private fun SavingsWithdrawalRecord.paid(movement: UUID) {
        status = "POSTED"
        channel = "CASH"
        movementId = movement
        payoutId = uuidV7()
    }

    private fun notice(
        society: Society,
        account: UUID,
        change: SavingsWithdrawalRecord.() -> Unit,
    ): SavingsWithdrawalRecord =
        dsl.newRecord(SAVINGS_WITHDRAWAL).apply {
            organisationId = society.id
            depositAccountId = account
            depositFamily = "FOSA"
            amount = BigDecimal.TEN
            status = "NOTICE"
            noticeGivenOn = society.today
            availableOn = society.today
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
}
