package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.lending.LoanProductFixture.Society
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.PolicyStage
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that takes loan applications (#608): what [LoanProductFixture] gives it, a data key, a
 * product whose terms are in force and an officer who writes applications down.
 */
internal class LoanApplicationFixture(
    private val context: ApplicationContext,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    val products = LoanProductFixture(context, dsl, database)
    val lending = products.lending
    private val rows = LoanProductRows(dsl)

    /** A society, the product members ask for and who writes that down. */
    data class Office(
        val society: Society,
        val product: UUID,
        val version: UUID,
        val captor: UUID,
    ) {
        val tenant get() = society.tenant
    }

    /**
     * An office whose policy has [stages], under a pack that also says [law]; [change] alters the
     * product's terms.
     */
    fun office(
        stages: List<PolicyStage> = listOf(LoanProductFixture.BOARD),
        law: Map<String, String> = emptyMap(),
        change: LoanProductVersionRecord.() -> Unit = {},
    ): Office {
        val society = products.society(law)
        val tenant = society.tenant
        context
            .getBean(TenantDataKeyService::class.java)
            .createInitialKey(tenant.id, SystemActor.ID)
        val product = rows.product(tenant.id)
        val policy =
            if (stages == listOf(LoanProductFixture.BOARD)) {
                society.policy
            } else {
                products.approvedPolicy(tenant, tenant.today, "OWN", stages)
            }
        val references = LoanProductRows.References(society.mappingSet, policy)
        val version =
            rows.version(product, references, tenant.maker, tenant.today) {
                amountMin = BigDecimal("1000")
                amountMax = BigDecimal("500000")
                status = "APPROVED"
                decidedBy = tenant.checker
                decidedAt = OffsetDateTime.now()
                change()
            }
        return Office(society, product.id!!, version.id!!, captor(tenant.id))
    }

    /** Somebody who may write applications down at every branch. */
    fun captor(organisation: UUID): UUID =
        lending.officer(organisation, LendingPermissions.APPLICATION_CAPTURE)

    companion object {
        /** What a complete application says. */
        val ANSWERS: Map<String, Any?> =
            mapOf(
                "amount" to "50000.00",
                "instalments" to 12,
                "purpose" to "A dairy cow",
                "economic_sector" to "AGRICULTURE",
                "insider_declared" to false,
                "credit_consent" to true,
                "finances" to
                    mapOf(
                        "marital_status" to "MARRIED",
                        "dependants" to 3,
                        "monthly_income" to "80000.00",
                        "monthly_deductions" to "12000.00",
                        "monthly_expenses" to "30000.00",
                        "assets_value" to "900000.00",
                        "other_loans" to
                            listOf(
                                mapOf(
                                    "lender" to "Village bank",
                                    "outstanding" to "20000.00",
                                    "monthly_instalment" to "2500.00",
                                ),
                            ),
                    ),
            )
    }
}
