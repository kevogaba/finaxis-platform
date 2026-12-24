package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The gated read of a member's standing (ADR 0030 point 5): `member.view` tenant-wide or at the
 * member's home branch. What a product asks through [MemberStandings] is checked by the product.
 */
@Service
class MemberStandingQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val standings: MemberStandings,
) {
    /** The standing of [memberId], read from one snapshot. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun standing(
        actor: MemberActor,
        memberId: UUID,
    ): MemberStanding {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return checkNotNull(standings.of(actor.organisationId, member.id))
    }
}
