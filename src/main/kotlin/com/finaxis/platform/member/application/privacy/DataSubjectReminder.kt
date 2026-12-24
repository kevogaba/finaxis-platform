package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.member.MemberBusinessDateLookup
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * The daily reminder of late data-subject requests (ADR 0062 D14): a `WARN` with counts only, the
 * alert hook for the operator. The officer finds them with the list's `overdue` filter.
 */
@Service
class DataSubjectReminder(
    private val requests: DataSubjectRequestStore,
    private val businessDates: MemberBusinessDateLookup,
) {
    /** Counts the open requests past their deadline on their own tenant's business date. */
    fun remind(): Int {
        val late =
            requests.openDeadlines().mapNotNull { (organisationId, deadlines) ->
                val today =
                    businessDates.currentBusinessDate(organisationId) ?: return@mapNotNull null
                deadlines
                    .filterKeys { it.isBefore(today) }
                    .values
                    .sum()
                    .takeIf { it > 0 }
            }
        val total = late.sum()
        if (total > 0) {
            logger.warn(
                "member.data_subject_requests_overdue organisations={} requests={}",
                late.size,
                total,
            )
        }
        return total
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(DataSubjectReminder::class.java)
    }
}
