package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_CHARGE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.LoanProductRows
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What `V139` adds (#605; ERD "Products"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanProductSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanProductFixture(context, dsl, database)
    private val rows = LoanProductRows(dsl)

    private inner class Setting {
        val society = fixture.society()
        val tenant = society.tenant
        val references = LoanProductRows.References(society.mappingSet, society.policy)
        val product = rows.product(tenant.id)

        fun version(change: LoanProductVersionRecord.() -> Unit = {}) =
            rows.version(product, references, tenant.maker, tenant.today, change)

        fun approved(change: LoanProductVersionRecord.() -> Unit = {}) =
            version {
                status = "APPROVED"
                decidedBy = tenant.checker
                decidedAt = OffsetDateTime.now()
                change()
            }
    }

    @Test
    fun `versions of one product never overlap, and their decision is whole`() {
        val at = Setting()
        assertRefused("uq_loan_product_code") { rows.product(at.tenant.id) }
        assertRefused("chk_loan_product_code") { rows.product(at.tenant.id) { code = "x" } }
        assertRefused("chk_loan_product_version_decision") {
            at.version { decidedBy = at.tenant.maker }
        }
        assertRefused("chk_loan_product_version_self_approved") {
            at.approved { decidedBy = at.tenant.maker }
        }
        assertRefused("chk_loan_product_version_superseded_closed") {
            at.approved { status = "SUPERSEDED" }
        }
        at.approved()
        assertRefused("uq_loan_product_version_number") { at.version() }
        assertRefused("ex_loan_product_version_no_overlap") {
            at.approved {
                versionNumber = 2
                effectiveFrom = at.tenant.today.plusDays(1)
            }
        }
        at.version { versionNumber = 2 }
        assertRefused("uq_loan_product_version_pending") { at.version { versionNumber = 3 } }
        val other = Setting()
        assertRefused("fk_loan_product_version_approval_policy") {
            other.version { approvalPolicyId = at.society.policy }
        }
        assertRefused("fk_loan_product_version_mapping_set") {
            other.version { mappingSetId = at.society.mappingSet }
        }
    }

    @Test
    fun `the terms have the shape a loan can follow`() {
        val at = Setting()
        val refusals =
            mapOf<String, LoanProductVersionRecord.() -> Unit>(
                "late_interest" to { interestMethod = "FLAT" },
                "annual_rate" to { annualRate = BigDecimal(201) },
                "instalments" to { instalmentsMax = 521 },
                "amounts" to { amountMax = BigDecimal("0.5") },
                "grace" to { principalGrace = 1 },
                "due_day" to {
                    dueDay = 5
                    frequency = "WEEKLY"
                },
                "first_instalment" to { firstInstalmentDays = 93 },
                "rounding_step" to { roundingStep = BigDecimal.ZERO },
                "route" to { route = arrayOf("EMPLOYER_CONFIRMATION") },
                "rules" to { security = JSONB.valueOf("{}") },
                "allocation_order" to { allocationOrder = Array(4) { "FEE" } },
                "acceptance_methods" to { acceptanceMethods = emptyArray() },
                "offer_days" to { offerDays = 0 },
                "new_member_months" to { newMemberMonths = 0 },
                "authority_reference" to { authorityApprovalReference = " " },
            )
        refusals.forEach { (name, change) ->
            assertRefused("chk_loan_product_version_$name") { at.version(change) }
        }
    }

    @Test
    fun `a charge is an amount or a bounded percent`() {
        val at = Setting()
        val version = at.version()
        assertRefused("chk_loan_charge_value") {
            rows.charge(version) { value = BigDecimal(101) }
        }
        assertRefused("chk_loan_charge_bounds") {
            rows.charge(version) {
                basis = "FLAT"
                minimum = BigDecimal.ONE
            }
        }
        assertRefused("chk_loan_charge_role") {
            rows.charge(version) {
                role = "INSURANCE_PAYABLE"
                timing = "AT_PAYOFF"
            }
        }
        rows.charge(version)
        assertRefused("uq_loan_charge_code") { rows.charge(version) }
        assertRefused("fk_loan_charge_version") {
            rows.charge(version) { organisationId = Setting().tenant.id }
        }
    }

    @Test
    fun `the application role never rewrites or deletes approved terms`() {
        assertPrivilegeRefused("LOAN_PRODUCT") {
            dsl.update(LOAN_PRODUCT).set(LOAN_PRODUCT.NAME, "x").execute()
        }
        assertPrivilegeRefused("LOAN_PRODUCT_VERSION") {
            dsl
                .update(LOAN_PRODUCT_VERSION)
                .set(LOAN_PRODUCT_VERSION.ANNUAL_RATE, BigDecimal.ONE)
                .execute()
        }
        assertPrivilegeRefused("LOAN_CHARGE") {
            dsl.update(LOAN_CHARGE).set(LOAN_CHARGE.VALUE, BigDecimal.ONE).execute()
        }
        listOf(LOAN_PRODUCT, LOAN_PRODUCT_VERSION, LOAN_CHARGE).forEach {
            assertPrivilegeRefused(it.name) { dsl.deleteFrom(it).execute() }
        }
    }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }.last { it is PSQLException }
        assertEquals(constraint, (cause as PSQLException).serverErrorMessage?.constraint)
    }
}
