package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.jooq.JSONB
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
 * The table `V105` creates (#558; ERD "Offsets"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareOffsetSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `an offset states its debt, its notice, its officers and a whole decision`() {
        val books = Books("SHARE-OFFSET")
        val account = books.account("M-1")
        val approved = Row("APPROVED", CHECKER)

        listOf(
            "status" to Row("DONE", CHECKER),
            "decision" to Row(decidedBy = CHECKER),
            "decision" to Row("APPROVED"),
            "second_actor" to Row("REJECTED", ASKER, reason = "No"),
            "self_approved" to approved.copy(decidedBy = ASKER),
            "self_approved" to approved.copy(selfApproved = true),
            "withdrawn" to Row("WITHDRAWN", CHECKER),
            "decision_reason" to Row("REJECTED", CHECKER),
            "decision_reason" to approved.copy(reason = "Yes"),
            "request_reason" to Row(asked = " "),
            "amount" to Row(amount = "0"),
            "kind" to Row(kind = "PLEDGE"),
            "loan_reference" to Row(loan = " "),
            "loan_reference" to Row(loan = "x".repeat(101)),
            "approving_officers" to Row(officers = "[]"),
            "approving_officers" to Row(officers = "{}"),
            "approving_officers" to Row(officers = "\"one\""),
        ).forEach { (suffix, row) ->
            assertRefused("chk_share_offset_$suffix") { books.offset(account, row) }
        }
        books.offset(account)
        books.offset(account, approved)
        books.offset(account, approved.copy(decidedBy = ASKER, selfApproved = true))
        books.offset(account, Row("WITHDRAWN", ASKER))
        books.offset(account, Row("REJECTED", CHECKER, reason = "No"))
    }

    @Test
    fun `an offset stays inside its tenant`() {
        val (books, other) = Books("SHARE-OFFSET") to Books("SHARE-OTHER")

        assertRefused("fk_share_offset_account") { books.offset(other.account("M-1")) }
    }

    @Test
    fun `the application role never changes what an offset pays`() {
        val books = Books("SHARE-OFFSET")
        val row = SHARE_OFFSET.ID.eq(books.offset(books.account("M-1")))

        assertPrivilegeRefused("an update of the amount") {
            dsl
                .update(SHARE_OFFSET)
                .set(SHARE_OFFSET.AMOUNT, BigDecimal.ONE)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("an update of the notice") {
            dsl
                .update(SHARE_OFFSET)
                .set(SHARE_OFFSET.NOTICE_GIVEN_ON, DAY)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("a delete") { dsl.deleteFrom(SHARE_OFFSET).where(row).execute() }
    }

    /** What an offset row varies in. */
    private data class Row(
        val status: String = "PENDING",
        val decidedBy: UUID? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
        val asked: String = "In arrears",
        val amount: String = "10",
        val kind: String = "DEFAULT_SEIZURE",
        val loan: String = "LOAN-1",
        val officers: String = "[\"$ASKER\"]",
    )

    /** One tenant and the share rows written for it. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        private val product = product()

        private fun member(number: String): UUID =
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

        fun offset(
            account: UUID,
            row: Row = Row(),
        ): UUID =
            dsl
                .insertInto(SHARE_OFFSET)
                .set(SHARE_OFFSET.ORGANISATION_ID, organisation)
                .set(SHARE_OFFSET.SHARE_ACCOUNT_ID, account)
                .set(SHARE_OFFSET.OFFSET_KIND, row.kind)
                .set(SHARE_OFFSET.LOAN_REFERENCE, row.loan)
                .set(SHARE_OFFSET.AMOUNT, BigDecimal(row.amount))
                .set(SHARE_OFFSET.NOTICE_GIVEN_ON, DAY)
                .set(SHARE_OFFSET.APPROVING_OFFICERS, JSONB.jsonb(row.officers))
                .set(SHARE_OFFSET.STATUS, row.status)
                .set(SHARE_OFFSET.REQUEST_REASON, row.asked)
                .set(SHARE_OFFSET.REQUESTED_BY, ASKER)
                .set(SHARE_OFFSET.REQUESTED_AT, now)
                .set(SHARE_OFFSET.DECIDED_BY, row.decidedBy)
                .set(SHARE_OFFSET.DECIDED_AT, row.decidedBy?.let { now })
                .set(SHARE_OFFSET.DECISION_REASON, row.reason)
                .set(SHARE_OFFSET.SELF_APPROVED, row.selfApproved)
                .set(SHARE_OFFSET.CREATED_AT, now)
                .set(SHARE_OFFSET.UPDATED_AT, now)
                .returning(SHARE_OFFSET.ID)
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
