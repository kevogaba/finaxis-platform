package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.web.pagination.PaginationProperties

/**
 * One bounded page of an accounting history listing (#387): the rebuild evidence of an account, or
 * the replaced versions of a manual-journal draft.
 *
 * Page-numbered with the total the listing matches, as the fiscal-calendar listings are; both
 * histories are short (an account is rebuilt rarely, a draft amended a handful of times), so an
 * offset costs nothing a keyset would save.
 */
data class HistoryPage<T>(
    val items: List<T>,
    val page: Int,
    val pageSize: Int,
    val totalItems: Long,
) {
    /** The bounds a history listing accepts. */
    companion object {
        /**
         * The page size a request resolves to: [pageSize], or the platform default when null.
         * Refuses a negative page and a size outside `1..maxPageSize` with
         * [PostingErrorCodes.HISTORY_PAGE_INVALID].
         */
        fun requireBounded(
            page: Int,
            pageSize: Int?,
            pagination: PaginationProperties,
        ): Int {
            val size = pageSize ?: pagination.defaultPageSize
            if (page < 0 || size < 1 || size > pagination.maxPageSize) {
                throw InvalidOperationException(
                    code = PostingErrorCodes.HISTORY_PAGE_INVALID,
                    safeDetail =
                        "The page must be zero or more and the page size between 1 and " +
                            "${pagination.maxPageSize}.",
                )
            }
            return size
        }
    }
}
