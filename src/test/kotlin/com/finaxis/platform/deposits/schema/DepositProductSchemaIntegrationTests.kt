package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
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
 * The tables `V126` creates (#587; ERD "Products (#587)"): each constraint refusal by name and
 * SQLSTATE, and the application role's privileges. Every row is written through the application's
 * connection, so the privilege assertions exercise the role production runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositProductSchemaIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val proposer = uuidV7()
    private val approver = uuidV7()

    @Test
    fun `a product's code is one among both families and its type is its family's`() {
        val org = organisation("product")
        product(org, "DEP", BOSA)
        product(organisation("other"), "DEP", BOSA)

        assertRefused("uq_deposit_product_code", UNIQUE_VIOLATION) { product(org, "DEP", FOSA) }
        listOf("ord", "", "1A", "A-B", "A".repeat(21)).forEach {
            assertRefused("chk_deposit_product_code", CHECK_VIOLATION) { product(org, it, BOSA) }
        }
        listOf("", "  ", "x".repeat(201)).forEach {
            assertRefused("chk_deposit_product_name", CHECK_VIOLATION) {
                product(org, "N", BOSA, name = it)
            }
        }
        listOf("BOSA" to "ORDINARY", "FOSA" to "MEMBER_DEPOSIT", "FOSA" to "CURRENT").forEach {
            assertRefused("chk_deposit_product_type", CHECK_VIOLATION) { product(org, "T", it) }
        }
        assertRefused("chk_deposit_product_currency", CHECK_VIOLATION) {
            product(org, "C", BOSA, currency = "kes")
        }
    }

    @Test
    fun `a version is of its product's own family and type`() {
        val org = organisation("family")
        val product = product(org, "DEP", BOSA)

        assertRefused("fk_deposit_product_version_product", FOREIGN_KEY_VIOLATION) {
            version(org, product, 1, Row(kind = FOSA, terms = SAVINGS))
        }
        assertRefused("fk_deposit_product_version_product", FOREIGN_KEY_VIOLATION) {
            version(organisation("foreign"), product, 1)
        }
        assertRefused("fk_deposit_product_version_mapping_set", FOREIGN_KEY_VIOLATION) {
            version(org, product, 1, Row(mappingSet = mappingSet(organisation("foreign"))))
        }
    }

    @Test
    fun `one version is pending per product, and windows never overlap`() {
        val org = organisation("windows")
        val product = product(org, "DEP", BOSA)
        val closed = Row(status = "SUPERSEDED", to = FIRST.plusDays(9))
        version(org, product, 1, closed)
        version(org, product, 2, Row(status = "APPROVED", from = FIRST.plusDays(10)))
        version(org, product, 3, Row(from = FIRST.plusDays(20)))

        assertRefused("uq_deposit_product_version_pending", UNIQUE_VIOLATION) {
            version(org, product, 4)
        }
        assertRefused("uq_deposit_product_version_number", UNIQUE_VIOLATION) {
            version(org, product, 1, Row(status = "REJECTED", reason = "No"))
        }
        assertRefused("ex_deposit_product_version_no_overlap", EXCLUSION_VIOLATION) {
            version(org, product, 4, Row(status = "APPROVED", from = FIRST.plusDays(20)))
        }
        version(org, product(org, "DEP2", BOSA), 1, Row(status = "APPROVED"))
    }

    @Test
    fun `the decision, the second person, the withdrawal and the reason are checked`() {
        val org = organisation("decision")
        val product = product(org, "DEP", BOSA)
        listOf(
            "second_actor" to Row(status = "REJECTED", decidedBy = proposer, reason = "No"),
            "self_approved" to Row(status = "APPROVED", decidedBy = proposer),
            "self_approved" to Row(status = "APPROVED", selfApproved = true),
            "withdrawn" to Row(status = "WITHDRAWN", decidedBy = approver),
            "decision" to Row(status = "PENDING", decidedBy = approver),
            "decision_reason" to Row(status = "REJECTED"),
            "decision_reason" to Row(status = "REJECTED", reason = "   "),
            "superseded_closed" to Row(status = "SUPERSEDED"),
            "window" to Row(status = "APPROVED", to = FIRST.minusDays(1)),
        ).forEach { (suffix, row) -> assertVersionRefused(suffix, org, product, row) }
        val own = Row(status = "APPROVED", decidedBy = proposer, selfApproved = true)
        version(org, product, 1, own)
    }

    @Test
    fun `each type states its own terms and no other's`() {
        val org = organisation("terms")
        val deposits = product(org, "DEP", BOSA)
        listOf(
            "interest_payment" to Terms(interestPayment = "MONTHLY"),
            "rate_tiers" to Terms(tiers = ONE_TIER, method = "WHOLE"),
            "minimum_balance" to Terms(minimumBalance = "1"),
            "access" to Terms(charges = "{\"monthly\": \"20\"}"),
            "dormancy" to Terms(dormancyMonths = 12),
            "early_interest" to Terms(earlyInterest = "50"),
        ).forEach { (suffix, terms) ->
            assertVersionRefused(suffix, org, deposits, Row(terms = terms))
        }

        val savings = product(org, "SAV", FOSA)
        listOf(
            "rate_tiers" to SAVINGS.copy(tiers = null),
            "rate_tiers" to SAVINGS.copy(interestPayment = "NONE"),
            "rate_tiers" to SAVINGS.copy(tiers = "[]"),
            "dormancy" to SAVINGS.copy(dormancyMonths = null),
            "dormancy" to SAVINGS.copy(dormancyMonths = 121),
            "charges" to SAVINGS.copy(charges = "{}"),
            "withdrawal_months" to SAVINGS.copy(withdrawalsFrom = 1, withdrawalsTo = 2),
            "withdrawal_limit" to SAVINGS.copy(withdrawalLimit = 0),
            "term" to SAVINGS.copy(termMin = 1, termMax = 2),
            "call_notice" to SAVINGS.copy(callNotice = 7),
        ).forEach { (suffix, terms) ->
            assertVersionRefused(suffix, org, savings, Row(kind = FOSA, terms = terms))
        }
        version(org, savings, 1, Row(kind = FOSA, terms = SAVINGS))

        val fixed = product(org, "FIX", FIXED)
        listOf(
            "interest_payment" to TERM.copy(interestPayment = "MONTHLY"),
            "term" to TERM.copy(termMax = 121),
            "term" to TERM.copy(termMin = 7, termMax = 6),
            "early_interest" to TERM.copy(earlyInterest = null),
            "early_interest" to TERM.copy(earlyInterest = "100.01"),
        ).forEach { (suffix, terms) ->
            assertVersionRefused(suffix, org, fixed, Row(kind = FIXED, terms = terms))
        }
        version(org, fixed, 1, Row(kind = FIXED, terms = TERM))
    }

    @Test
    fun `the application role rewrites no product, no term and deletes nothing`() {
        val org = organisation("grants")
        val product = product(org, "DEP", BOSA)
        val version = version(org, product, 1)

        assertPrivilegeRefused("a move of a product to the other family") {
            dsl
                .update(DEPOSIT_PRODUCT)
                .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, "FOSA")
                .where(DEPOSIT_PRODUCT.ID.eq(product))
                .execute()
        }
        assertPrivilegeRefused("a delete of a product") {
            dsl.deleteFrom(DEPOSIT_PRODUCT).where(DEPOSIT_PRODUCT.ID.eq(product)).execute()
        }
        assertPrivilegeRefused("an update of a term") {
            dsl
                .update(DEPOSIT_PRODUCT_VERSION)
                .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_INTEREST_BALANCE, BigDecimal.TEN)
                .where(DEPOSIT_PRODUCT_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("a delete of a version") {
            dsl
                .deleteFrom(DEPOSIT_PRODUCT_VERSION)
                .where(DEPOSIT_PRODUCT_VERSION.ID.eq(version))
                .execute()
        }
    }

    private fun assertVersionRefused(
        suffix: String,
        organisation: UUID,
        product: UUID,
        row: Row,
    ) {
        assertRefused("chk_deposit_product_version_$suffix", CHECK_VIOLATION) {
            version(organisation, product, 1, row)
        }
    }

    private fun organisation(label: String): UUID {
        val admin = tenants.createPlatformOperator("DP-SCHEMA-admin")
        return withRequestContext {
            tenants.createActiveOrganisation("DP-SCHEMA-$label", admin)
        }
    }

    /** The columns a test may vary; a decided status is decided by [decidedBy]. */
    private data class Row(
        val kind: Pair<String, String> = BOSA,
        val terms: Terms = Terms(),
        val status: String = "PENDING",
        val from: LocalDate = FIRST,
        val to: LocalDate? = null,
        val decidedBy: UUID? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
        val mappingSet: UUID? = null,
    )

    /** The terms a test may vary, a member deposit's unless it says otherwise. */
    private data class Terms(
        val interestPayment: String = "YEARLY",
        val tiers: String? = null,
        val method: String? = null,
        val minimumBalance: String = "0",
        val withdrawalLimit: Int? = null,
        val withdrawalsFrom: Int? = null,
        val withdrawalsTo: Int? = null,
        val charges: String? = null,
        val dormancyMonths: Int? = null,
        val termMin: Int? = null,
        val termMax: Int? = null,
        val callNotice: Int? = null,
        val earlyInterest: String? = null,
    )

    private fun product(
        organisation: UUID,
        code: String,
        kind: Pair<String, String>,
        name: String = "A product",
        currency: String = "KES",
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(DEPOSIT_PRODUCT)
            .set(DEPOSIT_PRODUCT.ORGANISATION_ID, organisation)
            .set(DEPOSIT_PRODUCT.CODE, code)
            .set(DEPOSIT_PRODUCT.NAME, name)
            .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, kind.first)
            .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, kind.second)
            .set(DEPOSIT_PRODUCT.CURRENCY_CODE, currency)
            .set(DEPOSIT_PRODUCT.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
            .returning(DEPOSIT_PRODUCT.ID)
            .fetchSingle()
            .id!!
    }

    private fun version(
        organisation: UUID,
        product: UUID,
        number: Int,
        row: Row = Row(),
    ): UUID {
        val terms = row.terms
        val mapping = row.mappingSet ?: mappingSet(organisation)
        val decidedBy = row.decidedBy ?: approver.takeIf { row.status != "PENDING" }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(DEPOSIT_PRODUCT_VERSION)
            .set(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID, organisation)
            .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_PRODUCT_VERSION.DEPOSIT_FAMILY, row.kind.first)
            .set(DEPOSIT_PRODUCT_VERSION.PRODUCT_TYPE, row.kind.second)
            .set(DEPOSIT_PRODUCT_VERSION.VERSION_NUMBER, number)
            .set(DEPOSIT_PRODUCT_VERSION.STATUS, row.status)
            .set(DEPOSIT_PRODUCT_VERSION.RATE_TIERS, terms.tiers?.let(JSONB::valueOf))
            .set(DEPOSIT_PRODUCT_VERSION.TIER_METHOD, terms.method)
            .set(DEPOSIT_PRODUCT_VERSION.DAY_COUNT, "ACTUAL_365")
            .set(DEPOSIT_PRODUCT_VERSION.INTEREST_PAYMENT, terms.interestPayment)
            .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_INTEREST_BALANCE, BigDecimal.ZERO)
            .set(DEPOSIT_PRODUCT_VERSION.MINIMUM_BALANCE, BigDecimal(terms.minimumBalance))
            .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWAL_LIMIT_COUNT, terms.withdrawalLimit)
            .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWALS_FROM, terms.withdrawalsFrom?.toShort())
            .set(DEPOSIT_PRODUCT_VERSION.WITHDRAWALS_TO, terms.withdrawalsTo?.toShort())
            .set(DEPOSIT_PRODUCT_VERSION.CHARGES, terms.charges?.let(JSONB::valueOf))
            .set(DEPOSIT_PRODUCT_VERSION.DORMANCY_MONTHS, terms.dormancyMonths)
            .set(DEPOSIT_PRODUCT_VERSION.TERM_MONTHS_MIN, terms.termMin)
            .set(DEPOSIT_PRODUCT_VERSION.TERM_MONTHS_MAX, terms.termMax)
            .set(DEPOSIT_PRODUCT_VERSION.CALL_NOTICE_DAYS, terms.callNotice)
            .set(
                DEPOSIT_PRODUCT_VERSION.EARLY_INTEREST_PERCENT,
                terms.earlyInterest?.let(::BigDecimal),
            ).set(DEPOSIT_PRODUCT_VERSION.MAPPING_SET_ID, mapping)
            .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_FROM, row.from)
            .set(DEPOSIT_PRODUCT_VERSION.EFFECTIVE_TO, row.to)
            .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_BY, proposer)
            .set(DEPOSIT_PRODUCT_VERSION.PROPOSED_AT, now)
            .set(DEPOSIT_PRODUCT_VERSION.DECIDED_BY, decidedBy)
            .set(DEPOSIT_PRODUCT_VERSION.DECIDED_AT, decidedBy?.let { now })
            .set(DEPOSIT_PRODUCT_VERSION.DECISION_REASON, row.reason)
            .set(DEPOSIT_PRODUCT_VERSION.SELF_APPROVED, row.selfApproved)
            .set(DEPOSIT_PRODUCT_VERSION.CREATED_AT, now)
            .set(DEPOSIT_PRODUCT_VERSION.UPDATED_AT, now)
            .returning(DEPOSIT_PRODUCT_VERSION.ID)
            .fetchSingle()
            .id!!
    }

    private fun mappingSet(organisation: UUID): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(GL_ACCOUNT_MAPPING_SET)
            .set(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID, organisation)
            .set(GL_ACCOUNT_MAPPING_SET.CODE, "DP-${uuidV7().toString().takeLast(8).uppercase()}")
            .set(GL_ACCOUNT_MAPPING_SET.NAME, "Deposit schema test")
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
        val BOSA = "BOSA" to "MEMBER_DEPOSIT"
        val FOSA = "FOSA" to "ORDINARY"
        val FIXED = "FOSA" to "FIXED"
        const val ONE_TIER = "[{\"from\": \"0\", \"rate\": \"3\"}]"
        val SAVINGS =
            Terms(
                interestPayment = "MONTHLY",
                tiers = ONE_TIER,
                method = "WHOLE",
                dormancyMonths = 12,
            )
        val TERM =
            Terms(
                interestPayment = "AT_MATURITY",
                tiers = ONE_TIER,
                method = "WHOLE",
                termMin = 3,
                termMax = 12,
                earlyInterest = "50",
            )
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val EXCLUSION_VIOLATION = "23P01"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
