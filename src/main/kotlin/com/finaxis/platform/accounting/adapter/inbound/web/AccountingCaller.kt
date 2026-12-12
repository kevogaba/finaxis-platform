package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation

/** Stable code of a malformed query parameter or a value object a request body could not build. */
internal const val INVALID_PARAMETER = "invalid_parameter"

/**
 * The tenant caller of an accounting route, read from the ambient request context.
 *
 * The accounting counterpart of the platform's `CallerContextResolver`, which accounting may not
 * reach. A request with no tenant context is refused by [AccountingContextLookup.require]; one
 * whose active organisation is the reserved `PLATFORM` organisation is refused with the platform's
 * own `tenant_context_required` (403), exactly as every other tenant route answers it. Commands
 * are built only from the returned context, never from a body or a path beyond resource ids.
 */
internal fun AccountingContextLookup.requireTenantContext(): AccountingContext {
    val context = require()
    if (context.organisationId == PlatformOrganisation.ID) {
        throw WrongContext.tenantNotPlatform()
    }
    return context
}

/**
 * Runs [build], turning the [IllegalArgumentException] a domain value object raises for malformed
 * input into a 400 `invalid_parameter`, so a request the validation annotations did not catch is
 * never a 500. The exception's message is a domain constant and is not echoed.
 */
@Suppress("SwallowedException")
internal inline fun <T> invalidParameterOnIllegalArgument(
    detail: String,
    build: () -> T,
): T =
    try {
        build()
    } catch (e: IllegalArgumentException) {
        throw InvalidRequestException(INVALID_PARAMETER, detail)
    }

/**
 * Parses the `cursor` of the chart listing: the last account code of the previous page, exactly as
 * the server returned it. Null or empty starts at the first page.
 */
internal fun parseGlAccountCursor(raw: String?): AccountCode? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        invalidParameterOnIllegalArgument("The cursor is not valid.") { AccountCode(raw) }
    }
