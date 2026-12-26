package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.exit.MemberExitStore
import com.finaxis.platform.member.domain.MemberDocumentType
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Which of a member's documents the files of a change replace. The proposer names them: apart
 * from a photo or signature, which is one current file, nothing else is superseded, and a member
 * never holds more current files of a type than [MemberDocumentType.maximumCurrent].
 */
@Component
class MemberChangeReplacements(
    private val documents: MemberDocumentStore,
    private val exits: MemberExitStore,
) {
    /**
     * Refuses a new proposed file of [type] that names [named] unless each is a current document
     * of this member and type, and unless the member would still have room for it beside
     * [proposed], the change's other files of the type. A refusal does not say which id is wrong,
     * or why.
     */
    fun requireAttachable(
        member: MemberRecord,
        type: MemberDocumentType,
        named: Set<UUID>,
        proposed: List<MemberDocument>,
        payload: MemberChangePayload,
    ) {
        val current = current(member, type)
        if (!current.map { it.id }.containsAll(named)) {
            throw InvalidOperationException(
                code = MemberErrors.DOCUMENT_REPLACEMENT_INVALID,
                safeDetail =
                    "A file replaces only current documents of this member and of its own type.",
            )
        }
        if (type.singleCurrent) return
        val replaced = named + payload.replacedBy(proposed.map { it.id })
        requireWithinLimit(type, current.count { it.id !in replaced } + proposed.size + 1)
    }

    /**
     * The current documents that approving [files] supersedes: those named for them, and the
     * photo or signature a new one takes the place of. Refused as stale when a named document is
     * no longer current.
     */
    fun superseded(
        member: MemberRecord,
        files: List<MemberDocument>,
        payload: MemberChangePayload,
    ): List<MemberDocument> =
        files.groupBy { it.type }.flatMap { (type, proposed) ->
            val current = current(member, type)
            val named = payload.replacedBy(proposed.map { it.id })
            if (!current.map { it.id }.containsAll(named)) {
                throw ConflictException(
                    code = MemberErrors.CHANGE_STALE,
                    safeDetail = "A document the change replaces is no longer current.",
                )
            }
            val replaced =
                if (type.singleCurrent) current else current.filter { it.id in named }
            requireWithinLimit(type, current.size - replaced.size + proposed.size)
            replaced
        }

    private fun current(
        member: MemberRecord,
        type: MemberDocumentType,
    ): List<MemberDocument> {
        // An exit's evidence is the exit's: a change neither counts nor replaces it.
        val evidence = exits.evidenceDocumentIds(member.organisationId, member.id)
        return documents
            .current(member.organisationId, member.id)
            .filter { it.type == type && it.id !in evidence }
    }

    private fun requireWithinLimit(
        type: MemberDocumentType,
        count: Int,
    ) {
        if (count > type.maximumCurrent) {
            throw ConflictException(
                code = MemberErrors.DOCUMENT_LIMIT_REACHED,
                safeDetail = "The member would hold more documents of this type than it may.",
            )
        }
    }
}
