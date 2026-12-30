package com.finaxis.platform.deposits.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.application.product.DepositProductErrors

private const val MAX_REASON_LENGTH = 500

/**
 * The refusal of a record the caller cannot see: only a tenant-wide holder learns that it does not
 * exist (404); anyone else gets one unnamed 403 for an unknown record and another branch's.
 */
internal fun unseen(visibility: DepositBranchVisibility): RuntimeException =
    when (visibility) {
        is DepositBranchVisibility.TenantWide -> ResourceNotFoundException()
        is DepositBranchVisibility.Branches -> ForbiddenOperationException()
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
internal fun requireDepositReason(reason: String?): String {
    if (reason.isNullOrBlank()) {
        invalid(DepositProductErrors.REASON_REQUIRED, "A reason is required.")
    }
    if (reason.codePointCount(0, reason.length) > MAX_REASON_LENGTH) {
        invalid(
            DepositProductErrors.REASON_TOO_LONG,
            "The reason is longer than 500 characters.",
        )
    }
    return reason
}
