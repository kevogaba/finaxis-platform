package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.application.privacy.MemberDataEraser
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Erases what changes hold of a member (ADR 0062 P15): every payload and rejection reason of
 * their own, and their role in the changes of members they were to sign for. The rows and their
 * decisions stay; their files are `MemberDocumentErasure`'s. It asks no
 * permission: the erasure's own service authorises it and holds the member row lock.
 */
@Component
class MemberRevisionErasure(
    private val revisions: MemberRevisionStore,
) : MemberDataEraser {
    /** Erases what the member's changes hold, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        revisions.erase(organisationId, memberId, actorId)
    }
}
