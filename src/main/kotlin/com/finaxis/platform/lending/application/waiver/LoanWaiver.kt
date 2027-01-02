package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.DecidedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LoanWaiverKind
import java.math.BigDecimal
import java.util.UUID

/** What somebody asks to waive of a loan. */
data class WaiverTerms(
    val kind: LoanWaiverKind,
    val amount: BigDecimal,
    val reason: String,
) {
    override fun toString(): String = "WaiverTerms(kind=$kind)"
}

/** The loan that a waiver is about. */
data class WaivedLoan(
    val id: UUID,
    val loanNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    /** What its security stands for. */
    val credit: SecuredCredit,
)

/** A request to waive part of a loan, and the decision (`loan_adjustment`). */
data class LoanWaiver(
    override val id: UUID,
    override val organisationId: UUID,
    val loan: WaivedLoan,
    val terms: WaiverTerms,
    override val decision: Decision,
    /** What took it off the loan; exactly for an approved one. */
    val movementId: UUID?,
    val rowVersion: Long,
) : DecidedRecord {
    override val resourceType = "LOAN_WAIVER"

    override fun auditFacts(): Map<String, Any> =
        buildMap {
            put("loanAccountId", loan.id.toString())
            put("kind", terms.kind.name)
            movementId?.let { put("movementId", it.toString()) }
        }

    override fun toString(): String = "LoanWaiver(id=$id, kind=${terms.kind})"
}

/** Which waivers a list shows; a null leaves the choice open. */
data class WaiverFilter(
    val loanId: UUID? = null,
    val status: DecisionStatus? = null,
)

/** How a waiver ends: with the movement that an approval made, or the reason of a rejection. */
data class WaiverOutcome(
    val status: DecisionStatus,
    val actorId: UUID,
    val movementId: UUID? = null,
    val reason: String? = null,
) {
    override fun toString(): String = "WaiverOutcome(status=$status)"
}

/** `loan_adjustment` (`V145`), always within one tenant. */
interface LoanWaiverStore {
    /** Inserts a `PENDING` one. A second of its kind for the loan fails with a duplicate key. */
    fun insert(
        organisationId: UUID,
        loanId: UUID,
        terms: WaiverTerms,
        proposedBy: UUID,
    ): LoanWaiver

    /** The waiver [id], locked when [forUpdate] is set. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): LoanWaiver?

    /** A page, the newest first, of the loans of [branches], or of all when that is null. */
    fun list(
        organisationId: UUID,
        filter: WaiverFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanWaiver>

    /** Ends a `PENDING` one; false when it no longer waits. */
    fun decide(
        waiver: LoanWaiver,
        outcome: WaiverOutcome,
    ): Boolean
}

/** The stable refusal codes of waivers (#614); a detail echoes no value or id. */
object LoanWaiverErrors {
    /** The amount is more than can be waived of that part of the loan now (409). */
    const val EXCEEDS_WAIVABLE = "lending.waiver_exceeds_waivable"

    /** The approver borrowed the loan, signs for the borrower or is related to them (403). */
    const val DECIDER_IS_INTERESTED = "lending.waiver_decider_is_interested"

    /** The amount is above the approver's own limit, or they have none (403). */
    const val AUTHORITY_LIMIT = "lending.waiver_authority_limit"
}
