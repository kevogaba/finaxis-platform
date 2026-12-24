package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.StandingReason
import java.time.LocalDate
import java.util.UUID

/** How a joint, group or company member's mandate stands; the signatories have their own read. */
data class MemberMandateSummaryResponse(
    val mandateRule: MandateRule?,
    val requiredSignatories: Int?,
    val countedSignatories: Int,
    val mandateSatisfied: Boolean,
)

/** A member's standing on the current business date. */
data class MemberStandingResponse(
    val memberId: UUID,
    val status: MemberStandingStatus,
    val kycCurrent: Boolean,
    val kycDueOn: LocalDate?,
    val restrictions: List<StandingReason>,
    val mandate: MemberMandateSummaryResponse?,
)

/** The read answer of this standing, reasons in catalogue order. */
fun MemberStanding.toResponse() =
    MemberStandingResponse(
        memberId = memberId,
        status = status,
        kycCurrent = kycCurrent,
        kycDueOn = kycDueOn,
        restrictions = restrictions.sorted(),
        mandate =
            mandate?.let { summary ->
                MemberMandateSummaryResponse(
                    mandateRule = summary.rule,
                    requiredSignatories = summary.rule?.let { summary.requiredSignatories },
                    countedSignatories = summary.signatoryMemberIds.size,
                    mandateSatisfied = summary.satisfied,
                )
            },
    )
