package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.member.application.MemberIdentifierRules
import com.finaxis.platform.member.application.MemberMatch
import com.finaxis.platform.member.application.MemberPage
import com.finaxis.platform.member.application.MemberSearch
import com.finaxis.platform.member.application.MemberStore
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The store read of a register search, in a transaction of its own that ends before
 * [MemberQueryService.search] writes its audit row. It authorises nothing: the caller has already
 * asked the guard and passes the branches it may see.
 */
@Component
class MemberSearchReader(
    private val members: MemberStore,
    private val identifierRules: MemberIdentifierRules,
) {
    /** A page of the members of [organisationId] matching [criteria] in [visibleBranchIds]. */
    @Transactional(readOnly = true)
    fun read(
        organisationId: UUID,
        visibleBranchIds: Set<UUID>?,
        criteria: MemberSearchCriteria,
        page: Int,
        size: Int,
    ): MemberPage {
        val match = matchOf(organisationId, criteria) ?: return MemberPage(emptyList(), 0)
        return members.search(
            MemberSearch(
                organisationId = organisationId,
                visibleBranchIds = visibleBranchIds,
                branchId = null,
                status = null,
                page = page,
                size = size,
                match = match,
            ),
        )
    }

    /** Null when nothing can match: the tenant has indexed no identifier yet. */
    private fun matchOf(
        organisationId: UUID,
        criteria: MemberSearchCriteria,
    ): MemberMatch? {
        val (memberNumber, name, identifier) = criteria
        if (listOfNotNull(memberNumber, name, identifier).size != 1) {
            throw InvalidRequestException(
                "invalid_parameter",
                "State exactly one of member_number, name or identifier.",
            )
        }
        return memberNumber?.let { MemberMatch.Number(it.trim()) }
            ?: name?.let { MemberMatch.Name(nameFragment(it)) }
            ?: checkNotNull(identifier).let { stated ->
                identifierRules
                    .searchIndex(organisationId, stated.type, stated.value)
                    ?.let { MemberMatch.Identifier(stated.type, it) }
            }
    }

    private fun nameFragment(raw: String): String {
        val fragment = raw.trim()
        if (fragment.codePointCount(0, fragment.length) < MIN_NAME_FRAGMENT) {
            throw InvalidRequestException(
                "invalid_parameter",
                "A name search needs at least $MIN_NAME_FRAGMENT characters.",
            )
        }
        return fragment
    }

    private companion object {
        const val MIN_NAME_FRAGMENT = 3
    }
}
