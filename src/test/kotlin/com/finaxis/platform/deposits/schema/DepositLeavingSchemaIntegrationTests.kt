package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.LeavingMemberFixture
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.jooq.tables.records.DepositOffsetRecord
import com.finaxis.platform.jooq.tables.records.DepositRefundRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.DEPOSIT_REFUND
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
 * What `V136` adds (#600; ERD "Leaving and offsets"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositLeavingSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)
    private val leavers = LeavingMemberFixture(context, dsl, fixture)

    /** An account with money, its only movement and the exit of its member. */
    private inner class Setting {
        val society: Society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val account =
            fixture.openSavings(society, member).also {
                fixture.credit(society, member, CreditTarget.Account(it), "1000")
            }
        val movement =
            dsl
                .fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account))
                .id!!
        val nominee = leavers.nominee(society, member, "100")
        val exit = leavers.leaving(society, member).exitId

        fun refund(change: DepositRefundRecord.() -> Unit): DepositRefundRecord =
            dsl.newRecord(DEPOSIT_REFUND).apply {
                organisationId = society.id
                depositAccountId = account
                memberExitId = exit
                movementId = movement
                amount = BigDecimal.TEN
                status = "SENT"
                attempt = 1
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }

        fun offset(change: DepositOffsetRecord.() -> Unit): DepositOffsetRecord =
            dsl.newRecord(DEPOSIT_OFFSET).apply {
                organisationId = society.id
                depositAccountId = account
                obligationReference = "loan-1"
                requestedAmount = BigDecimal.TEN
                noticeGivenOn = society.today
                status = "PENDING"
                requestReason = "Arrears"
                requestedBy = ASKER
                requestedAt = OffsetDateTime.now()
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }
    }

    @Test
    fun `an account is refunded once to its member, or once to each nominee`() {
        val at = Setting()
        assertRefused("chk_deposit_refund_amount") { at.refund { amount = BigDecimal.ZERO } }
        assertRefused("chk_deposit_refund_status") { at.refund { status = "PAID" } }
        assertRefused("chk_deposit_refund_attempt") { at.refund { attempt = 0 } }
        assertRefused("fk_deposit_refund_exit") { at.refund { memberExitId = uuidV7() } }
        assertRefused("fk_deposit_refund_movement") { at.refund { movementId = uuidV7() } }
        assertRefused("fk_deposit_refund_related_party") {
            at.refund { memberRelatedPartyId = uuidV7() }
        }
        at.refund { }
        assertRefused("uq_deposit_refund_recipient") { at.refund { } }
        at.refund { memberRelatedPartyId = at.nominee }
        assertRefused("uq_deposit_refund_recipient") {
            at.refund { memberRelatedPartyId = at.nominee }
        }
    }

    @Test
    fun `an offset states its parts once approved, and who decided it`() {
        val at = Setting()
        assertRefused("chk_deposit_offset_requested_amount") {
            at.offset { requestedAmount = BigDecimal.ZERO }
        }
        assertRefused("chk_deposit_offset_obligation_reference") {
            at.offset { obligationReference = " " }
        }
        assertRefused("chk_deposit_offset_request_reason") { at.offset { requestReason = " " } }
        assertRefused("chk_deposit_offset_parts") { at.offset { principalAmount = BigDecimal.TEN } }
        assertRefused("chk_deposit_offset_parts") {
            at.offset { approved().also { feesAmount = BigDecimal.ONE } }
        }
        assertRefused("chk_deposit_offset_decision") { at.offset { decidedBy = OTHER } }
        assertRefused("chk_deposit_offset_self_approved") {
            at.offset { approved().also { decidedBy = ASKER } }
        }
        assertRefused("chk_deposit_offset_second_actor") {
            at.offset { decided("REJECTED", ASKER).also { decisionReason = "No" } }
        }
        assertRefused("chk_deposit_offset_decision_reason") {
            at.offset { decided("REJECTED", OTHER) }
        }
        assertRefused("chk_deposit_offset_withdrawn") { at.offset { decided("WITHDRAWN", OTHER) } }
        at.offset { approved() }
        at.offset { approved().also { decidedBy = ASKER }.also { selfApproved = true } }
        at.offset { decided("WITHDRAWN", ASKER) }
        at.offset { }
        assertRefused("uq_deposit_offset_pending") { at.offset { } }
        at.offset { obligationReference = "loan-2" }
    }

    @Test
    fun `the application rewrites neither whom a refund is for nor the debt of an offset`() {
        val at = Setting()
        val refund = at.refund { }.id
        val offset = at.offset { }.id
        listOf(
            "UPDATE deposit_refund SET amount = 1 WHERE id = '$refund'",
            "UPDATE deposit_refund SET member_related_party_id = NULL WHERE id = '$refund'",
            "DELETE FROM deposit_refund WHERE id = '$refund'",
            "UPDATE deposit_offset SET requested_amount = 1 WHERE id = '$offset'",
            "UPDATE deposit_offset SET obligation_reference = 'x' WHERE id = '$offset'",
            "DELETE FROM deposit_offset WHERE id = '$offset'",
            "UPDATE payout_instruction SET member_related_party_id = NULL",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    private fun DepositOffsetRecord.approved() {
        decided("APPROVED", OTHER)
        principalAmount = BigDecimal("6")
        interestAmount = BigDecimal("4")
        feesAmount = BigDecimal.ZERO
    }

    private fun DepositOffsetRecord.decided(
        to: String,
        by: UUID,
    ) {
        status = to
        decidedBy = by
        decidedAt = OffsetDateTime.now()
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

    private companion object {
        val ASKER: UUID = UUID(0, 1)
        val OTHER: UUID = UUID(0, 2)
    }
}
