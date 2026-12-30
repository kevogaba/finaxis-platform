package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.DepositOpeningLineRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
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
 * The table `V129` creates (#591; ERD "Opening detail"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositOpeningSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a line holds what its own family needs and nothing of the other's`() {
        val books = Books("DEPOSIT-OPENING")

        listOf("0", "-1").forEach {
            assertRefused("chk_deposit_opening_line_amount") {
                books.bosa { amount = BigDecimal(it) }
            }
        }
        assertRefused("chk_deposit_opening_line_family_details") {
            books.bosa { lineReference = "OLD-1" }
        }
        assertRefused("chk_deposit_opening_line_family_details") {
            books.bosa { lastActivityOn = DAY }
        }
        assertRefused("chk_deposit_opening_line_family_details") {
            books.savings(null)
        }
        assertRefused("chk_deposit_opening_line_family_details") {
            books.savings("OLD-1") { monthlyAmount = BigDecimal.TEN }
        }
        assertRefused("chk_deposit_opening_line_accrued_interest") {
            books.bosa { accruedInterest = BigDecimal.ONE }
        }
        assertRefused("chk_deposit_opening_line_accrued_interest") {
            books.savings("OLD-1") { accruedInterest = BigDecimal.ZERO }
        }
        assertRefused("chk_deposit_opening_line_reference") { books.savings(" OLD") }
        assertRefused("fk_deposit_opening_line_product") {
            books.bosa {
                depositFamily = "FOSA"
                lineReference = "OLD-1"
            }
        }
    }

    @Test
    fun `an account has one line a batch, and a line stays inside its tenant`() {
        val (books, other) = Books("DEPOSIT-OPENING") to Books("DEPOSIT-OTHER")
        assertRefused("fk_deposit_opening_line_batch") {
            books.bosa { openingBalanceBatchId = other.batch }
        }
        assertRefused("fk_deposit_opening_line_member") {
            books.bosa { memberId = other.member }
        }

        books.bosa()
        books.savings("OLD-1")
        books.savings("OLD-2")

        assertRefused("uq_deposit_opening_line_bosa") { books.bosa() }
        assertRefused("uq_deposit_opening_line_fosa") { books.savings("OLD-1") }
    }

    @Test
    fun `the application role replaces a line and never rewrites whose or how much`() {
        val row = DEPOSIT_OPENING_LINE.ID.eq(Books("DEPOSIT-OPENING").bosa())

        assertPrivilegeRefused("an update of the amount") {
            dsl
                .update(DEPOSIT_OPENING_LINE)
                .set(DEPOSIT_OPENING_LINE.AMOUNT, BigDecimal.ONE)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("an update of the member") {
            dsl
                .update(DEPOSIT_OPENING_LINE)
                .set(DEPOSIT_OPENING_LINE.MEMBER_ID, uuidV7())
                .where(row)
                .execute()
        }
        assertEquals(1, dsl.deleteFrom(DEPOSIT_OPENING_LINE).where(row).execute())
    }

    /** One tenant with a member, a product of each family and a draft opening batch. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        val member =
            members.member(organisation, tenant.branchId, MemberSchemaFixture.Row("M-1"))
        val batch = batch()
        private val deposits = product("DEP", "BOSA", "MEMBER_DEPOSIT")
        private val ordinary = product("SAV", "FOSA", "ORDINARY")

        fun bosa(change: DepositOpeningLineRecord.() -> Unit = {}): UUID =
            line(deposits, "BOSA", null, change)

        fun savings(
            oldNumber: String?,
            change: DepositOpeningLineRecord.() -> Unit = {},
        ): UUID = line(ordinary, "FOSA", oldNumber, change)

        private fun line(
            product: UUID,
            family: String,
            oldNumber: String?,
            change: DepositOpeningLineRecord.() -> Unit,
        ): UUID {
            val line = dsl.newRecord(DEPOSIT_OPENING_LINE)
            line.organisationId = organisation
            line.openingBalanceBatchId = batch
            line.memberId = member
            line.depositProductId = product
            line.depositFamily = family
            line.branchId = tenant.branchId
            line.accountNumberStem = "M-1-X"
            line.lineReference = oldNumber
            line.amount = BigDecimal.TEN
            line.createdAt = now
            line.updatedAt = now
            line.change()
            return dsl
                .insertInto(DEPOSIT_OPENING_LINE)
                .set(line)
                .returning(DEPOSIT_OPENING_LINE.ID)
                .fetchSingle()
                .id!!
        }

        private fun product(
            code: String,
            family: String,
            type: String,
        ): UUID =
            dsl
                .insertInto(DEPOSIT_PRODUCT)
                .set(DEPOSIT_PRODUCT.ORGANISATION_ID, organisation)
                .set(DEPOSIT_PRODUCT.CODE, code)
                .set(DEPOSIT_PRODUCT.NAME, code)
                .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, family)
                .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, type)
                .set(DEPOSIT_PRODUCT.CURRENCY_CODE, "KES")
                .set(DEPOSIT_PRODUCT.CREATED_AT, now)
                .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
                .returning(DEPOSIT_PRODUCT.ID)
                .fetchSingle()
                .id!!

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
