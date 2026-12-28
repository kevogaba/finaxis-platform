package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.IdentityVerificationPage
import com.finaxis.platform.member.application.IdentityVerificationStore
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberHistoryStore
import com.finaxis.platform.member.application.MemberIdentifier
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberPage
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSearch
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberSummary
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.exit.MemberExitStore
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What the checks and decisions on a member left behind. */
@Component
class MemberEvidenceStores(
    val verifications: IdentityVerificationStore,
    val history: MemberHistoryStore,
    val revisions: MemberRevisionStore,
    val statusRequests: MemberStatusRequestStore,
    val exits: MemberExitStore,
)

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
    /** Narrows the matches to one kind of member; not a criterion of its own. */
    val memberType: MemberType? = null,
) {
    override fun toString(): String = "MemberSearchCriteria([redacted])"
}

/** The filters of the member list. There is no name filter: access logs record query strings. */
data class MemberListFilter(
    val branchId: UUID?,
    val status: MemberStatus?,
    val page: Int,
    val size: Int,
    val memberType: MemberType? = null,
    /** Only the members the caller captured. */
    val capturedByMe: Boolean = false,
    /** Lists the members whose personal data was erased too. */
    val includeErased: Boolean = false,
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
    private val searchReader: MemberSearchReader,
    private val evidence: MemberEvidenceStores,
    private val auditService: AuditService,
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
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val named =
            member.copy(
                decidedBy = evidence.history.decidedBy(actor.organisationId, member.id),
                pendingChangeId = evidence.revisions.pendingId(actor.organisationId, member.id),
                pendingStatusRequestId =
                    evidence.statusRequests.pendingId(actor.organisationId, member.id),
                openExitId = evidence.exits.openId(actor.organisationId, member.id),
            )
        return searchReader.named(named)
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
        val whole = isDraftAuthor(actor, member)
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
        return evidence.verifications.page(
            actor.organisationId,
            member.id,
            identifierId,
            page,
            size,
        )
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
        val found =
            members.search(
                MemberSearch(
                    organisationId = actor.organisationId,
                    visibleBranchIds = restriction,
                    branchId = filter.branchId,
                    status = filter.status,
                    page = filter.page,
                    size = filter.size,
                    memberType = filter.memberType,
                    createdBy = actor.actorId.takeIf { filter.capturedByMe },
                    includeErased = filter.includeErased,
                ),
            )
        return searchReader.named(actor.organisationId, found)
    }

    /**
     * A page of the visible members matching [criteria], by name then id. It returns summaries
     * only and opens no stored member value; an identifier is compared by its blind index.
     *
     * A search by identifier writes one audit row (actor, identifier type, hit count) in a
     * transaction of its own: the one exception to a body-carried read changing no state, because
     * it asks who holds a given national ID or phone number. The method is deliberately not
     * `@Transactional`: the transaction of [MemberSearchReader] ends first, so that a search never
     * holds one pool connection while the audit row waits for a second. A row that cannot be
     * written still fails the search.
     */
    @GatedRead
    fun search(
        actor: MemberActor,
        criteria: MemberSearchCriteria,
        page: Int,
        size: Int,
    ): MemberPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val result =
            searchReader.read(
                actor.organisationId,
                visibility.restriction,
                criteria,
                page,
                size,
            )
        criteria.identifier?.let {
            auditService.recordIndependently(
                MemberAuditCommands.identifierSearch(
                    actor.actorId,
                    actor.organisationId,
                    it.type,
                    result.totalItems,
                ),
            )
        }
        return result
    }

    private fun isDraftAuthor(
        actor: MemberActor,
        member: MemberSummary,
    ) = member.status == MemberStatus.DRAFT && member.createdBy == actor.actorId

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}

/** The refusal of a member the caller cannot see: 404 only for a tenant-wide holder. */
internal fun unseenMember(visibility: MemberBranchVisibility) =
    if (visibility == MemberBranchVisibility.TenantWide) {
        ResourceNotFoundException()
    } else {
        ForbiddenOperationException()
    }
