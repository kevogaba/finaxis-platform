package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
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
 * The table `V103` creates (#556; ERD "Transfers"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareTransferSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a transfer's decision is whole and an approval names the account and the minute`() {
        val books = Books("SHARE-TRANSFER")
        val (from, to) = books.account("M-1") to books.account("M-2")
        val approved = Row("APPROVED", CHECKER, to = to, minute = "MC/1", metOn = DAY)

        listOf(
            "status" to Row("DONE", CHECKER),
            "decision" to Row(decidedBy = CHECKER),
            "decision" to Row("WITHDRAWN"),
            "approval" to approved.copy(to = null),
            "approval" to approved.copy(minute = null),
            "approval" to approved.copy(metOn = null),
            "approval" to Row(to = to),
            "accounts" to approved.copy(to = from),
            "committee_minute" to approved.copy(minute = " "),
            "committee_minute" to approved.copy(minute = "x".repeat(201)),
            "second_actor" to Row("REJECTED", ASKER, reason = "No"),
            "self_approved" to approved.copy(decidedBy = ASKER),
            "self_approved" to approved.copy(selfApproved = true),
            "withdrawn" to Row("WITHDRAWN", CHECKER),
            "decision_reason" to Row("REJECTED", CHECKER),
            "decision_reason" to approved.copy(reason = "Yes"),
            "request_reason" to Row(asked = " "),
            "amount" to Row(amount = "0"),
        ).forEach { (suffix, row) ->
            assertRefused("chk_share_transfer_$suffix") { books.transfer(from, row) }
        }
        books.transfer(from)
        books.transfer(from, approved)
        books.transfer(from, approved.copy(decidedBy = ASKER, selfApproved = true))
        books.transfer(from, Row("WITHDRAWN", ASKER))
        books.transfer(from, Row("REJECTED", CHECKER, reason = "No"))
    }

    @Test
    fun `a transfer stays inside its tenant`() {
        val (books, other) = Books("SHARE-TRANSFER") to Books("SHARE-OTHER")
        val from = books.account("M-1")
        val foreign = other.account("M-1")

        assertRefused("fk_share_transfer_from_account") { books.transfer(foreign) }
        assertRefused("fk_share_transfer_to_member") {
            books.transfer(from, Row(receiver = other.member("M-9")))
        }
        assertRefused("fk_share_transfer_to_account") {
            books.transfer(from, Row("APPROVED", CHECKER, foreign, "MC/1", DAY))
        }
    }

    @Test
    fun `the application role never changes who gives how much to whom`() {
        val books = Books("SHARE-TRANSFER")
        val transfer = books.transfer(books.account("M-1"))
        val row = SHARE_TRANSFER.ID.eq(transfer)

        assertPrivilegeRefused("an update of the amount") {
            dsl
                .update(SHARE_TRANSFER)
                .set(SHARE_TRANSFER.AMOUNT, BigDecimal.ONE)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("an update of the receiver") {
            dsl
                .update(SHARE_TRANSFER)
                .set(SHARE_TRANSFER.TO_MEMBER_ID, uuidV7())
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("a delete") { dsl.deleteFrom(SHARE_TRANSFER).where(row).execute() }
    }

    /** What a transfer row varies in. */
    private data class Row(
        val status: String = "PENDING",
        val decidedBy: UUID? = null,
        val to: UUID? = null,
        val minute: String? = null,
        val metOn: LocalDate? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
        val asked: String = "Asked in writing",
        val amount: String = "10",
        val receiver: UUID? = null,
    )

    /** One tenant and the share rows written for it. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        private val product = product()
        private val receiver = member("M-0")

        fun member(number: String): UUID =
            members.member(organisation, tenant.branchId, MemberSchemaFixture.Row(number))

        private fun product(): UUID =
            dsl
                .insertInto(SHARE_PRODUCT)
                .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
                .set(SHARE_PRODUCT.CODE, "ORD")
                .set(SHARE_PRODUCT.NAME, "Shares")
                .set(SHARE_PRODUCT.SHARE_CLASS, "COMPULSORY")
                .set(SHARE_PRODUCT.CURRENCY_CODE, "KES")
                .set(SHARE_PRODUCT.CREATED_AT, now)
                .set(SHARE_PRODUCT.UPDATED_AT, now)
                .returning(SHARE_PRODUCT.ID)
                .fetchSingle()
                .id!!

        /** The account of a new member [number]. */
        fun account(number: String): UUID =
            dsl
                .insertInto(SHARE_ACCOUNT)
                .set(SHARE_ACCOUNT.ORGANISATION_ID, organisation)
                .set(SHARE_ACCOUNT.MEMBER_ID, member(number))
                .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
                .set(SHARE_ACCOUNT.BRANCH_ID, tenant.branchId)
                .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, "$number-ORD")
                .set(SHARE_ACCOUNT.STATUS, "OPEN")
                .set(SHARE_ACCOUNT.OPENED_ON, DAY)
                .set(SHARE_ACCOUNT.CREATED_AT, now)
                .set(SHARE_ACCOUNT.UPDATED_AT, now)
                .returning(SHARE_ACCOUNT.ID)
                .fetchSingle()
                .id!!

        fun transfer(
            from: UUID,
            row: Row = Row(),
        ): UUID =
            dsl
                .insertInto(SHARE_TRANSFER)
                .set(SHARE_TRANSFER.ORGANISATION_ID, organisation)
                .set(SHARE_TRANSFER.FROM_ACCOUNT_ID, from)
                .set(SHARE_TRANSFER.TO_MEMBER_ID, row.receiver ?: receiver)
                .set(SHARE_TRANSFER.TO_ACCOUNT_ID, row.to)
                .set(SHARE_TRANSFER.AMOUNT, BigDecimal(row.amount))
                .set(SHARE_TRANSFER.STATUS, row.status)
                .set(SHARE_TRANSFER.REQUEST_REASON, row.asked)
                .set(SHARE_TRANSFER.COMMITTEE_MINUTE_REFERENCE, row.minute)
                .set(SHARE_TRANSFER.COMMITTEE_MET_ON, row.metOn)
                .set(SHARE_TRANSFER.PROPOSED_BY, ASKER)
                .set(SHARE_TRANSFER.PROPOSED_AT, now)
                .set(SHARE_TRANSFER.DECIDED_BY, row.decidedBy)
                .set(SHARE_TRANSFER.DECIDED_AT, row.decidedBy?.let { now })
                .set(SHARE_TRANSFER.DECISION_REASON, row.reason)
                .set(SHARE_TRANSFER.SELF_APPROVED, row.selfApproved)
                .set(SHARE_TRANSFER.CREATED_AT, now)
                .set(SHARE_TRANSFER.UPDATED_AT, now)
                .returning(SHARE_TRANSFER.ID)
                .fetchSingle()
                .id!!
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
        val ASKER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
    }
}
