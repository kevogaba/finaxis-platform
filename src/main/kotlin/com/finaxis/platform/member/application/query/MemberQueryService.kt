package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.IdentityVerificationPage
import com.finaxis.platform.member.application.IdentityVerificationStore
import com.finaxis.platform.member.application.MemberIdentifier
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberIdentifierRules
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberMatch
import com.finaxis.platform.member.application.MemberPage
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSearch
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What a register search looks for: exactly one of the three. It travels in a request body only,
 * and the string form holds no value (ADR 0062 P11).
 */
data class MemberSearchCriteria(
    /** A member number, exact. */
    val memberNumber: String?,
    /** Part of a display name, at least three characters. */
    val name: String?,
    /** A whole identifier, normalised as a stored one is; it has no expiry date. */
    val identifier: MemberIdentifierInput?,
) {
    override fun toString(): String = "MemberSearchCriteria([redacted])"
}

/** The filters of the member list. There is no name filter: access logs record query strings. */
data class MemberListFilter(
    val branchId: UUID?,
    val status: MemberStatus?,
    val page: Int,
    val size: Int,
)

/**
 * A member's current identifiers and the version a replacement of them must name. When [masked],
 * each value shows only what `IdentifierType.mask` leaves.
 */
data class MemberIdentifierSet(
    val memberId: UUID,
    val rowVersion: Long,
    val masked: Boolean,
    val identifiers: List<MemberIdentifier>,
)

/**
 * The gated reads of the register (ADR 0030 point 5, target-aware): `member.view` tenant-wide or
 * at the member's home branch. These service checks are the only gate of the GET routes. A
 * branch-scoped caller gets the same 403 for an unknown id and a member of another branch; only a
 * tenant-wide holder learns that an id is unknown (404).
 */
@Service
class MemberQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val identifierStore: MemberIdentifierStore,
    private val identifierRules: MemberIdentifierRules,
    private val verifications: IdentityVerificationStore,
) {
    /**
     * One member with their person and addresses, read from one snapshot: an amendment committing
     * between the statements must not mix versions, or show data past the branch restriction.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(
        actor: MemberActor,
        memberId: UUID,
    ): MemberRecord {
        val visibility = requireView(actor)
        return members.find(actor.organisationId, memberId, visibility.restriction)
            ?: throw unseenMember(visibility)
    }

    /**
     * One member's current identifiers, read from one snapshot. They are whole only for the
     * author of a `DRAFT`, who states them; every other reader gets them masked.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun identifiers(
        actor: MemberActor,
        memberId: UUID,
    ): MemberIdentifierSet {
        val visibility = requireView(actor)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val whole = member.status == MemberStatus.DRAFT && member.createdBy == actor.actorId
        val identifiers = identifierStore.current(actor.organisationId, member.id)
        return MemberIdentifierSet(
            memberId = member.id,
            rowVersion = member.rowVersion,
            masked = !whole,
            identifiers =
                if (whole) {
                    identifiers
                } else {
                    identifiers.map { it.copy(value = it.type.mask(it.value)) }
                },
        )
    }

    /**
     * A page of the checks of one of the member's identifiers, current or superseded, newest
     * first, read from one snapshot. It holds no identifier value. An identifier that is not the
     * visible member's is a 404.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun verifications(
        actor: MemberActor,
        memberId: UUID,
        identifierId: UUID,
        page: Int,
        size: Int,
    ): IdentityVerificationPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return verifications.page(actor.organisationId, member.id, identifierId, page, size)
            ?: throw ResourceNotFoundException()
    }

    /**
     * A page of the members the caller may see, by name then id, filtered in the store query. A
     * `branch_id` outside a branch-scoped caller's branches, unknown ones included, is the 403
     * (ADR 0030 point 5), never an empty page.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: MemberActor,
        filter: MemberListFilter,
    ): MemberPage {
        val visibility = requireView(actor)
        requireValidPage(filter.page, filter.size)
        val restriction = visibility.restriction
        if (restriction != null && filter.branchId != null && filter.branchId !in restriction) {
            throw ForbiddenOperationException()
        }
        return members.search(
            MemberSearch(
                organisationId = actor.organisationId,
                visibleBranchIds = restriction,
                branchId = filter.branchId,
                status = filter.status,
                page = filter.page,
                size = filter.size,
            ),
        )
    }

    /**
     * A page of the visible members matching [criteria], by name then id. It returns summaries
     * only and opens no stored member value; an identifier is compared by its blind index.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        actor: MemberActor,
        criteria: MemberSearchCriteria,
        page: Int,
        size: Int,
    ): MemberPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val match =
            matchOf(actor.organisationId, criteria) ?: return MemberPage(emptyList(), 0)
        return members.search(
            MemberSearch(
                organisationId = actor.organisationId,
                visibleBranchIds = visibility.restriction,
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

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }

    private companion object {
        const val MIN_NAME_FRAGMENT = 3
    }
}

/** The refusal of a member the caller cannot see: 404 only for a tenant-wide holder. */
internal fun unseenMember(visibility: MemberBranchVisibility) =
    if (visibility == MemberBranchVisibility.TenantWide) {
        ResourceNotFoundException()
    } else {
        ForbiddenOperationException()
    }
