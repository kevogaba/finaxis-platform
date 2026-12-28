package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.RebateAllocationRecord
import com.finaxis.platform.jooq.tables.records.RebateDeclarationRecord
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.REBATE_PAYMENT_RETURN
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
 * What `V131` adds (#593; ERD "BOSA interest"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RebateDeclarationSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a year states what it is worked out on, and an interim rate only its start`() {
        val books = Books("REBATE-KIND")
        val rule = "chk_rebate_declaration_kind"
        assertRefused(rule) { books.declaration { basis = null } }
        assertRefused(rule) { books.declaration { effectiveFrom = END } }
        assertRefused(rule) { books.declaration { kind = "INTERIM" } }
        assertRefused(rule) { books.interim { status = "DRAFT" } }
        assertRefused("chk_rebate_declaration_basis") { books.declaration { basis = "DAILY" } }
        assertRefused("chk_rebate_declaration_rate") {
            books.declaration { ratePercent = BigDecimal("100.0001") }
        }
        assertRefused("chk_rebate_declaration_source") {
            books.declaration { interestSource = "SURPLUS" }
        }
        assertRefused("chk_rebate_declaration_family") {
            books.declaration { depositFamily = "FOSA" }
        }
        assertRefused("chk_rebate_declaration_total") { books.declaration { totalGross = null } }
        books.interim()
    }

    @Test
    fun `one declaration of a year and one waiting interim rate live at a time`() {
        val (books, other) = Books("REBATE-LIVE") to Books("REBATE-OTHER")
        books.declaration()
        assertRefused("uq_rebate_declaration_live_year") { books.declaration() }
        books.declaration { decided("WITHDRAWN", declaredBy) }
        books.declaration { decided("REJECTED").also { decisionReason = "Another rate" } }

        books.interim()
        assertRefused("uq_rebate_declaration_pending_interim") { books.interim() }
        assertRefused("fk_rebate_declaration_product") {
            books.interim { depositProductId = other.product }
        }
        assertRefused("fk_rebate_declaration_fiscal_year") {
            other.declaration { fiscalYearId = books.year }
        }
    }

    @Test
    fun `a decision is whole, and names who may make it`() {
        val books = Books("REBATE-DECISION")
        assertRefused("chk_rebate_declaration_decision") {
            books.declaration { status = "APPROVED" }
        }
        assertRefused("chk_rebate_declaration_second_actor") {
            books.declaration {
                decided("REJECTED", declaredBy)
                selfApproved = true
                decisionReason = "Another rate"
            }
        }
        assertRefused("chk_rebate_declaration_self_approved") {
            books.declaration { decided("APPROVED", declaredBy) }
        }
        assertRefused("chk_rebate_declaration_withdrawn") {
            books.declaration { decided("WITHDRAWN") }
        }
        assertRefused("chk_rebate_declaration_decision_reason") {
            books.declaration { decided("REJECTED") }
        }
        assertRefused("chk_rebate_declaration_reversal") {
            books.declaration { decided("REVERSED") }
        }
        assertRefused("chk_rebate_declaration_payment") {
            books.declaration { decided("PAYING") }
        }
        books.declaration {
            decided("APPROVED", declaredBy)
            selfApproved = true
        }
    }

    @Test
    fun `a share is posted, taxed once and paid whole`() {
        val books = Books("REBATE-SHARE")
        val declaration = books.declaration { decided("APPROVED") }

        fun share(change: RebateAllocationRecord.() -> Unit) = books.share(declaration, change)

        assertRefused("chk_rebate_allocation_amounts") { share { gross = BigDecimal("-1") } }
        assertRefused("chk_rebate_allocation_posted") { share { postedOn = END } }
        assertRefused("chk_rebate_allocation_posted") {
            share {
                gross = BigDecimal.ZERO
                posted(books)
            }
        }
        assertRefused("chk_rebate_allocation_split") { share { split("1", "9") } }
        assertRefused("chk_rebate_allocation_split") {
            share {
                posted(books)
                split("0", "9")
            }
        }
        assertRefused("chk_rebate_allocation_taxed") {
            share {
                posted(books)
                split("1", "9")
            }
        }
        assertRefused("chk_rebate_allocation_paid") {
            share {
                posted(books)
                paid(books, "DEPOSITS")
            }
        }
        assertRefused("chk_rebate_allocation_paid") {
            share {
                posted(books)
                split("0", "10")
                paid(books, "PAYABLE")
            }
        }
        share {
            posted(books)
            split("1", "9")
            taxJournalId = books.journal
            taxedOn = END
            paid(books, "SAVINGS")
        }
        assertRefused("uq_rebate_allocation_account") { share {} }
    }

    @Test
    fun `the application role never rewrites what was declared or earned, nor deletes it`() {
        val books = Books("REBATE-ROLE")
        val id = books.declaration()
        val declaration = REBATE_DECLARATION.ID.eq(id)
        val share = REBATE_ALLOCATION.ID.eq(books.share(id) {})

        assertPrivilegeRefused("an update of the rate") {
            dsl
                .update(REBATE_DECLARATION)
                .set(REBATE_DECLARATION.RATE_PERCENT, BigDecimal.TEN)
                .where(declaration)
                .execute()
        }
        assertPrivilegeRefused("an update of who declared it") {
            dsl
                .update(REBATE_DECLARATION)
                .set(REBATE_DECLARATION.DECLARED_BY, uuidV7())
                .where(declaration)
                .execute()
        }
        assertPrivilegeRefused("an update of the interest") {
            dsl
                .update(REBATE_ALLOCATION)
                .set(REBATE_ALLOCATION.GROSS, BigDecimal.ONE)
                .where(share)
                .execute()
        }
        assertPrivilegeRefused("a delete of a share") {
            dsl.deleteFrom(REBATE_ALLOCATION).where(share).execute()
        }
        assertPrivilegeRefused("a delete") {
            dsl.deleteFrom(REBATE_DECLARATION).where(declaration).execute()
        }
    }

    @Test
    fun `a payment that came back is kept once and never rewritten`() {
        val books = Books("REBATE-RETURN")
        val share = books.share(books.declaration()) {}
        assertRefused("chk_rebate_payment_return_dates") {
            books.returned(share, on = END.minusDays(1))
        }
        val kept = REBATE_PAYMENT_RETURN.ID.eq(books.returned(share, on = END))
        assertRefused("uq_rebate_payment_return_payment") { books.returned(share, on = END) }
        assertRefused("fk_rebate_payment_return_allocation") {
            Books("REBATE-RETURN-OTHER").returned(share, on = END)
        }
        assertPrivilegeRefused("an update of a return") {
            dsl
                .update(REBATE_PAYMENT_RETURN)
                .set(REBATE_PAYMENT_RETURN.RETURNED_ON, END.plusDays(1))
                .where(kept)
                .execute()
        }
        assertPrivilegeRefused("a delete of a return") {
            dsl.deleteFrom(REBATE_PAYMENT_RETURN).where(kept).execute()
        }
    }

    private fun RebateDeclarationRecord.decided(
        to: String,
        by: UUID? = uuidV7(),
    ) {
        status = to
        decidedBy = by
        decidedAt = OffsetDateTime.now()
    }

    private fun RebateAllocationRecord.posted(books: Books) {
        postingJournalId = books.journal
        postedOn = END
    }

    private fun RebateAllocationRecord.split(
        tax: String,
        rest: String,
    ) {
        withholdingTax = BigDecimal(tax)
        net = BigDecimal(rest)
    }

    private fun RebateAllocationRecord.paid(
        books: Books,
        route: String,
    ) {
        paymentJournalId = books.journal
        paidOn = END
        paidRoute = route
        paymentAttempt = 1
    }

    /** One tenant with a member's deposits, a year that is over and a journal. */
    private inner class Books(
        label: String,
    ) {
        private val tenant = journals.createTenant(label)
        private val organisation = tenant.organisationId
        val journal: UUID = journals.insertBalancedJournal(tenant)
        val year: UUID =
            dsl.fetchValue(
                ACCOUNTING_FISCAL_YEAR.ID,
                ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisation),
            )!!
        val product = product()
        private val account = account()

        /** A year's declaration that awaits its decision. */
        fun declaration(change: RebateDeclarationRecord.() -> Unit = {}): UUID =
            row {
                kind = "YEAR"
                fiscalYearId = year
                yearStartDate = END.withDayOfYear(1)
                yearEndDate = END
                basis = "YEAR_END_BALANCE"
                totalGross = BigDecimal.TEN
                change()
            }

        fun interim(change: RebateDeclarationRecord.() -> Unit = {}): UUID =
            row {
                kind = "INTERIM"
                effectiveFrom = END
                change()
            }

        private fun row(change: RebateDeclarationRecord.() -> Unit): UUID {
            val row = dsl.newRecord(REBATE_DECLARATION)
            row.organisationId = organisation
            row.depositProductId = product
            row.depositFamily = "BOSA"
            row.ratePercent = BigDecimal("7.5")
            row.interestSource = "EXPENSE"
            row.status = "PENDING"
            row.declaredBy = uuidV7()
            row.declaredAt = OffsetDateTime.now()
            row.createdAt = row.declaredAt
            row.updatedAt = row.declaredAt
            row.change()
            row.insert()
            return row.id!!
        }

        /** Records that the payment of [share] made on the year's last day came back [on] a day. */
        fun returned(
            share: UUID,
            on: LocalDate,
        ): UUID {
            val row = dsl.newRecord(REBATE_PAYMENT_RETURN)
            row.organisationId = organisation
            row.rebateAllocationId = share
            row.paymentJournalId = journal
            row.paidOn = END
            row.reversalJournalId = journal
            row.returnedOn = on
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.insert()
            return row.id!!
        }

        fun share(
            declaration: UUID,
            change: RebateAllocationRecord.() -> Unit,
        ): UUID {
            val row = dsl.newRecord(REBATE_ALLOCATION)
            row.organisationId = organisation
            row.rebateDeclarationId = declaration
            row.depositAccountId = account
            row.basisAmount = BigDecimal("100")
            row.gross = BigDecimal.TEN
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.change()
            row.insert()
            return row.id!!
        }

        private fun product(): UUID {
            val row = dsl.newRecord(DEPOSIT_PRODUCT)
            row.organisationId = organisation
            row.code = "DEP"
            row.name = "Deposits"
            row.depositFamily = "BOSA"
            row.productType = "MEMBER_DEPOSIT"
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
            row.depositProductId = product
            row.depositFamily = "BOSA"
            row.branchId = tenant.branchId
            row.accountNumber = "D-M-1-DEP"
            row.status = "OPEN"
            row.openedOn = END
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
        val END: LocalDate = LocalDate.of(2098, 12, 31)
    }
}
