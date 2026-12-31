package com.finaxis.platform.lending.application.product

import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.CreatedRecord
import com.finaxis.platform.lending.application.DecidedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LoanTerms
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A loan product (`loan_product`); nothing about it ever changes. */
data class LoanProduct(
    override val id: UUID,
    override val organisationId: UUID,
    val code: String,
    val name: String,
    val currencyCode: String,
) : CreatedRecord {
    override val resourceType = "LOAN_PRODUCT"

    override fun auditFacts(): Map<String, Any> =
        mapOf("productCode" to code, "currencyCode" to currencyCode)
}

/** A product with the version of its terms that applies on a day and the one that waits. */
data class LoanProductOverview(
    val product: LoanProduct,
    val versionInForceId: UUID?,
    val pendingVersionId: UUID?,
)

/** One version of the terms of a product (`loan_product_version` and its `loan_charge` rows). */
data class LoanProductVersion(
    override val id: UUID,
    override val organisationId: UUID,
    val productId: UUID,
    val versionNumber: Int,
    val currencyCode: String,
    val terms: LoanTerms,
    val effectiveTo: LocalDate?,
    override val decision: Decision,
    val rowVersion: Long,
) : DecidedRecord {
    override val resourceType = "LOAN_PRODUCT_VERSION"

    override fun auditFacts(): Map<String, Any> =
        mapOf(
            "productId" to productId.toString(),
            "versionNumber" to versionNumber,
            "effectiveFrom" to terms.effectiveFrom.toString(),
            "chargeCount" to terms.charges.size,
        )
}

/** `loan_product`, always within one tenant. */
interface LoanProductStore {
    /** Inserts a product; a code in use fails with a `DuplicateKeyException`. */
    fun insert(
        organisationId: UUID,
        command: CreateLoanProductCommand,
        currencyCode: String,
        actorId: UUID,
    ): LoanProduct

    /** One product, or null when the tenant has none of [id]. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanProduct?

    /** Those of the tenant's products that have one of [codes], by code. */
    fun findByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, LoanProduct>

    /** One product with its versions of note on [date]; with no date none is in force. */
    fun overview(
        organisationId: UUID,
        id: UUID,
        date: LocalDate?,
    ): LoanProductOverview?

    /** A page of products by code. */
    fun list(
        organisationId: UUID,
        date: LocalDate?,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductOverview>
}

/** `loan_product_version` and `loan_charge`, always within one tenant. */
interface LoanProductVersionStore {
    /**
     * Inserts the next version of [product] as `PENDING`. A second pending one fails with a
     * `DuplicateKeyException`.
     */
    fun insert(
        product: LoanProduct,
        terms: LoanTerms,
        proposedBy: UUID,
    ): LoanProductVersion

    /** One version of any status, locked `FOR UPDATE` when asked. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): LoanProductVersion?

    /** The open approved version of a product, which the next one supersedes. */
    fun approved(
        organisationId: UUID,
        productId: UUID,
        forUpdate: Boolean,
    ): LoanProductVersion?

    /** The version of a product that applies on [date], open or already superseded. */
    fun inForce(
        organisationId: UUID,
        productId: UUID,
        date: LocalDate,
    ): LoanProductVersion?

    /** Moves a `PENDING` version to [to]; false when it was not pending. */
    fun decide(
        version: LoanProductVersion,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Closes an approved version on [effectiveTo]; false when it was not approved. */
    fun supersede(
        version: LoanProductVersion,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean

    /** A page of a product's versions, the newest first. */
    fun list(
        organisationId: UUID,
        productId: UUID,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductVersion>
}

/** The two stores a version is written with. */
@Component
class LoanProductStores(
    val products: LoanProductStore,
    val versions: LoanProductVersionStore,
)
