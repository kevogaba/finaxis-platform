package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.ConsentWordingLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.privacy.MemberConsent
import com.finaxis.platform.member.application.privacy.MemberConsentPage
import com.finaxis.platform.member.application.privacy.MemberConsentStore
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A member's latest entry per purpose and channel, and a page of the history. */
data class MemberConsentView(
    val current: List<MemberConsent>,
    val history: MemberConsentPage,
    /** The wording version in use now, by purpose. */
    val currentWordings: Map<ConsentPurpose, String>,
)

/** The gated read of a member's consents: `member.view` tenant-wide or at the home branch. */
@Service
class MemberConsentQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val consents: MemberConsentStore,
    private val wordings: ConsentWordingLookup,
) {
    /** The consents of [memberId], read from one snapshot. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun consents(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberConsentView {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        requireValidPage(page, size)
        return MemberConsentView(
            current = consents.latest(actor.organisationId, member.id),
            history = consents.history(actor.organisationId, member.id, page, size),
            currentWordings = wordings.currentWordings(actor.organisationId),
        )
    }
}
