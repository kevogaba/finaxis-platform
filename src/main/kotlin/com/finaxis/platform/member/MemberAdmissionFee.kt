package com.finaxis.platform.member

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Posts the entrance fee of an admission (ADR 0062 P5, #544). */
interface MemberAdmissionFee {
    /**
     * Posts [admission]'s fee in the caller's transaction, which it requires (`MANDATORY`
     * propagation), so the admission and its journal commit or roll back together.
     */
    fun post(admission: AdmissionFeeDue): AdmissionFeeReceipt

    /**
     * Whether a fee posted on [date] through [mappingSetId] takes its money out of the account
     * receipts put it in, so that it has to be received there first (#583, ADR 0067 M16).
     */
    fun takesFromReceipts(
        organisationId: UUID,
        mappingSetId: UUID?,
        date: LocalDate,
    ): Boolean
}

/**
 * The fee one admission charges: the amount of the by-laws the application was submitted under.
 * [memberNumber] is the number the admission gives, named in the journal. [mappingSetId] is the
 * account-role mapping set to resolve with, or null when none is chosen.
 */
data class AdmissionFeeDue(
    val organisationId: UUID,
    val memberId: UUID,
    val memberNumber: String,
    val homeBranchId: UUID,
    val actorId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val admittedOn: LocalDate,
    val mappingSetId: UUID? = null,
)

/** What the posting of a fee produced; [replayed] when it had been posted before. */
data class AdmissionFeeReceipt(
    val postingRequestId: UUID,
    val journalEntryId: UUID,
    val journalReference: String,
    val replayed: Boolean,
)
