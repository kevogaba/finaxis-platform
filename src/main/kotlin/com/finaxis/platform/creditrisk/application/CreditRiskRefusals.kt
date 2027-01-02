package com.finaxis.platform.creditrisk.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.creditrisk.CreditRiskBranchVisibility
import com.finaxis.platform.creditrisk.CreditRiskTenantLookup
import java.time.LocalDate
import java.util.UUID

internal fun invalid(
    code: String,
    detail: String,
    field: String? = null,
): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

internal fun conflict(
    code: String,
    detail: String,
    cause: Throwable? = null,
): Nothing = throw ConflictException(code = code, safeDetail = detail, cause = cause)

/**
 * What a caller is told about a record they cannot have: a holder of the whole tenant learns that
 * it does not exist, anybody else only that they may not.
 */
internal fun unseen(visibility: CreditRiskBranchVisibility): RuntimeException =
    when (visibility) {
        is CreditRiskBranchVisibility.TenantWide -> ResourceNotFoundException()
        is CreditRiskBranchVisibility.Branches -> ForbiddenOperationException()
    }

internal fun CreditRiskTenantLookup.requireBusinessDate(organisationId: UUID): LocalDate =
    currentBusinessDate(organisationId)
        ?: conflict(
            CreditRiskErrors.BUSINESS_DATE_MISSING,
            "The organisation has no business date.",
        )
