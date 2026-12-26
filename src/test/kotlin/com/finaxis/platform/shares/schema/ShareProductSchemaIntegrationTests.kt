package com.finaxis.platform.shares.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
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
 * The tables `V101` creates (#553; ERD "Products"): each constraint refusal by name and SQLSTATE,
 * and the application role's privileges. Every row is written through the application's
 * connection, so the privilege assertions exercise the role production runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareProductSchemaIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val proposer = uuidV7()
    private val approver = uuidV7()

    @Test
    fun `a product code is unique per tenant and every column is bounded`() {
        val org = organisation("product")
        product(org, "ORD")
        product(organisation("other"), "ORD")

        assertRefused("uq_share_product_code", UNIQUE_VIOLATION) { product(org, "ORD") }
        listOf("ord", "", "1A", "A-B", "A".repeat(21)).forEach {
            assertRefused("chk_share_product_code", CHECK_VIOLATION) { product(org, it) }
        }
        listOf("", "  ", "x".repeat(201)).forEach {
            assertRefused("chk_share_product_name", CHECK_VIOLATION) {
                product(org, "N", name = it)
            }
        }
        assertRefused("chk_share_product_class", CHECK_VIOLATION) {
            product(org, "C", shareClass = "PREFERRED")
        }
        assertRefused("chk_share_product_currency", CHECK_VIOLATION) {
            product(org, "C", currency = "kes")
        }
    }

    @Test
    fun `one version is pending per product and numbers are unique per product`() {
        val org = organisation("pending")
        val product = product(org, "ORD")
        val other = product(org, "VOL")
        version(org, product, 1)
        version(org, other, 1)

        assertRefused("uq_share_product_version_pending", UNIQUE_VIOLATION) {
            version(org, product, 2)
        }
        assertRefused("uq_share_product_version_number", UNIQUE_VIOLATION) {
            version(org, product, 1, Row(status = "REJECTED", reason = "No"))
        }
    }

    @Test
    fun `approved and superseded windows of one product never overlap`() {
        val org = organisation("overlap")
        val product = product(org, "ORD")
        version(org, product, 1, Row(status = "SUPERSEDED", to = FIRST.plusDays(9)))
        version(org, product, 2, Row(status = "APPROVED", from = FIRST.plusDays(10)))

        assertRefused("ex_share_product_version_no_overlap", EXCLUSION_VIOLATION) {
            version(org, product, 3, Row(status = "APPROVED", from = FIRST.plusDays(20)))
        }
        version(org, product, 3, Row(from = FIRST.plusDays(20)))
        version(org, product(org, "VOL"), 1, Row(status = "APPROVED"))
    }

    @Test
    fun `the decision, the second person, the withdrawal and the reason are checked`() {
        val org = organisation("decision")
        val product = product(org, "ORD")
        listOf(
            "second_actor" to Row(status = "REJECTED", decidedBy = proposer, reason = "No"),
            "self_approved" to Row(status = "APPROVED", decidedBy = proposer),
            "self_approved" to Row(status = "APPROVED", selfApproved = true),
            "self_approved" to Row(selfApproved = true),
            "withdrawn" to Row(status = "WITHDRAWN", decidedBy = approver),
            "decision" to Row(status = "PENDING", decidedBy = approver),
            "decision_reason" to Row(status = "REJECTED"),
            "decision_reason" to Row(status = "REJECTED", reason = "   "),
            "decision_reason" to Row(status = "REJECTED", reason = "x".repeat(501)),
            "superseded_closed" to Row(status = "SUPERSEDED"),
            "window" to Row(status = "APPROVED", to = FIRST.minusDays(1)),
        ).forEach { (suffix, row) ->
            assertRefused("chk_share_product_version_$suffix", CHECK_VIOLATION) {
                version(org, product, 1, row)
            }
        }
        assertRefused("chk_share_product_version_number", CHECK_VIOLATION) {
            version(org, product, 0)
        }
        version(
            org,
            product,
            1,
            Row(status = "APPROVED", decidedBy = proposer, selfApproved = true),
        )
    }

    @Test
    fun `the terms are bounded and belong to the version's own tenant`() {
        val org = organisation("terms")
        val product = product(org, "ORD")
        listOf(
            "par_value" to Row(parValue = "0"),
            "minimum_paid" to Row(minimumPaid = "-1"),
            "refund_rule" to Row(refundRule = "ANY_TIME"),
            "approval_reference" to Row(reference = " "),
            "approval_reference" to Row(reference = "x".repeat(201)),
        ).forEach { (suffix, row) ->
            assertRefused("chk_share_product_version_$suffix", CHECK_VIOLATION) {
                version(org, product, 1, row)
            }
        }
        val foreign = organisation("foreign")
        assertRefused("fk_share_product_version_product", FOREIGN_KEY_VIOLATION) {
            version(foreign, product, 1)
        }
        assertRefused("fk_share_product_version_mapping_set", FOREIGN_KEY_VIOLATION) {
            version(org, product, 1, Row(mappingSet = mappingSet(foreign)))
        }
    }

    @Test
    fun `the application role rewrites no product, no term and deletes nothing`() {
        val org = organisation("grants")
        val product = product(org, "ORD")
        val version = version(org, product, 1)

        assertPrivilegeRefused("an update of a product's name") {
            dsl
                .update(SHARE_PRODUCT)
                .set(SHARE_PRODUCT.NAME, "Other")
                .where(SHARE_PRODUCT.ID.eq(product))
                .execute()
        }
        assertPrivilegeRefused("a delete of a product") {
            dsl.deleteFrom(SHARE_PRODUCT).where(SHARE_PRODUCT.ID.eq(product)).execute()
        }
        assertPrivilegeRefused("an update of the par value") {
            dsl
                .update(SHARE_PRODUCT_VERSION)
                .set(SHARE_PRODUCT_VERSION.PAR_VALUE, BigDecimal.TEN)
                .where(SHARE_PRODUCT_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("an update of the start") {
            dsl
                .update(SHARE_PRODUCT_VERSION)
                .set(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM, FIRST.plusDays(1))
                .where(SHARE_PRODUCT_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("a delete of a version") {
            dsl
                .deleteFrom(SHARE_PRODUCT_VERSION)
                .where(SHARE_PRODUCT_VERSION.ID.eq(version))
                .execute()
        }
    }

    private fun organisation(label: String): UUID {
        val admin = tenants.createPlatformOperator("SH-SCHEMA-admin")
        return withRequestContext {
            tenants.createActiveOrganisation("SH-SCHEMA-$label", admin)
        }
    }

    /** The columns a test may vary; a decided status is decided by [decidedBy]. */
    private data class Row(
        val status: String = "PENDING",
        val from: LocalDate = FIRST,
        val to: LocalDate? = null,
        val decidedBy: UUID? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
        val parValue: String = "20",
        val minimumPaid: String = "0",
        val refundRule: String = "NEVER",
        val reference: String? = null,
        val mappingSet: UUID? = null,
    )

    private fun product(
        organisation: UUID,
        code: String,
        name: String = "Ordinary shares",
        shareClass: String = "COMPULSORY",
        currency: String = "KES",
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SHARE_PRODUCT)
            .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
            .set(SHARE_PRODUCT.CODE, code)
            .set(SHARE_PRODUCT.NAME, name)
            .set(SHARE_PRODUCT.SHARE_CLASS, shareClass)
            .set(SHARE_PRODUCT.CURRENCY_CODE, currency)
            .set(SHARE_PRODUCT.CREATED_AT, now)
            .set(SHARE_PRODUCT.UPDATED_AT, now)
            .returning(SHARE_PRODUCT.ID)
            .fetchSingle()
            .id!!
    }

    private fun version(
        organisation: UUID,
        product: UUID,
        number: Int,
        row: Row = Row(),
    ): UUID {
        val mapping = row.mappingSet ?: mappingSet(organisation)
        val decidedBy = row.decidedBy ?: approver.takeIf { row.status != "PENDING" }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SHARE_PRODUCT_VERSION)
            .set(SHARE_PRODUCT_VERSION.ORGANISATION_ID, organisation)
            .set(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID, product)
            .set(SHARE_PRODUCT_VERSION.VERSION_NUMBER, number)
            .set(SHARE_PRODUCT_VERSION.STATUS, row.status)
            .set(SHARE_PRODUCT_VERSION.PAR_VALUE, BigDecimal(row.parValue))
            .set(SHARE_PRODUCT_VERSION.MINIMUM_PAID, BigDecimal(row.minimumPaid))
            .set(SHARE_PRODUCT_VERSION.TRANSFERABLE, true)
            .set(SHARE_PRODUCT_VERSION.REFUND_RULE, row.refundRule)
            .set(SHARE_PRODUCT_VERSION.SEIZABLE_ON_DEFAULT, false)
            .set(SHARE_PRODUCT_VERSION.MAPPING_SET_ID, mapping)
            .set(SHARE_PRODUCT_VERSION.REGULATOR_APPROVAL_REFERENCE, row.reference)
            .set(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM, row.from)
            .set(SHARE_PRODUCT_VERSION.EFFECTIVE_TO, row.to)
            .set(SHARE_PRODUCT_VERSION.PROPOSED_BY, proposer)
            .set(SHARE_PRODUCT_VERSION.PROPOSED_AT, now)
            .set(SHARE_PRODUCT_VERSION.DECIDED_BY, decidedBy)
            .set(SHARE_PRODUCT_VERSION.DECIDED_AT, decidedBy?.let { now })
            .set(SHARE_PRODUCT_VERSION.DECISION_REASON, row.reason)
            .set(SHARE_PRODUCT_VERSION.SELF_APPROVED, row.selfApproved)
            .set(SHARE_PRODUCT_VERSION.CREATED_AT, now)
            .set(SHARE_PRODUCT_VERSION.UPDATED_AT, now)
            .returning(SHARE_PRODUCT_VERSION.ID)
            .fetchSingle()
            .id!!
    }

    private fun mappingSet(organisation: UUID): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(GL_ACCOUNT_MAPPING_SET)
            .set(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID, organisation)
            .set(GL_ACCOUNT_MAPPING_SET.CODE, "SH-${uuidV7().toString().takeLast(8).uppercase()}")
            .set(GL_ACCOUNT_MAPPING_SET.NAME, "Share schema test")
            .set(GL_ACCOUNT_MAPPING_SET.STATUS, "DRAFT")
            .set(GL_ACCOUNT_MAPPING_SET.CREATED_AT, now)
            .set(GL_ACCOUNT_MAPPING_SET.CREATED_BY, proposer)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_AT, now)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_BY, proposer)
            .returning(GL_ACCOUNT_MAPPING_SET.ID)
            .fetchSingle()
            .id!!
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
        val FIRST: LocalDate = LocalDate.of(2098, 1, 1)
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val EXCLUSION_VIOLATION = "23P01"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
