package com.finaxis.platform.accounting.application

import com.finaxis.platform.common.application.ApplicationException

/**
 * A refusal an act would answer with now, told by a read instead of raised: the [code] and
 * [detail] the act itself would give. A read that lists these judges with the act's own rules and
 * never replaces them, so an answer without one is no promise.
 */
data class ExpectedRefusal(
    val code: String,
    val detail: String,
) {
    /** Reads a refusal without raising it. */
    companion object {
        /** What raising [refusal] would have told the caller. */
        fun of(refusal: ApplicationException) = ExpectedRefusal(refusal.code, refusal.safeDetail)
    }
}
