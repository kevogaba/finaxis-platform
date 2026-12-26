package com.finaxis.platform.shares.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.application.product.ShareProductErrors

private const val MAX_REASON_LENGTH = 500

private val NOT_STATED =
    setOf(
        SocietyPolicyErrors.VERSION_MISSING,
        SocietyPolicyErrors.PARAMETER_MISSING,
        RegulatoryPolicyErrors.BINDING_MISSING,
        RegulatoryPolicyErrors.PARAMETER_MISSING,
    )

/** What [read] answers, or null when the by-laws or the pack do not state it. */
internal fun <T> statedOrNull(read: () -> T?): T? =
    try {
        read()
    } catch (refusal: ConflictException) {
        if (refusal.code !in NOT_STATED) throw refusal
        null
    }

/**
 * The refusal of a record the caller cannot see: only a tenant-wide holder learns that it does not
 * exist (404); anyone else gets one unnamed 403 for an unknown record and another branch's.
 */
internal fun unseen(visibility: ShareBranchVisibility): RuntimeException =
    when (visibility) {
        is ShareBranchVisibility.TenantWide -> ResourceNotFoundException()
        is ShareBranchVisibility.Branches -> ForbiddenOperationException()
    }

internal fun invalid(
    code: String,
    detail: String,
): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

internal fun conflict(
    code: String,
    detail: String,
): Nothing = throw ConflictException(code = code, safeDetail = detail)

/** Requires a reason of 1 to 500 code points and returns it. */
internal fun requireShareReason(reason: String?): String {
    if (reason.isNullOrBlank()) {
        invalid(ShareProductErrors.REASON_REQUIRED, "A reason is required.")
    }
    if (reason.codePointCount(0, reason.length) > MAX_REASON_LENGTH) {
        invalid(
            ShareProductErrors.REASON_TOO_LONG,
            "The reason is longer than 500 characters.",
        )
    }
    return reason
}
