package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.common.application.ConflictException

/** What the law does with savings nobody claims (#599, ADR 0068 N10). */
data class UnclaimedSavingsRule(
    /** The months without the member's activity after which they are presumed unclaimed. */
    val afterMonths: Long,
    /** The same for a fixed deposit that renewed itself; null when the law has no such rule. */
    val afterMonthsRenewingTerm: Long?,
    /** The days of notice before they go to [destination]. */
    val noticeDays: Long,
    /** `AUTHORITY` or `SOCIETY_RESERVE`. */
    val destination: String,
    /** Whether the general meeting has to agree first. */
    val needsGeneralMeeting: Boolean,
)

/**
 * When savings are unclaimed and what becomes of them, or null while the version states less than
 * the months, the notice and the destination: a half-stated rule opens no case.
 */
fun DepositsPolicy.unclaimedSavings(): UnclaimedSavingsRule? {
    val afterMonths = statedOrNull { unclaimedAfterMonths() }
    val noticeDays = statedOrNull { unclaimedNoticeDays() }
    val destination = statedOrNull { unclaimedDestination() }
    if (afterMonths == null || noticeDays == null || destination == null) return null
    return UnclaimedSavingsRule(
        afterMonths = afterMonths,
        afterMonthsRenewingTerm = statedOrNull { unclaimedAfterMonthsRenewingTerm() },
        noticeDays = noticeDays,
        destination = destination,
        needsGeneralMeeting = statedOrNull { unclaimedNeedsGeneralMeeting() } ?: false,
    )
}

/** What [read] answers, or null when the version in force does not state it. */
fun <T : Any> statedOrNull(read: () -> T): T? =
    try {
        read()
    } catch (refusal: ConflictException) {
        if (refusal.code != RegulatoryPolicyErrors.PARAMETER_MISSING) throw refusal
        null
    }
