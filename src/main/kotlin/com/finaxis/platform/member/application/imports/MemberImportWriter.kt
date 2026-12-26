package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.application.MemberChangeRecorder
import com.finaxis.platform.member.application.MemberDetails
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberNumberAllocator
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.NewMember
import com.finaxis.platform.member.application.imported
import com.finaxis.platform.member.application.kyc.KycReviewSchedule
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The register's side of an import. */
@Component
class MemberImportRegister(
    val members: MemberStore,
    val numbers: MemberNumberAllocator,
    val states: MemberStateChange,
    val changes: MemberChangeRecorder,
)

/**
 * Brings the members of a checked file into the register, without a submission, a fee or a
 * message. Every member is stored as a draft with its parts first; only then are the numbers
 * reserved and the members moved to their states, so the member number counter, which admissions
 * queue on, is held for the last part only. **The only user of the `IMPORT_*` transitions.**
 */
@Component
class MemberImportWriter(
    private val register: MemberImportRegister,
    private val parts: MemberImportParts,
    private val signatories: MemberImportSignatories,
    private val kycReviews: KycReviewSchedule,
    private val businessDates: MemberBusinessDateLookup,
) {
    /**
     * Writes [imported] for [batch]: the uploader is each member's captor, its approver makes
     * every write.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun write(
        batch: MemberImportBatch,
        imported: List<ImportedMember>,
    ) {
        val approver = checkNotNull(batch.decidedBy)
        val drafts = LinkedHashMap<String, MemberRecord>()
        imported.forEach {
            val draft = register.members.insert(draft(batch, it))
            parts.write(draft, it, approver)
            drafts[it.memberNumber] = draft
        }
        drafts.putAll(signatories.write(batch.organisationId, imported, drafts, approver))
        val flagged =
            imported
                .map { admit(batch, approver, it, drafts.getValue(it.memberNumber)) }
                .filterNot { it.status == MemberStatus.EXITED }
        if (flagged.isEmpty()) return
        // Nothing imported was seen by anyone, so every member who has not left is reviewed.
        kycReviews.openImported(
            batch.organisationId,
            flagged.map { it.id },
            checkNotNull(businessDates.currentBusinessDate(batch.organisationId)),
            approver,
        )
    }

    private fun draft(
        batch: MemberImportBatch,
        imported: ImportedMember,
    ) = NewMember(
        organisationId = batch.organisationId,
        memberType = imported.memberType,
        details =
            MemberDetails(
                homeBranchId = imported.homeBranchId,
                displayName = imported.displayName,
                preferredLanguage = imported.preferredLanguage,
                person = imported.person,
                addresses = imported.addresses,
            ),
        createdBy = batch.proposedBy,
        importBatchId = batch.id,
    )

    private fun admit(
        batch: MemberImportBatch,
        approver: UUID,
        imported: ImportedMember,
        draft: MemberRecord,
    ): MemberRecord {
        register.numbers.reserveLegacy(
            batch.organisationId,
            imported.homeBranchId,
            imported.memberNumber,
        )
        register.changes.imported(approver, draft, batch.id)
        return register.states.apply(
            approver,
            draft,
            MemberMove(
                transition = transitionTo(imported.status),
                desired =
                    draft.copy(
                        memberNumber = imported.memberNumber,
                        admittedOn = imported.joinedOn,
                        exitedOn = imported.exitedOn,
                        importedExitReason = imported.exitReason,
                    ),
            ),
        )
    }

    private fun transitionTo(status: MemberStatus): MemberTransition =
        when (status) {
            MemberStatus.ACTIVE -> MemberTransition.IMPORT_ACTIVE
            MemberStatus.DORMANT -> MemberTransition.IMPORT_DORMANT
            MemberStatus.EXITED -> MemberTransition.IMPORT_EXITED
            else -> error("A file cannot state a member as $status.")
        }
}
