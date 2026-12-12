package com.finaxis.platform.common.web.api

import kotlin.math.ceil

/** Bounded representation returned by every public collection endpoint. */
data class ApiPage<T>(
    val items: List<T>,
    val page: ApiPageMetadata,
)

/** Metadata describing a zero-based public collection page. */
data class ApiPageMetadata(
    val number: Int,
    val size: Int,
    val totalItems: Long,
    val totalPages: Int,
    val hasNext: Boolean,
    val hasPrevious: Boolean,
)

/**
 * Converts already-bounded results to the public page contract.
 *
 * Later list adapters must use this single validation point rather than duplicating page rules.
 */
fun <T> apiPageOf(
    items: List<T>,
    number: Int,
    size: Int,
    totalItems: Long,
): ApiPage<T> {
    if (number < 0 || size !in MINIMUM_PAGE_SIZE..MAXIMUM_PAGE_SIZE || totalItems < 0) {
        throw InvalidPageRequestException()
    }
    val totalPages = ceil(totalItems.toDouble() / size).toInt()
    return ApiPage(
        items = items,
        page =
            ApiPageMetadata(
                number = number,
                size = size,
                totalItems = totalItems,
                totalPages = totalPages,
                hasNext = number.toLong() + 1L < totalPages.toLong(),
                hasPrevious = number > 0,
            ),
    )
}

internal fun boundedPageOffset(
    page: Int,
    size: Int,
    totalItems: Long,
): Int? {
    val offset = page.toLong() * size.toLong()
    return if (offset > Int.MAX_VALUE || offset >= totalItems) null else offset.toInt()
}

internal const val MINIMUM_PAGE_SIZE = 1
internal const val MAXIMUM_PAGE_SIZE = 100

/**
 * Bounded representation of a keyset-paged public collection, for a list whose order is a key a
 * client resumes from rather than a position it counts to (ADR 0051 decision 6).
 *
 * There is no total and no page number, because the accounting contract forbids `OFFSET` and a
 * count would be a second scan. [nextCursor] is `null` on the last page, and is otherwise the
 * value the client sends back as `cursor` for the next one. [pageSize] is the page size the
 * server applied.
 */
data class ApiKeysetPage<T>(
    val items: List<T>,
    val nextCursor: String?,
    val pageSize: Int,
)
