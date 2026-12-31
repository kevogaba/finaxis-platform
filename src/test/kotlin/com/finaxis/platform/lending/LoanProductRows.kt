package com.finaxis.platform.lending

import com.finaxis.platform.jooq.tables.records.LoanChargeRecord
import com.finaxis.platform.jooq.tables.records.LoanProductRecord
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_CHARGE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import org.jooq.DSLContext
import org.jooq.JSONB
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Writes the rows of a loan product, for a test about the rows rather than the services. */
internal class LoanProductRows(
    private val dsl: DSLContext,
) {
    /** What a version refers to beside its product. */
    data class References(
        val mappingSet: UUID,
        val policy: UUID,
    )

    /** A product of [organisation]. */
    fun product(
        organisation: UUID,
        change: LoanProductRecord.() -> Unit = {},
    ): LoanProductRecord =
        dsl.newRecord(LOAN_PRODUCT).apply {
            organisationId = organisation
            code = "DEVELOPMENT"
            name = "Development"
            currencyCode = "KES"
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    /** A `PENDING` version of [product] that [proposer] proposed, from [start]. */
    fun version(
        product: LoanProductRecord,
        references: References,
        proposer: UUID,
        start: LocalDate,
        change: LoanProductVersionRecord.() -> Unit = {},
    ): LoanProductVersionRecord =
        dsl.newRecord(LOAN_PRODUCT_VERSION).apply {
            organisationId = product.organisationId
            loanProductId = product.id
            versionNumber = 1
            status = "PENDING"
            state()
            mappingSetId = references.mappingSet
            approvalPolicyId = references.policy
            effectiveFrom = start
            proposedBy = proposer
            proposedAt = OffsetDateTime.now()
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    /** A charge of [version]. */
    fun charge(
        version: LoanProductVersionRecord,
        change: LoanChargeRecord.() -> Unit = {},
    ): LoanChargeRecord =
        dsl.newRecord(LOAN_CHARGE).apply {
            organisationId = version.organisationId
            loanProductVersionId = version.id
            code = "FEE"
            name = "Fee"
            basis = "PERCENT"
            value = BigDecimal.ONE
            timing = "DEDUCTED"
            role = "FEES"
            createdAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun LoanProductVersionRecord.state() {
        interestMethod = "REDUCING_ANNUITY"
        annualRate = BigDecimal(ANNUAL_RATE)
        lateInterest = "ACTUAL_BALANCE"
        dayCount = "ACTUAL_365"
        frequency = "MONTHLY"
        instalmentsMin = 1
        instalmentsMax = 12
        amountMin = BigDecimal.ONE
        amountMax = BigDecimal.TEN
        principalGrace = 0
        interestGrace = 0
        firstInstalmentDays = 0
        roundingStep = BigDecimal.ONE
        route = arrayOf("APPRAISAL")
        appraisalRules = JSONB.valueOf("[]")
        security = JSONB.valueOf("[]")
        allocationOrder = arrayOf("PENALTY", "FEE", "INTEREST", "PRINCIPAL")
        prepaymentMode = "REDUCE_TERM"
        acceptanceMethods = arrayOf("SIGNED_AGREEMENT")
        offerDays = 30
        topUpAllowed = false
        tranchesAllowed = false
    }

    private companion object {
        const val ANNUAL_RATE = 12
    }
}
