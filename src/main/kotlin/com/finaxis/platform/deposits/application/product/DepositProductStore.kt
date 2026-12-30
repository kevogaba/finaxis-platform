package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.DepositVersionStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What never changes about a deposit product. */
data class DepositProduct(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val family: DepositFamily,
    val type: DepositProductType,
    val currencyCode: String,
    val createdAt: Instant,
    val rowVersion: Long,
)

/** What a product is stored with; the id and timestamps are the database's. */
data class NewDepositProduct(
    val organisationId: UUID,
    val code: String,
    val name: String,
    val family: DepositFamily,
    val type: DepositProductType,
    val currencyCode: String,
    val createdBy: UUID,
)

/** One version of a product's terms and its decision. */
data class DepositProductVersion(
    val id: UUID,
    val organisationId: UUID,
    val depositProductId: UUID,
    val family: DepositFamily,
    val type: DepositProductType,
    val currencyCode: String,
    val versionNumber: Int,
    val status: DepositVersionStatus,
    val terms: DepositTerms,
    val effectiveTo: LocalDate?,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The terms of a product in force on a date, and since when it has had any. */
data class ProductInForce(
    val version: DepositProductVersion,
    val productName: String,
    val firstTermsFrom: LocalDate,
)

/** One zero-based page and the total of all matches. */
data class DepositPage<T>(
    val items: List<T>,
    val totalItems: Long,
)

/**
 * A tenant and one of its two families: what every read of a product is scoped to, so an id of the
 * other family is as unknown as another tenant's (ADR 0068 D4).
 */
data class FamilyScope(
    val organisationId: UUID,
    val family: DepositFamily,
)

/** Persistence port of `deposit_product` (`V126`). */
interface DepositProductStore {
    /** Inserts a product. */
    fun insert(product: NewDepositProduct): DepositProduct

    /** The product [id] in [scope], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean = false,
    ): DepositProduct?

    /** The products in [scope] that have one of [codes], by code. */
    fun findByCode(
        scope: FamilyScope,
        codes: Set<String>,
    ): Map<String, DepositProduct>

    /** A page of the products in [scope] by code. */
    fun list(
        scope: FamilyScope,
        page: Int,
        size: Int,
    ): DepositPage<DepositProduct>
}

/**
 * Persistence port of `deposit_product_version` (`V126`). The guarded writes answer false when the
 * row left the state they move it from.
 *
 * `ex_deposit_product_version_no_overlap` is not deferrable, so an approval supersedes the
 * predecessor before it approves the successor.
 */
interface DepositProductVersionStore {
    /** Inserts the next PENDING version of [product]; the caller holds the product's lock. */
    fun insert(
        product: DepositProduct,
        terms: DepositTerms,
        proposedBy: UUID,
    ): DepositProductVersion

    /** The version [id] in [scope], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean = false,
    ): DepositProductVersion?

    /** The product's `APPROVED` version, locked `FOR UPDATE` when [forUpdate], or null. */
    fun approved(
        scope: FamilyScope,
        productId: UUID,
        forUpdate: Boolean,
    ): DepositProductVersion?

    /** The terms of the product that govern [date], or null. */
    fun inForce(
        scope: FamilyScope,
        productId: UUID,
        date: LocalDate,
    ): DepositProductVersion?

    /** The products of both families whose terms are in force on [date], the oldest first. */
    fun allInForce(
        organisationId: UUID,
        date: LocalDate,
    ): List<ProductInForce>

    /** Moves the PENDING [version] to [to], recording [actorId] and [reason]. */
    fun decide(
        version: DepositProductVersion,
        to: DepositVersionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Closes the APPROVED [version] as SUPERSEDED on [effectiveTo]. */
    fun supersede(
        version: DepositProductVersion,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean

    /** A page of the product's versions, highest number first. */
    fun list(
        scope: FamilyScope,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositProductVersion>
}
