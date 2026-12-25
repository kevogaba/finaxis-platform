package com.finaxis.platform.member

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Posts the entrance fee of an admission (ADR 0062 P5). While no bean implements it, a member whose
 * by-laws charge a fee above zero cannot be admitted. #544 provides the accounting one.
 */
interface MemberAdmissionFee {
    /**
     * Posts [admission]'s fee in the caller's transaction, which it requires (`MANDATORY`
     * propagation), so the admission and its journal commit or roll back together.
     */
    fun post(admission: AdmissionFeeDue): AdmissionFeeReceipt
}

/**
 * The fee one admission charges: the amount of the by-laws the application was submitted under.
 * [mappingSetId] is the account-role mapping set to resolve with, or null when none is chosen.
 */
data class AdmissionFeeDue(
    val organisationId: UUID,
    val memberId: UUID,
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
