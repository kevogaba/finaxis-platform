package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.web.api.ApiDateFormats
import java.time.LocalDate
import java.util.UUID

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
 * The platform caller of an accounting route: the mirror of [requireTenantContext], refusing a
 * tenant context with the platform's own `platform_context_required` (403).
 */
internal fun AccountingContextLookup.requirePlatformContext(): AccountingContext {
    val context = require()
    if (context.organisationId != PlatformOrganisation.ID) {
        throw WrongContext.platformRequired()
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

/**
 * Parses a date query parameter in the one public format, strict `dd-MM-yyyy`
 * ([ApiDateFormats.DATE]), as the JSON bodies use; anything else is a 400 `invalid_parameter`.
 * Bean-free on purpose (ADR 0051 D7): `@DateTimeFormat(pattern)` was observed to accept an ISO
 * date (`2027-01-31`) as well, which a single public format must not.
 */
internal fun parseQueryDate(
    raw: String,
    name: String,
): LocalDate =
    invalidParameterOnIllegalArgument("The $name parameter must be a date as dd-MM-yyyy.") {
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (e: java.time.format.DateTimeParseException) {
            throw IllegalArgumentException("not a date", e)
        }
    }

/**
 * Parses the `cursor` of a listing keyed by a public uuidv7 id (manual journals, reconciliation
 * runs): the last id of the previous page, exactly as the server returned it. Such an id is
 * public and every query is tenant-filtered, so it needs no seal (ADR 0051 section 6); anything
 * that is not a canonical uuid is a 400 `invalid_parameter`. Null or empty starts at the first
 * page.
 */
internal fun parseUuidCursor(raw: String?): UUID? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        invalidParameterOnIllegalArgument("The cursor is not valid.") {
            val id = UUID.fromString(raw)
            // fromString accepts short forms such as "1-1-1-1-1"; only a canonical id is issued.
            require(id.toString().equals(raw, ignoreCase = true))
            id
        }
    }
