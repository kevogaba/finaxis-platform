package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.DividendAllocationRecord
import com.finaxis.platform.jooq.tables.records.DividendDeclarationRecord
import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_PRODUCT_RATE
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import org.jooq.DSLContext
import org.jooq.TableRecord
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
import kotlin.test.fail

/**
 * The tables `V106` creates (#559) as `V108` completes them (#562; ERD "Dividends"):
 * each constraint refusal by name, and the application role's privileges, through the
 * application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DividendSchemaIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DividendFixture(context, dsl, database)
    private val society = fixture.society()
    private val account = fixture.holder(society, "M-1", YEAR_END to "1000")
    private val evidence = fixture.evidence(society)
    private val now = OffsetDateTime.now()

    @Test
    fun `a declaration states its terms, its run and whole decisions`() {
        val refusals =
            listOf<Pair<String, DividendDeclarationRecord.() -> Unit>>(
                "basis" to { basis = "MONTHLY" },
                "eligibility" to { eligibility = "ANYONE" },
                "runs" to { computationRun = 2 },
                "total" to { totalDeclared = BigDecimal.ONE },
                "total" to { computationRun = 1 },
                "tax" to { withholdingTaxPercent = BigDecimal("100.5") },
                "regulator_approval" to { regulatorApprovalReference = " " },
                "status" to { status = "PAID" },
                "submission" to { status = "PENDING_APPROVAL" },
                "submission" to { submittedBy = MAKER },
                "approval" to {
                    submitted()
                    status = "APPROVED"
                },
                "self_approved" to {
                    submitted()
                    approvedBy(MAKER)
                },
                "self_approved" to {
                    submitted()
                    approvedBy(CHECKER)
                    selfApproved = true
                },
                "reversal" to {
                    submitted()
                    approvedBy(CHECKER)
                    status = "REVERSED"
                },
                "return" to { returnReason = " " },
                "return" to {
                    submitted()
                    returnReason = "Check the rates"
                },
                "gates" to {
                    submitted()
                    approvedBy(CHECKER)
                    deductsShareArrears = null
                },
                "row_version" to { rowVersion = -1 },
            )
        val appropriation = fixture.appropriation(society)
        refusals.forEach { (suffix, change) ->
            assertRefused("chk_dividend_declaration_$suffix") {
                declaration(appropriation, change)
            }
        }
        assertRefused("fk_dividend_declaration_capital_evidence") {
            declaration(appropriation) { capitalEvidenceDocumentId = uuidV7() }
        }
        declaration(appropriation) {
            submitted()
            approvedBy(MAKER)
            selfApproved = true
        }
    }

    @Test
    fun `an appropriation has one live dividend and one dividend line`() {
        val appropriation = fixture.appropriation(society, yearEnd = YEAR_END.minusYears(1))
        declaration(appropriation) { status = "CANCELLED" }
        declaration(appropriation)
        assertRefused("uq_dividend_declaration_live") { declaration(appropriation) }
        assertRefused("fk_dividend_declaration_appropriation") { declaration(uuidV7()) }

        val line =
            dsl.fetchSingle(
                SURPLUS_APPROPRIATION_LINE,
                SURPLUS_APPROPRIATION_LINE.APPROPRIATION_ID
                    .eq(appropriation)
                    .and(SURPLUS_APPROPRIATION_LINE.KIND.eq("DIVIDEND")),
            )
        listOf(
            "uq_surplus_appropriation_line_dividend" to "DIVIDEND",
            "chk_surplus_appropriation_line_kind" to "BONUS",
        ).forEach { (constraint, kind) ->
            assertRefused(constraint) {
                val second = SURPLUS_APPROPRIATION_LINE.newRecord()
                second.organisationId = line.organisationId
                second.appropriationId = appropriation
                second.lineNumber = 9
                second.kind = kind
                second.glAccountId = line.glAccountId
                second.amount = BigDecimal.ONE
                second.createdAt = now
                second.updatedAt = now
                insert(second)
            }
        }
    }

    @Test
    fun `an allocation divides its gross whole and once for each account and run`() {
        val declaration =
            declaration(fixture.appropriation(society, yearEnd = YEAR_END.minusYears(2)))
        listOf<Pair<String, DividendAllocationRecord.() -> Unit>>(
            "run" to { computationRun = 0 },
            "amounts" to { gross = BigDecimal("-1") },
            "split" to { net = BigDecimal.TEN },
            "split" to { divided("9.99") },
            "route" to { payoutRoute = "CASH" },
            "status" to {
                divided("10")
                journalEntryId = uuidV7()
                status = "PAID"
            },
            "posted" to {
                divided("10")
                status = "POSTED"
            },
            "tax_posted" to { taxJournalEntryId = uuidV7() },
        ).forEach { (suffix, change) ->
            assertRefused("chk_dividend_allocation_$suffix") { allocation(declaration, change) }
        }
        allocation(declaration) { divided("10") }
        assertRefused("uq_dividend_allocation_account_run") { allocation(declaration) }
        allocation(declaration) { computationRun = 2 }
    }

    @Test
    fun `the application role replaces rates and never what a dividend was worked out on`() {
        val declaration =
            declaration(fixture.appropriation(society, yearEnd = YEAR_END.minusYears(3)))
        val allocation = DIVIDEND_ALLOCATION.ID.eq(allocation(declaration))
        rate(declaration, "8")
        assertRefused("uq_dividend_product_rate_product") { rate(declaration, "9") }
        val rates = DIVIDEND_PRODUCT_RATE.DIVIDEND_DECLARATION_ID.eq(declaration)
        assertEquals(1, dsl.deleteFrom(DIVIDEND_PRODUCT_RATE).where(rates).execute())
        assertRefused("chk_dividend_product_rate_percent") { rate(declaration, "-1") }

        assertPrivilegeRefused("an update of the gross") {
            dsl
                .update(DIVIDEND_ALLOCATION)
                .set(DIVIDEND_ALLOCATION.GROSS, BigDecimal.ONE)
                .where(allocation)
                .execute()
        }
        assertPrivilegeRefused("an update of the appropriation") {
            dsl
                .update(DIVIDEND_DECLARATION)
                .set(DIVIDEND_DECLARATION.APPROPRIATION_ID, uuidV7())
                .where(DIVIDEND_DECLARATION.ID.eq(declaration))
                .execute()
        }
        assertPrivilegeRefused("a delete of an allocation") {
            dsl.deleteFrom(DIVIDEND_ALLOCATION).where(allocation).execute()
        }
        assertPrivilegeRefused("a delete of a declaration") {
            dsl
                .deleteFrom(DIVIDEND_DECLARATION)
                .where(DIVIDEND_DECLARATION.ID.eq(declaration))
                .execute()
        }
    }

    private fun declaration(
        appropriation: UUID,
        change: DividendDeclarationRecord.() -> Unit = {},
    ): UUID {
        val row = DIVIDEND_DECLARATION.newRecord()
        row.organisationId = society.id
        row.appropriationId = appropriation
        row.basis = "YEAR_END_BALANCE"
        row.eligibility = "HOLDER_AT_YEAR_END"
        row.requestedRun = 1
        row.bylawVersionId = uuidV7()
        row.status = "DRAFT"
        row.createdAt = now
        row.createdBy = MAKER
        row.updatedAt = now
        row.change()
        insert(row)
        return dsl
            .select(DIVIDEND_DECLARATION.ID)
            .from(DIVIDEND_DECLARATION)
            .where(DIVIDEND_DECLARATION.APPROPRIATION_ID.eq(appropriation))
            .orderBy(DIVIDEND_DECLARATION.ID.desc())
            .limit(1)
            .fetchSingle()
            .value1()!!
    }

    private fun allocation(
        declaration: UUID,
        change: DividendAllocationRecord.() -> Unit = {},
    ): UUID {
        val row = DIVIDEND_ALLOCATION.newRecord()
        row.organisationId = society.id
        row.dividendDeclarationId = declaration
        row.shareAccountId = account
        row.computationRun = 1
        row.basisAmount = BigDecimal("100")
        row.gross = BigDecimal("10")
        row.status = "COMPUTED"
        row.createdAt = now
        row.updatedAt = now
        row.change()
        insert(row)
        return dsl
            .select(DIVIDEND_ALLOCATION.ID)
            .from(DIVIDEND_ALLOCATION)
            .where(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration))
            .limit(1)
            .fetchSingle()
            .value1()!!
    }

    private fun rate(
        declaration: UUID,
        percent: String,
    ) {
        val row = DIVIDEND_PRODUCT_RATE.newRecord()
        row.organisationId = society.id
        row.dividendDeclarationId = declaration
        row.shareProductId = society.product
        row.ratePercent = BigDecimal(percent)
        row.createdAt = now
        row.updatedAt = now
        insert(row)
    }

    private fun insert(row: TableRecord<*>) {
        dsl.executeInsert(row)
    }

    private fun DividendDeclarationRecord.submitted() {
        status = "PENDING_APPROVAL"
        submittedBy = MAKER
        submittedAt = now
    }

    private fun DividendDeclarationRecord.approvedBy(person: UUID) {
        status = "APPROVED"
        approvedBy = person
        approvedAt = now
        capitalEvidenceDocumentId = evidence
        withholdingTaxPercent = BigDecimal("5")
        packVersionId = uuidV7()
        deductsShareArrears = false
    }

    private fun DividendAllocationRecord.divided(net: String) {
        withholdingTax = BigDecimal.ZERO
        duesDeducted = BigDecimal.ZERO
        arrearsToShares = BigDecimal.ZERO
        this.net = BigDecimal(net)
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
        val MAKER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
    }
}
