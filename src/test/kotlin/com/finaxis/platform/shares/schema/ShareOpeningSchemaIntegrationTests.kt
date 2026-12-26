package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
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
 * The table `V104` creates (#557; ERD "Opening detail"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareOpeningSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a line holds one positive amount an account and stays inside its tenant`() {
        val (books, other) = Books("SHARE-OPENING") to Books("SHARE-OTHER")

        listOf("0", "-1").forEach {
            assertRefused("chk_share_opening_line_amount") { books.line(amount = it) }
        }
        assertRefused("fk_share_opening_line_batch") { books.line(batch = other.batch) }
        assertRefused("fk_share_opening_line_share_account") { books.line(account = other.account) }
        books.line()
        assertRefused("uq_share_opening_line_account") { books.line() }
    }

    @Test
    fun `the application role replaces a line and never rewrites whose or how much`() {
        val books = Books("SHARE-OPENING")
        val row = SHARE_OPENING_LINE.ID.eq(books.line())

        assertPrivilegeRefused("an update of the amount") {
            dsl
                .update(SHARE_OPENING_LINE)
                .set(SHARE_OPENING_LINE.AMOUNT, BigDecimal.ONE)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("an update of the account") {
            dsl
                .update(SHARE_OPENING_LINE)
                .set(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID, uuidV7())
                .where(row)
                .execute()
        }
        assertEquals(1, dsl.deleteFrom(SHARE_OPENING_LINE).where(row).execute())
    }

    /** One tenant with a member's share account and a draft opening batch. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        val account = account()
        val batch = batch()

        private fun account(): UUID {
            val member =
                members.member(organisation, tenant.branchId, MemberSchemaFixture.Row("M-1"))
            val product =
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
            return dsl
                .insertInto(SHARE_ACCOUNT)
                .set(SHARE_ACCOUNT.ORGANISATION_ID, organisation)
                .set(SHARE_ACCOUNT.MEMBER_ID, member)
                .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
                .set(SHARE_ACCOUNT.BRANCH_ID, tenant.branchId)
                .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, "M-1-ORD")
                .set(SHARE_ACCOUNT.STATUS, "OPEN")
                .set(SHARE_ACCOUNT.OPENED_ON, DAY)
                .set(SHARE_ACCOUNT.CREATED_AT, now)
                .set(SHARE_ACCOUNT.UPDATED_AT, now)
                .returning(SHARE_ACCOUNT.ID)
                .fetchSingle()
                .id!!
        }

        private fun batch(): UUID =
            dsl
                .insertInto(OPENING_BALANCE_BATCH)
                .set(OPENING_BALANCE_BATCH.ORGANISATION_ID, organisation)
                .set(OPENING_BALANCE_BATCH.OPENING_DATE, DAY)
                .set(OPENING_BALANCE_BATCH.FUNCTIONAL_CURRENCY_CODE, "KES")
                .set(OPENING_BALANCE_BATCH.STATUS, "DRAFT")
                .set(OPENING_BALANCE_BATCH.CREATED_AT, now)
                .set(OPENING_BALANCE_BATCH.CREATED_BY, uuidV7())
                .set(OPENING_BALANCE_BATCH.UPDATED_AT, now)
                .returning(OPENING_BALANCE_BATCH.ID)
                .fetchSingle()
                .id!!

        fun line(
            amount: String = "10",
            batch: UUID = this.batch,
            account: UUID = this.account,
        ): UUID =
            dsl
                .insertInto(SHARE_OPENING_LINE)
                .set(SHARE_OPENING_LINE.ORGANISATION_ID, organisation)
                .set(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID, batch)
                .set(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID, account)
                .set(SHARE_OPENING_LINE.AMOUNT, BigDecimal(amount))
                .set(SHARE_OPENING_LINE.CREATED_AT, now)
                .set(SHARE_OPENING_LINE.UPDATED_AT, now)
                .returning(SHARE_OPENING_LINE.ID)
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
    }
}
