package com.finaxis.platform.lending.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingTenantLookup
import java.time.LocalDate
import java.util.UUID

private const val MAX_TEXT_LENGTH = 500
private const val MAX_NAME_LENGTH = 200
private val CODE = Regex("^[A-Z][A-Z0-9_]{0,19}$")

internal fun invalid(
    code: String,
    detail: String,
    field: String? = null,
): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

/**
 * What a caller is told about a record they cannot have: a holder of the whole tenant learns that
 * it does not exist, anybody else only that they may not.
 */
internal fun unseen(visibility: LendingBranchVisibility): RuntimeException =
    when (visibility) {
        is LendingBranchVisibility.TenantWide -> ResourceNotFoundException()
        is LendingBranchVisibility.Branches -> ForbiddenOperationException()
    }

internal fun conflict(
    code: String,
    detail: String,
    cause: Throwable? = null,
): Nothing = throw ConflictException(code = code, safeDetail = detail, cause = cause)

/** Requires a reason of 1 to 500 code points and returns it. */
internal fun requireReason(reason: String?): String {
    if (reason.isNullOrBlank()) invalid(LendingErrors.REASON_REQUIRED, "A reason is required.")
    if (!fitsText(reason, MAX_TEXT_LENGTH)) {
        invalid(LendingErrors.REASON_TOO_LONG, "The reason is longer than 500 characters.")
    }
    return reason
}

/** Whether [text] says something in at most [maximum] code points. */
internal fun fitsText(
    text: String,
    maximum: Int,
): Boolean = text.isNotBlank() && text.codePointCount(0, text.length) <= maximum

/** The business date, held `FOR SHARE` until the transaction ends when [lock] is set. */
internal fun LendingTenantLookup.requireBusinessDate(
    organisationId: UUID,
    lock: Boolean = false,
): LocalDate {
    val date =
        if (lock) {
            lockCurrentBusinessDate(organisationId)
        } else {
            currentBusinessDate(organisationId)
        }
    return date ?: conflict(
        LendingErrors.BUSINESS_DATE_MISSING,
        "The organisation has no business date.",
    )
}

/**
 * Requires [from] at most one year after [today], so that a mistyped year cannot block later ones
 * for long.
 */
internal fun requireWithinAYear(
    from: LocalDate,
    today: LocalDate,
) {
    if (from.isAfter(today.plusYears(1))) {
        invalid(
            LendingErrors.EFFECTIVE_FROM_TOO_FAR,
            "The start must be within one year of the business date.",
        )
    }
}

/** Requires [from] from [today] to one year after it, and after [previous], which it follows. */
internal fun requireStart(
    from: LocalDate,
    today: LocalDate,
    previous: LocalDate?,
) {
    if (from.isBefore(today)) {
        invalid(
            LendingErrors.EFFECTIVE_FROM_PAST,
            "The version must start on or after the business date.",
        )
    }
    requireWithinAYear(from, today)
    if (previous != null && from <= previous) {
        invalid(
            LendingErrors.STARTS_BEFORE_PREDECESSOR,
            "The version must start after the approved one it follows.",
        )
    }
}

/** Requires a [code] and a [name] of the set-up to be ones the columns hold. */
internal fun requireNamed(
    code: String,
    name: String,
) {
    if (!CODE.matches(code)) {
        invalid(
            LendingErrors.FIELD_INVALID,
            "The code is up to 20 capital letters, digits and underscores, and starts with a " +
                "letter.",
            "code",
        )
    }
    if (!fitsText(name, MAX_NAME_LENGTH)) {
        invalid(LendingErrors.FIELD_INVALID, "The name is 1 to 200 characters.", "name")
    }
}
