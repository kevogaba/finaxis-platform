package com.finaxis.platform.payments.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.payments.PaymentBranchVisibility

private const val MAX_REASON_LENGTH = 500
private const val MAX_NAME_LENGTH = 200
private val CODE = Regex("[A-Z][A-Z0-9_]{0,39}")

/** A page of rows and how many there are in all. */
data class PaymentPage<T>(
    val items: List<T>,
    val totalItems: Long,
)

/**
 * The refusal of a record the caller cannot see: only a tenant-wide holder learns that it does not
 * exist (404); anyone else gets one unnamed 403 for an unknown record and another branch's.
 */
internal fun unseen(visibility: PaymentBranchVisibility): RuntimeException =
    when (visibility) {
        is PaymentBranchVisibility.TenantWide -> ResourceNotFoundException()
        is PaymentBranchVisibility.Branches -> ForbiddenOperationException()
    }

internal fun invalid(
    code: String,
    detail: String,
    field: String? = null,
): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

internal fun conflict(
    code: String,
    detail: String,
): Nothing = throw ConflictException(code = code, safeDetail = detail)

/** Requires a reason of 1 to 500 code points and returns it. */
internal fun requirePaymentReason(reason: String?): String {
    if (reason.isNullOrBlank()) {
        invalid(PaymentErrors.REASON_REQUIRED, "A reason is required.")
    }
    if (reason.codePointCount(0, reason.length) > MAX_REASON_LENGTH) {
        invalid(PaymentErrors.REASON_TOO_LONG, "The reason is longer than 500 characters.")
    }
    return reason
}

/** Requires a [code] the columns can hold. */
internal fun requirePaymentCode(code: String) {
    if (!CODE.matches(code)) {
        invalid(
            PaymentErrors.CODE_INVALID,
            "A code is 1 to 40 of A-Z, 0-9 and _, starting with a letter.",
        )
    }
}

/** Requires a [name] the columns can hold. */
internal fun requirePaymentName(name: String) {
    if (name.isBlank() || name.codePointCount(0, name.length) > MAX_NAME_LENGTH) {
        invalid(PaymentErrors.NAME_INVALID, "A name is 1 to 200 characters.")
    }
}
