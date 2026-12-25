package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.RelatedParty
import java.time.LocalDate
import java.util.UUID

/**
 * What a proposer states: each section that is not null replaces what the member holds there, and
 * [documents] declares that files will be attached. Personal data; the string form holds none.
 */
data class MemberChangeProposal(
    val homeBranchId: UUID? = null,
    val identity: IdentityValues? = null,
    val addresses: List<MemberAddress>? = null,
    val preferredLanguage: String? = null,
    val identifiers: List<MemberIdentifierInput>? = null,
    val relatedParties: List<RelatedParty>? = null,
    val employments: List<MemberEmploymentInput>? = null,
    val signatories: SignatoryValues? = null,
    val documents: Boolean = false,
) {
    override fun toString(): String = "MemberChangeProposal([redacted])"
}

/** A change to propose, naming the member's version the caller read. */
data class ProposeMemberChangeCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val proposal: MemberChangeProposal,
)

/** An act on a change, naming the **change's** version the caller read. */
data class MemberChangeActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val changeId: UUID,
    val rowVersion: Long,
)

/** The number the approver read from the document or the new phone, for one identifier type. */
data class ChangeConfirmation(
    val type: IdentifierType,
    val value: String,
) {
    override fun toString(): String = "ChangeConfirmation(type=$type, [redacted])"
}

/** An approval and the numbers typed again for it. */
data class ApproveMemberChangeCommand(
    val act: MemberChangeActCommand,
    val confirmations: List<ChangeConfirmation> = emptyList(),
)

/** A rejection. The reason is free text: never logged, and the string form holds none of it. */
data class RejectMemberChangeCommand(
    val act: MemberChangeActCommand,
    val reason: String,
) {
    init {
        val shown = reason.any { !FreeText.isBlank(it) && FreeText.isClean(it.toString()) }
        if (!shown || '\u0000' in reason) {
            throw InvalidOperationException(
                code = MemberErrors.REASON_REQUIRED,
                safeDetail = "State a reason.",
            )
        }
    }

    override fun toString(): String = "RejectMemberChangeCommand(changeId=${act.changeId})"
}

/** A file to attach to a pending change. */
class UploadChangeDocumentCommand(
    val act: MemberChangeActCommand,
    val type: MemberDocumentType,
    val expiresOn: LocalDate?,
    val file: UploadedFile,
    /** The member's current documents of [type] that this file replaces. */
    val replaces: Set<UUID> = emptySet(),
)
