package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanOpeningLineRecord
import com.finaxis.platform.jooq.tables.references.LOAN_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.lending.LoanProductRows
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
import kotlin.test.assertFailsWith

/**
 * The table `V148` creates (#618; ERD "Opening"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanOpeningSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a line that can't be a loan is refused by the rule it breaks`() {
        val books = Books("LOAN-OPENING")
        val one = BigDecimal.ONE
        val refusals =
            listOf<Pair<String, LoanOpeningLineRecord.() -> Unit>>(
                "number" to { legacyNumber = " OLD" },
                "principal" to { originalPrincipal = one },
                "owed" to { feesDue = one.negate() },
                "overdue" to {
                    interestOverdue = one
                    pastDueSince = DAY
                },
                "past_due" to { pastDueSince = DAY },
                "past_due" to { principalOverdue = one },
                "past_due" to {
                    principalOverdue = one
                    pastDueSince = disbursedOn
                },
                "rate" to { annualRate = BigDecimal("200.1") },
                "instalments" to { nextDueOn = null },
                "instalments" to { instalmentsLeft = 0 },
                "instalments" to {
                    principalOverdue = principal
                    pastDueSince = DAY
                },
                "restructured" to { timesRestructured = -1 },
                "pledged" to { pledgedAmount = one.negate() },
            )

        refusals.forEach { (rule, change) ->
            assertRefused("chk_loan_opening_line_$rule") { books.line(change) }
        }
    }

    @Test
    fun `a number is one line's in a batch, and a line stays inside its tenant`() {
        val (books, other) = Books("LOAN-OPENING") to Books("LOAN-OTHER")
        books.line()

        assertRefused("uq_loan_opening_line_number") { books.line() }
        val foreign =
            listOf<Pair<String, LoanOpeningLineRecord.() -> Unit>>(
                "batch" to { openingBalanceBatchId = other.batch },
                "member" to { memberId = other.member },
                "branch" to { branchId = other.branch },
                "product" to { loanProductId = other.product },
            )
        foreign.forEach { (what, change) ->
            assertRefused("fk_loan_opening_line_$what") {
                books.line {
                    legacyNumber = "OLD-2"
                    change()
                }
            }
        }
    }

    @Test
    fun `the application role replaces a line and never rewrites whose or how much`() {
        val row = LOAN_OPENING_LINE.ID.eq(Books("LOAN-OPENING").line())

        assertPrivilegeRefused("an update of the principal") {
            dsl
                .update(LOAN_OPENING_LINE)
                .set(LOAN_OPENING_LINE.PRINCIPAL, BigDecimal.ONE)
                .where(row)
                .execute()
        }
        assertPrivilegeRefused("an update of the member") {
            dsl
                .update(LOAN_OPENING_LINE)
                .set(LOAN_OPENING_LINE.MEMBER_ID, uuidV7())
                .where(row)
                .execute()
        }
        assertEquals(1, dsl.deleteFrom(LOAN_OPENING_LINE).where(row).execute())
    }

    /** One tenant with a member, a product and a draft opening batch. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        private val now = OffsetDateTime.now()
        val branch = tenant.branchId
        val member = members.member(organisation, branch, MemberSchemaFixture.Row("M-1"))
        val product: UUID = LoanProductRows(dsl).product(organisation).id!!
        val batch = batch()

        fun line(change: LoanOpeningLineRecord.() -> Unit = {}): UUID =
            dsl
                .newRecord(LOAN_OPENING_LINE)
                .apply {
                    organisationId = organisation
                    openingBalanceBatchId = batch
                    memberId = member
                    branchId = branch
                    loanProductId = product
                    legacyNumber = "OLD-1"
                    disbursedOn = DAY.minusMonths(6)
                    originalPrincipal = BigDecimal("100")
                    principal = BigDecimal.TEN
                    accruedInterest = BigDecimal.ZERO
                    feesDue = BigDecimal.ZERO
                    penaltyDue = BigDecimal.ZERO
                    principalOverdue = BigDecimal.ZERO
                    interestOverdue = BigDecimal.ZERO
                    annualRate = BigDecimal.TEN
                    instalmentsLeft = 1
                    nextDueOn = DAY.plusMonths(1)
                    timesRestructured = 0
                    pledgedAmount = BigDecimal.ZERO
                    createdAt = now
                    updatedAt = now
                    change()
                    insert()
                }.id!!

        private fun batch(): UUID =
            dsl
                .newRecord(OPENING_BALANCE_BATCH)
                .apply {
                    organisationId = organisation
                    openingDate = DAY
                    functionalCurrencyCode = "KES"
                    status = "DRAFT"
                    createdAt = now
                    createdBy = uuidV7()
                    updatedAt = now
                    insert()
                }.id!!
    }

    private fun assertRefused(
        constraint: String,
        block: () -> Unit,
    ) {
        val refused = assertFailsWith<DataAccessException>(constraint) { block() }
        val cause = refused.mostSpecificCause as PSQLException
        assertEquals(constraint, cause.serverErrorMessage?.constraint, cause.message)
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2098, 1, 1)
    }
}
