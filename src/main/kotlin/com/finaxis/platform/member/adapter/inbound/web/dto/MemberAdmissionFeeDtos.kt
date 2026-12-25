package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.member.application.query.AdmissionFeeState
import com.finaxis.platform.member.application.query.AdmissionFeeWarning
import com.finaxis.platform.member.application.query.MemberAdmissionFeeView
import java.util.UUID

/** The journal an admission posted; reading it needs `journal.view`. */
data class AdmissionFeeJournalResponse(
    val id: UUID,
    val reference: String,
)

/** A member's entrance fee. */
data class MemberAdmissionFeeResponse(
    val state: AdmissionFeeState,
    val amount: String?,
    val currencyCode: String?,
    val bylawVersionNumber: Int?,
    val paymentReferenceRecorded: Boolean,
    val problems: List<String>,
    val warnings: List<AdmissionFeeWarning>,
    val otherMembersWithReference: Int,
    val journal: AdmissionFeeJournalResponse?,
)

/** The read answer of this fee. */
fun MemberAdmissionFeeView.toResponse() =
    MemberAdmissionFeeResponse(
        state = state,
        amount = amount?.toPlainString(),
        currencyCode = currencyCode,
        bylawVersionNumber = bylawVersionNumber,
        paymentReferenceRecorded = paymentReferenceRecorded,
        problems = problems,
        warnings = warnings,
        otherMembersWithReference = otherMembersWithReference,
        journal = journal?.let { AdmissionFeeJournalResponse(it.id, it.reference) },
    )
