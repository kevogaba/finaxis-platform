package com.finaxis.platform.shares.application.product

import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareRefundRule
import com.finaxis.platform.shares.domain.ShareVersionStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What never changes about a share product. */
data class ShareProduct(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val shareClass: ShareClass,
    val currencyCode: String,
    val createdAt: Instant,
    val rowVersion: Long,
)

/** What a product is stored with; the id and timestamps are the database's. */
data class NewShareProduct(
    val organisationId: UUID,
    val code: String,
    val name: String,
    val shareClass: ShareClass,
    val currencyCode: String,
    val createdBy: UUID,
)

/** The terms a version states, from [effectiveFrom] until a successor starts. */
data class ShareTerms(
    val effectiveFrom: LocalDate,
    val parValue: BigDecimal,
    val minimumPaid: BigDecimal,
    val transferable: Boolean,
    val refundRule: ShareRefundRule,
    val seizableOnDefault: Boolean,
    val mappingSetId: UUID,
    val regulatorApprovalReference: String?,
)

/** One version of a product's terms and its decision. */
data class ShareProductVersion(
    val id: UUID,
    val organisationId: UUID,
    val shareProductId: UUID,
    val currencyCode: String,
    val versionNumber: Int,
    val status: ShareVersionStatus,
    val terms: ShareTerms,
    val effectiveTo: LocalDate?,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** One zero-based page and the total of all matches. */
data class SharePage<T>(
    val items: List<T>,
    val totalItems: Long,
)

/** Persistence port of `share_product` (`V101`); every method is scoped to one tenant. */
interface ShareProductStore {
    /** Inserts a product. */
    fun insert(product: NewShareProduct): ShareProduct

    /** The product [id] of the tenant, locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): ShareProduct?

    /** The tenant's products with one of [codes], by code. */
    fun findByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, ShareProduct>

    /** A page of the tenant's products by code. */
    fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareProduct>
}

/**
 * Persistence port of `share_product_version` (`V101`). Every method is scoped to one tenant; the
 * guarded writes answer false when the row left the state they move it from.
 *
 * `ex_share_product_version_no_overlap` is not deferrable, so an approval supersedes the
 * predecessor before it approves the successor.
 */
interface ShareProductVersionStore {
    /** Inserts the next PENDING version of [product]; the caller holds the product's lock. */
    fun insert(
        product: ShareProduct,
        terms: ShareTerms,
        proposedBy: UUID,
    ): ShareProductVersion

    /** The version [id] of the tenant, locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): ShareProductVersion?

    /** The product's `APPROVED` version, locked `FOR UPDATE` when [forUpdate], or null. */
    fun approved(
        organisationId: UUID,
        productId: UUID,
        forUpdate: Boolean,
    ): ShareProductVersion?

    /**
     * The version of each of [productIds] whose window holds [date], by product; a product with
     * none is absent. A superseded version still governs its own window.
     */
    fun inForce(
        organisationId: UUID,
        productIds: Set<UUID>,
        date: LocalDate,
    ): Map<UUID, ShareProductVersion>

    /**
     * The version that governed [date] as it stood at [moment], so without any approved later;
     * null when none did.
     */
    fun inForceWhen(
        product: ShareProduct,
        date: LocalDate,
        moment: Instant,
    ): ShareProductVersion?

    /** Moves a PENDING version to [to], recording [actorId] and [reason]. */
    fun decide(
        organisationId: UUID,
        id: UUID,
        to: ShareVersionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Closes an APPROVED version as SUPERSEDED on [effectiveTo]. */
    fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean

    /** A page of the product's versions, highest number first. */
    fun list(
        organisationId: UUID,
        productId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareProductVersion>
}
