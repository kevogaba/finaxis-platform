package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.RelatedParty
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The whole set of next of kin, nominees and beneficiaries a draft member is to have. */
data class ReplaceRelatedPartiesCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val parties: List<RelatedParty>,
)

/**
 * Replaces a `DRAFT` member's related parties (#539), by the draft's author, under the member row
 * lock; `member.capture` at the home branch. A party stated exactly as it is keeps its row; any
 * other current row is ended. The set may be incomplete for submission, which
 * [MemberRelatedPartyCompleteness] checks, but never breaks a rule of its own.
 *
 * The write records its audit row (a count) and its masked change-log rows in the same transaction.
 */
@Service
class MemberRelatedPartyService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val parties: MemberRelatedPartyStore,
    private val rules: MemberRelatedPartyRules,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Replaces the set and returns the member at its new version. */
    @Transactional
    fun replace(command: ReplaceRelatedPartiesCommand): MemberRecord {
        val actor = command.actor
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        val member =
            drafts.lock(
                actor,
                visibility,
                DraftToChange(
                    command.memberId,
                    command.rowVersion,
                    MemberAuditActions.RELATED_PARTIES_REPLACE,
                ),
            )
        val wanted = rules.prepare(actor.organisationId, command.parties)
        val ended = parties.current(actor.organisationId, member.id).toMutableList()
        // Matched one for one, so two identical entries are two rows.
        val added = wanted.filterNot { party -> ended.removeOneStating(party) }
        parties.end(actor.organisationId, ended.map { it.id }, actor.actorId)
        val addedRows =
            added.map {
                StoredRelatedParty(
                    parties.insert(actor.organisationId, member.id, it, actor.actorId),
                    it,
                )
            }
        val after = drafts.touch(member, actor.actorId)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.RELATED_PARTIES_REPLACE,
                actor.actorId,
                after,
                mapOf(MemberAuditCommands.RELATED_PARTY_COUNT to wanted.size),
            ),
        )
        changes.relatedPartiesReplaced(actor.actorId, after, ended, addedRows)
        return after
    }

    private fun MutableList<StoredRelatedParty>.removeOneStating(party: RelatedParty): Boolean {
        val index = indexOfFirst { it.party == party }
        if (index >= 0) removeAt(index)
        return index >= 0
    }
}
