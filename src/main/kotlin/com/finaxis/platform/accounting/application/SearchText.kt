package com.finaxis.platform.accounting.application

import com.finaxis.platform.common.application.InvalidRequestException

private const val MAX_SEARCH_LENGTH = 100

/** The trimmed search text of a list, refused unless it is 1 to [MAX_SEARCH_LENGTH] characters. */
internal fun requireSearchText(raw: String): String {
    val text = raw.trim()
    if (text.codePointCount(0, text.length) !in 1..MAX_SEARCH_LENGTH) {
        throw InvalidRequestException(
            code = "invalid_parameter",
            safeDetail = "The search text must be 1 to $MAX_SEARCH_LENGTH characters.",
        )
    }
    return text
}
