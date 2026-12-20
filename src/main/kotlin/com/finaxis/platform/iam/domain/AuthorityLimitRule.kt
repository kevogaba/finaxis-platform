package com.finaxis.platform.iam.domain

import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import java.math.BigDecimal

/**
 * The pure amount-authority resolution (ADR 0060 Q11, decisions C and D of #508).
 *
 * A user limit in force replaces every role limit: a person's own limit is the answer for that
 * person. Otherwise the HIGHEST of the role limits that apply to the act's scope governs, not the
 * stricter one (Q11 option A; the lowest-limit option was rejected, and flipping open question O1
 * is a change to this object and its tests only). With no applicable limit the answer is
 * [AuthorityLimitOutcome.NONE_CONFIGURED].
 *
 * Amounts are compared with [BigDecimal.compareTo], so scale never matters: `100` and
 * `100.000000` are the same limit. Equal to the limit is within, and a zero limit admits only a
 * zero amount. The rule reads no clock, store or currency: the caller has already chosen the
 * limits in force and the functional amount.
 *
 * Limits are non-negative by the schema's `chk_authority_limit_amount` CHECK, so the rule does not
 * re-check a limit's sign. Only the act's amount, which no schema constrains, is refused below
 * zero.
 */
object AuthorityLimitRule {
    /**
     * Judges [amount] against [userLimit] when it is set, else against the highest of
     * [roleLimits], else reports that none is configured. Refused with [IllegalArgumentException]
     * for a negative [amount]: a negative amount is a caller's programming error, never an act.
     */
    fun resolve(
        amount: BigDecimal,
        userLimit: BigDecimal?,
        roleLimits: Collection<BigDecimal>,
    ): AuthorityLimitOutcome {
        require(amount.signum() >= 0) { "The act's amount must not be negative." }
        val limit =
            userLimit ?: roleLimits.maxOrNull() ?: return AuthorityLimitOutcome.NONE_CONFIGURED
        return if (amount.compareTo(limit) <= 0) {
            AuthorityLimitOutcome.WITHIN
        } else {
            AuthorityLimitOutcome.OVER
        }
    }
}
