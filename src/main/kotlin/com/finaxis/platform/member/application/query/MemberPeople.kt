package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.member.MemberPermissionGuard
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The names of the people a member record names by id. */
fun interface MemberPeopleLookup {
    /**
     * Each of [userIds] who belongs to [organisationId], in one read. The system, an operator of
     * the platform and an unknown id are left out.
     */
    fun named(
        organisationId: UUID,
        userIds: Collection<UUID>,
    ): Map<UUID, ActorRef>
}

/**
 * Names the staff who made and decided a member record, for a reader of that record: an officer
 * who may see it need not hold `user.view`. It serves a name only, never an email address.
 */
@Service
class MemberPeopleQueryService(
    private val guard: MemberPermissionGuard,
    private val people: MemberPeopleLookup,
) {
    /** The people of [userIds], for a caller who holds [viewPermission], the record's, anywhere. */
    @GatedRead
    @Transactional(readOnly = true)
    fun named(
        actor: MemberActor,
        viewPermission: String,
        userIds: List<UUID?>,
    ): Map<UUID, ActorRef> {
        if (guard.branchVisibility(actor.actorId, actor.organisationId, viewPermission).isNone) {
            throw MissingPermissionException(viewPermission)
        }
        val ids = userIds.filterNotNull().distinct()
        return if (ids.isEmpty()) emptyMap() else people.named(actor.organisationId, ids)
    }
}
