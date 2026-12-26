package com.finaxis.platform.shares.application.account

import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.statedOrNull
import com.finaxis.platform.shares.domain.ShareAmounts
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The most of the share capital one member may hold (ADR 0064 S2), the pack's
 * `max_share_ownership_percent` of the capital after the movement. The minimum the by-laws ask of
 * every member is always allowed, or the first members of a new society could never pay it.
 */
@Component
class ShareOwnershipCap(
    private val regulations: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
) {
    /**
     * Refuses [added] to a member who holds [held] of [total] in all, both read under the lock of
     * the total, when it breaks the cap.
     */
    fun require(
        organisationId: UUID,
        held: BigDecimal,
        added: BigDecimal,
        total: BigDecimal,
        date: LocalDate,
    ) {
        val holding = held + added
        val minimum = bylaws.forTenant(organisationId, date).minimumShareCapital
        if (holding <= minimum.amount) return
        val percent = regulations.forTenant(organisationId, date).shares.maxShareOwnershipPercent()
        if (!ShareAmounts.withinCap(holding, total + added, percent)) {
            invalid(
                ShareAccountErrors.OWNERSHIP_CAP_EXCEEDED,
                "The member would hold more of the share capital than the law allows.",
            )
        }
    }

    /**
     * Answers, for a holding and the total, whether it is above the cap: for a report, which
     * refuses nothing. Null when the pack states no cap.
     */
    fun judge(
        organisationId: UUID,
        date: LocalDate,
    ): ((holding: BigDecimal, total: BigDecimal) -> Boolean)? {
        val percent =
            statedOrNull {
                regulations.forTenant(organisationId, date).shares.maxShareOwnershipPercent()
            } ?: return null
        val minimum =
            statedOrNull { bylaws.forTenant(organisationId, date).minimumShareCapital.amount }
                ?: BigDecimal.ZERO
        return { holding, total ->
            holding > minimum && !ShareAmounts.withinCap(holding, total, percent)
        }
    }
}
