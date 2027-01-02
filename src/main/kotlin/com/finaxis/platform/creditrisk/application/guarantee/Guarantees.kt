package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.creditrisk.application.AuditedRecord
import com.finaxis.platform.creditrisk.application.CreditRiskPage
import com.finaxis.platform.creditrisk.domain.GuaranteeMovementType
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.SecuredCredit
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What a guarantee says from the start and never changes. The string form holds no amount. */
data class GuaranteeTerms(
    val guarantorId: UUID,
    val borrowerId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val amount: BigDecimal,
    val releaseRule: GuaranteeReleaseRule,
    /** The guarantee whose place it takes, or null. */
    val replacesId: UUID? = null,
) {
    override fun toString(): String = "GuaranteeTerms(currencyCode=$currencyCode)"
}

/** Who proposed a change of guarantor, and who approved it. */
data class GuaranteeProposal(
    val proposedBy: UUID,
    val proposedAt: Instant,
    val approvedBy: UUID? = null,
    val approvedAt: Instant? = null,
    val selfApproved: Boolean = false,
)

/** What a guarantee stands for today. The string form holds no amount. */
data class GuaranteeExposure(
    /** The principal that was owed when it became active; null while it holds nothing. */
    val securedPrincipal: BigDecimal?,
    /** What the guarantor stands for now. */
    val amount: BigDecimal,
    /** What of that no hold covers (#627). */
    val shortfall: BigDecimal,
) {
    override fun toString(): String = "GuaranteeExposure()"
}

/** A member who stands for the loan of another (#625, ADR 0070 N2). */
data class Guarantee(
    override val id: UUID,
    val credit: SecuredCredit,
    val terms: GuaranteeTerms,
    val status: GuaranteeStatus,
    /** The guarantor's consent, kept by `member`; null only for one from the old books. */
    val acknowledgementId: UUID?,
    val exposure: GuaranteeExposure,
    val activatedOn: LocalDate?,
    val endedOn: LocalDate?,
    val proposal: GuaranteeProposal?,
    val createdAt: Instant,
    val rowVersion: Long,
) : AuditedRecord {
    override val organisationId: UUID get() = credit.organisationId

    override val resourceType: String get() = "guarantee"

    override fun auditFacts(): Map<String, Any> =
        buildMap {
            put("guarantorMemberId", terms.guarantorId.toString())
            put("borrowerMemberId", terms.borrowerId.toString())
            credit.applicationId?.let { put("loanApplicationId", it.toString()) }
            credit.loanId?.let { put("loanAccountId", it.toString()) }
            terms.replacesId?.let { put("replacesGuaranteeId", it.toString()) }
            put("status", status.name)
        }
}

/** What a guarantee holds of one account of the guarantor. The string form holds no amount. */
data class GuaranteeLien(
    val guaranteeId: UUID,
    val depositAccountId: UUID,
    val amount: BigDecimal,
) {
    /** What `deposits` knows the hold by. */
    val reference: String get() = "$guaranteeId:$depositAccountId"

    override fun toString(): String = "GuaranteeLien(depositAccountId=$depositAccountId)"
}

/** One change of what a guarantee stands for. The string form holds no amount. */
data class GuaranteeMovement(
    val type: GuaranteeMovementType,
    /** Above zero when it stands for more, below when for less. */
    val amount: BigDecimal,
    val exposureAfter: BigDecimal,
    val valueDate: LocalDate,
) {
    override fun toString(): String = "GuaranteeMovement(type=$type)"
}

/** Which guarantees a list shows. */
data class GuaranteeFilter(
    val guarantorId: UUID? = null,
    val borrowerId: UUID? = null,
    val applicationId: UUID? = null,
    val loanId: UUID? = null,
    val status: GuaranteeStatus? = null,
)

/** The guarantees, always within one tenant. Nothing here checks a permission. */
interface GuaranteeStore {
    /**
     * Writes a requested guarantee.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the guarantor already stands for
     *   the loan, or another one already takes the place of the same guarantee
     */
    fun insert(
        id: UUID,
        credit: SecuredCredit,
        terms: GuaranteeTerms,
        acknowledgementId: UUID,
        actorId: UUID,
    ): Guarantee

    /** The guarantee [id], locked when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): Guarantee?

    /** The live guarantees of [credit], by its application or its loan, in the order of ids. */
    fun liveOf(
        credit: SecuredCredit,
        forUpdate: Boolean = false,
    ): List<Guarantee>

    /** The live guarantees that one of [guarantorIds] gave, in the order of ids. */
    fun liveBy(
        organisationId: UUID,
        guarantorIds: Set<UUID>,
    ): List<Guarantee>

    /** A page of guarantees, the newest first; [branches] restricts it when not null. */
    fun list(
        organisationId: UUID,
        filter: GuaranteeFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): CreditRiskPage<Guarantee>

    /** Writes what [changed], a locked guarantee, is now, and answers it as stored. */
    fun update(
        changed: Guarantee,
        actorId: UUID,
    ): Guarantee
}

/** What guarantees hold and how they changed (`GuaranteeHolds` writes it). */
interface GuaranteeMoneyStore {
    /** What [guarantee] holds, by account; an account it freed stays, at zero. */
    fun liens(guarantee: Guarantee): List<GuaranteeLien>

    /** How [guarantee] changed, the oldest first. */
    fun movements(guarantee: Guarantee): List<GuaranteeMovement>

    /** Writes what a guarantee holds of an account: a new row, or the new amount of the one. */
    fun saveLien(
        organisationId: UUID,
        lien: GuaranteeLien,
        actorId: UUID,
    )

    /** Appends one [movement] of [guarantee]. */
    fun append(
        guarantee: Guarantee,
        movement: GuaranteeMovement,
        actorId: UUID,
    )
}
