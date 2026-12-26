package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.DividendBasis
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendEligibility
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** How the by-laws in force share a dividend out (ADR 0064 S21). */
data class DividendTerms(
    val basis: DividendBasis,
    val eligibility: DividendEligibility,
    val bylawVersionId: UUID,
)

/** The rate the general meeting resolved for one product, a percentage of the amount paid. */
data class DividendRate(
    val shareProductId: UUID,
    val ratePercent: BigDecimal,
)

/** What the approval of a dividend fixes for its posting. */
data class DividendApprovalTerms(
    val taxPercent: BigDecimal,
    val packVersionId: UUID,
    val deductsShareArrears: Boolean,
)

/** Who decided a dividend, on what grounds, and how it ended; null is not yet. */
data class DividendDecision(
    val regulatorApprovalReference: String? = null,
    /** The stored statement of the society's capital. */
    val capitalEvidenceDocumentId: UUID? = null,
    val submittedBy: UUID? = null,
    val submittedAt: Instant? = null,
    /** Why a checker sent it back, while it is a draft again. */
    val returnReason: String? = null,
    val approvedBy: UUID? = null,
    val approvedAt: Instant? = null,
    val selfApproved: Boolean = false,
    /** Set by the approval. */
    val terms: DividendApprovalTerms? = null,
    val reversedBy: UUID? = null,
    val reversedAt: Instant? = null,
    val reversalReason: String? = null,
)

/** A dividend paid out of one surplus appropriation. */
data class DividendDeclaration(
    val id: UUID,
    val organisationId: UUID,
    val appropriationId: UUID,
    val status: DividendDeclarationStatus,
    val terms: DividendTerms,
    /** The last run asked for. */
    val requestedRun: Int,
    /** The run whose allocations count; zero before the first is done. */
    val computationRun: Int,
    /** What the counting run comes to; null before the first is done. */
    val totalDeclared: BigDecimal?,
    val createdBy: UUID,
    val createdAt: Instant,
    val rowVersion: Long,
    val decision: DividendDecision = DividendDecision(),
) {
    /** Whether [actorId] declared or submitted it, whom a tenant may refuse as its checker. */
    fun madeBy(actorId: UUID): Boolean = actorId == createdBy || actorId == decision.submittedBy

    /** Whether the figures wait for a run that is not done. */
    val computing: Boolean
        get() = status == DividendDeclarationStatus.DRAFT && computationRun < requestedRun
}

/** Persistence port of `dividend_declaration` and its rates (`V106`); scoped to one tenant. */
interface DividendDeclarationStore {
    /**
     * Inserts a DRAFT that asks for its first run. A second live declaration of one appropriation
     * raises a [org.springframework.dao.DuplicateKeyException].
     */
    fun insert(
        organisationId: UUID,
        appropriationId: UUID,
        terms: DividendTerms,
        actorId: UUID,
    ): DividendDeclaration

    /** The declaration [id], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): DividendDeclaration?

    /** A page of declarations, newest first. */
    fun page(
        organisationId: UUID,
        status: DividendDeclarationStatus?,
        page: Int,
        size: Int,
    ): SharePage<DividendDeclaration>

    /** The rates of [declarationIds], each in product id order. */
    fun rates(
        organisationId: UUID,
        declarationIds: Set<UUID>,
    ): Map<UUID, List<DividendRate>>

    /** Makes [rates] the whole set of a locked draft. */
    fun replaceRates(
        declaration: DividendDeclaration,
        rates: List<DividendRate>,
        actorId: UUID,
    )

    /** Asks for the next run of a locked draft under [terms], and returns it. */
    fun requestRun(
        declaration: DividendDeclaration,
        terms: DividendTerms,
        actorId: UUID,
    ): DividendDeclaration

    /** Cancels a locked draft, and returns it. */
    fun cancel(
        declaration: DividendDeclaration,
        actorId: UUID,
    ): DividendDeclaration
}
