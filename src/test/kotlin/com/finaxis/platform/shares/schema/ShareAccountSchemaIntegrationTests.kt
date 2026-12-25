package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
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
 * The tables `V102` creates (#554; ERD "Accounts and movements"): each constraint refusal by name
 * and SQLSTATE, and the application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareAccountSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a member has one account per product, numbered once per tenant`() {
        val books = Books("SHARE-ACCOUNT")
        val member = books.member("M-1")
        val product = books.product("ORD")
        books.account(member, product, "M-1-ORD")

        assertRefused("uq_share_account_member_product", UNIQUE_VIOLATION) {
            books.account(member, product, "M-1-ORD2")
        }
        assertRefused("uq_share_account_number", UNIQUE_VIOLATION) {
            books.account(books.member("M-2"), product, "M-1-ORD")
        }
        assertRefused("chk_share_account_closed", CHECK_VIOLATION) {
            books.account(books.member("M-3"), product, "M-3-ORD", status = "CLOSED")
        }
        assertRefused("fk_share_account_member", FOREIGN_KEY_VIOLATION) {
            books.account(Books("SHARE-OTHER").member("M-1"), product, "X-ORD")
        }
    }

    @Test
    fun `a movement's sign follows its type and a reversal names what it reverses`() {
        val books = Books("SHARE-SIGN")
        val account = books.account()
        listOf("CONTRIBUTION", "TRANSFER_IN", "REINVESTMENT", "OPENING").forEach {
            assertRefused("chk_share_movement_amount", CHECK_VIOLATION) {
                books.movement(account, Move(it, "-1"))
            }
        }
        listOf("TRANSFER_OUT", "REFUND", "OFFSET", "SEIZURE").forEach {
            assertRefused("chk_share_movement_amount", CHECK_VIOLATION) {
                books.movement(account, Move(it, "1"))
            }
        }
        val paid = books.movement(account)
        assertRefused("chk_share_movement_reversal", CHECK_VIOLATION) {
            books.movement(account, Move("REVERSAL", "-10", reason = "Twice"))
        }
        assertRefused("chk_share_movement_reversal", CHECK_VIOLATION) {
            books.movement(account, Move("REVERSAL", "-10", reverses = paid))
        }
        assertRefused("fk_share_movement_reverses", FOREIGN_KEY_VIOLATION) {
            val other = books.account(books.member("M-2"), books.product("VOL"), "M-2-VOL")
            books.movement(other, Move("REVERSAL", "-10", reverses = paid, reason = "Twice"))
        }
        books.movement(account, Move("REVERSAL", "-10", reverses = paid, reason = "Twice"))
        assertRefused("uq_share_movement_reverses", UNIQUE_VIOLATION) {
            books.movement(account, Move("REVERSAL", "-10", reverses = paid, reason = "Again"))
        }
    }

    @Test
    fun `a reference counts once per account and a journal is the tenant's own`() {
        val books = Books("SHARE-REF")
        val account = books.account()
        books.movement(account, Move(reference = "receipt-1"))

        assertRefused("uq_share_movement_source", UNIQUE_VIOLATION) {
            books.movement(account, Move(reference = "receipt-1"))
        }
        assertRefused("chk_share_movement_source_reference", CHECK_VIOLATION) {
            books.movement(account, Move(reference = "  "))
        }
        assertRefused("fk_share_movement_journal_entry", FOREIGN_KEY_VIOLATION) {
            books.movement(account, Move(journal = Books("SHARE-OTHER").journal))
        }
    }

    @Test
    fun `no balance is negative and one total is kept per currency`() {
        val books = Books("SHARE-BALANCE")
        val account = books.account()
        assertRefused("chk_share_balance_paid_amount", CHECK_VIOLATION) {
            books.balance(account, "-0.01")
        }
        books.balance(account, "0")
        assertRefused("chk_share_capital_total_paid_amount", CHECK_VIOLATION) {
            books.total("-0.01")
        }
        books.total("0")
        assertRefused("pk_share_capital_total", UNIQUE_VIOLATION) { books.total("0") }
    }

    @Test
    fun `a movement has one pending reversal, and its decision is whole`() {
        val books = Books("SHARE-REVERSAL")
        val movement = books.movement(books.account())
        listOf(
            "decision" to Decision(decidedBy = CHECKER),
            "second_actor" to Decision("REJECTED", ASKER, reason = "No"),
            "self_approved" to Decision("APPROVED", ASKER),
            "self_approved" to Decision("APPROVED", CHECKER, selfApproved = true),
            "withdrawn" to Decision("WITHDRAWN", CHECKER),
            "decision_reason" to Decision("REJECTED", CHECKER),
            "decision_reason" to Decision("APPROVED", CHECKER, reason = "Yes"),
        ).forEach { (suffix, decision) ->
            assertRefused("chk_share_reversal_$suffix", CHECK_VIOLATION) {
                books.reversal(movement, decision)
            }
        }
        books.reversal(movement, Decision("APPROVED", ASKER, selfApproved = true))
        books.reversal(movement, Decision("WITHDRAWN", ASKER))
        books.reversal(movement)
        assertRefused("uq_share_reversal_pending", UNIQUE_VIOLATION) { books.reversal(movement) }
    }

    @Test
    fun `the application role rewrites no movement and deletes nothing`() {
        val books = Books("SHARE-GRANTS")
        val account = books.account()
        val movement = books.movement(account)
        books.reversal(movement)
        books.balance(account, "10")
        books.total("10")

        assertPrivilegeRefused("an update of a movement's amount") {
            dsl
                .update(SHARE_MOVEMENT)
                .set(SHARE_MOVEMENT.AMOUNT, BigDecimal.TEN)
                .where(SHARE_MOVEMENT.ID.eq(movement))
                .execute()
        }
        assertPrivilegeRefused("an update of an account's member") {
            dsl
                .update(SHARE_ACCOUNT)
                .set(SHARE_ACCOUNT.MEMBER_ID, uuidV7())
                .where(SHARE_ACCOUNT.ID.eq(account))
                .execute()
        }
        assertPrivilegeRefused("an update of who asked") {
            dsl
                .update(SHARE_REVERSAL)
                .set(SHARE_REVERSAL.PROPOSED_BY, CHECKER)
                .where(SHARE_REVERSAL.SHARE_MOVEMENT_ID.eq(movement))
                .execute()
        }
        listOf(
            SHARE_REVERSAL,
            SHARE_BALANCE,
            SHARE_MOVEMENT,
            SHARE_ACCOUNT,
            SHARE_CAPITAL_TOTAL,
        ).forEach {
            assertPrivilegeRefused("a delete from ${it.name}") { dsl.deleteFrom(it).execute() }
        }
    }

    /** What a movement row varies in; the rest are a plain contribution's. */
    private data class Move(
        val type: String = "CONTRIBUTION",
        val amount: String = "10",
        val reference: String = "receipt-${uuidV7()}",
        val reverses: UUID? = null,
        val reason: String? = null,
        val journal: UUID? = null,
    )

    /** What a reversal request's decision varies in. */
    private data class Decision(
        val status: String = "PENDING",
        val decidedBy: UUID? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
    )

    /** One tenant with a posted journal, and the share rows written for it. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        val journal: UUID = journals.insertBalancedJournal(tenant)

        fun member(number: String): UUID =
            members.member(organisation, tenant.branchId, MemberSchemaFixture.Row(number))

        fun product(code: String): UUID =
            dsl
                .insertInto(SHARE_PRODUCT)
                .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
                .set(SHARE_PRODUCT.CODE, code)
                .set(SHARE_PRODUCT.NAME, "Shares $code")
                .set(SHARE_PRODUCT.SHARE_CLASS, "COMPULSORY")
                .set(SHARE_PRODUCT.CURRENCY_CODE, "KES")
                .set(SHARE_PRODUCT.CREATED_AT, now)
                .set(SHARE_PRODUCT.UPDATED_AT, now)
                .returning(SHARE_PRODUCT.ID)
                .fetchSingle()
                .id!!

        fun account(
            member: UUID = member("M-1"),
            product: UUID = product("ORD"),
            number: String = "M-1-ORD",
            status: String = "OPEN",
        ): UUID =
            dsl
                .insertInto(SHARE_ACCOUNT)
                .set(SHARE_ACCOUNT.ORGANISATION_ID, organisation)
                .set(SHARE_ACCOUNT.MEMBER_ID, member)
                .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
                .set(SHARE_ACCOUNT.BRANCH_ID, tenant.branchId)
                .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, number)
                .set(SHARE_ACCOUNT.STATUS, status)
                .set(SHARE_ACCOUNT.OPENED_ON, DAY)
                .set(SHARE_ACCOUNT.CREATED_AT, now)
                .set(SHARE_ACCOUNT.UPDATED_AT, now)
                .returning(SHARE_ACCOUNT.ID)
                .fetchSingle()
                .id!!

        fun movement(
            account: UUID,
            move: Move = Move(),
        ): UUID =
            dsl
                .insertInto(SHARE_MOVEMENT)
                .set(SHARE_MOVEMENT.ORGANISATION_ID, organisation)
                .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account)
                .set(SHARE_MOVEMENT.MOVEMENT_TYPE, move.type)
                .set(SHARE_MOVEMENT.AMOUNT, BigDecimal(move.amount))
                .set(SHARE_MOVEMENT.VALUE_DATE, DAY)
                .set(SHARE_MOVEMENT.SOURCE_REFERENCE, move.reference)
                .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, move.journal ?: journal)
                .set(SHARE_MOVEMENT.REVERSES_MOVEMENT_ID, move.reverses)
                .set(SHARE_MOVEMENT.REASON, move.reason)
                .set(SHARE_MOVEMENT.CREATED_AT, now)
                .returning(SHARE_MOVEMENT.ID)
                .fetchSingle()
                .id!!

        fun balance(
            account: UUID,
            amount: String,
        ) {
            dsl
                .insertInto(SHARE_BALANCE)
                .set(SHARE_BALANCE.SHARE_ACCOUNT_ID, account)
                .set(SHARE_BALANCE.ORGANISATION_ID, organisation)
                .set(SHARE_BALANCE.PAID_AMOUNT, BigDecimal(amount))
                .set(SHARE_BALANCE.CREATED_AT, now)
                .set(SHARE_BALANCE.UPDATED_AT, now)
                .execute()
        }

        fun total(amount: String) {
            dsl
                .insertInto(SHARE_CAPITAL_TOTAL)
                .set(SHARE_CAPITAL_TOTAL.ORGANISATION_ID, organisation)
                .set(SHARE_CAPITAL_TOTAL.CURRENCY_CODE, "KES")
                .set(SHARE_CAPITAL_TOTAL.PAID_AMOUNT, BigDecimal(amount))
                .set(SHARE_CAPITAL_TOTAL.CREATED_AT, now)
                .set(SHARE_CAPITAL_TOTAL.UPDATED_AT, now)
                .execute()
        }

        fun reversal(
            movement: UUID,
            decision: Decision = Decision(),
        ) {
            dsl
                .insertInto(SHARE_REVERSAL)
                .set(SHARE_REVERSAL.ORGANISATION_ID, organisation)
                .set(SHARE_REVERSAL.SHARE_MOVEMENT_ID, movement)
                .set(SHARE_REVERSAL.STATUS, decision.status)
                .set(SHARE_REVERSAL.REQUEST_REASON, "Entered twice")
                .set(SHARE_REVERSAL.PROPOSED_BY, ASKER)
                .set(SHARE_REVERSAL.PROPOSED_AT, now)
                .set(SHARE_REVERSAL.DECIDED_BY, decision.decidedBy)
                .set(SHARE_REVERSAL.DECIDED_AT, decision.decidedBy?.let { now })
                .set(SHARE_REVERSAL.DECISION_REASON, decision.reason)
                .set(SHARE_REVERSAL.SELF_APPROVED, decision.selfApproved)
                .set(SHARE_REVERSAL.CREATED_AT, now)
                .set(SHARE_REVERSAL.UPDATED_AT, now)
                .execute()
        }
    }

    private fun assertRefused(
        constraint: String,
        sqlState: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (ex: DataAccessException) {
            val cause = ex.mostSpecificCause as PSQLException
            assertEquals(constraint, cause.serverErrorMessage?.constraint, cause.message)
            assertEquals(sqlState, cause.sqlState, cause.message)
            return
        }
        fail("expected $constraint")
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2098, 1, 1)
        val ASKER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
