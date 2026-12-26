package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberEmploymentRules
import com.finaxis.platform.member.application.MemberEmploymentStore
import com.finaxis.platform.member.application.MemberIdentifierApplier
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberIdentifierLiveness
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.privacy.MemberConsentStore
import com.finaxis.platform.member.application.privacy.NewMemberConsent
import org.springframework.stereotype.Component
import java.util.UUID

/** The wording version of a consent an old register states: none of ours was shown. */
private const val LEGACY_WORDING = "legacy-import"

/**
 * Writes what a file states about one inserted member. An exited member's identifiers are never
 * live and their employments are ended. Related parties are written as the file states them,
 * without the capture rules: an old register's gaps are warnings (decision 49).
 */
@Component
class MemberImportParts(
    private val identifiers: MemberIdentifierApplier,
    private val liveness: MemberIdentifierLiveness,
    private val relatedParties: MemberRelatedPartyStore,
    private val employmentRules: MemberEmploymentRules,
    private val employments: MemberEmploymentStore,
    private val consents: MemberConsentStore,
) {
    /** Writes the parts of [imported], now stored as [member], as [actorId]. */
    fun write(
        member: MemberRecord,
        imported: ImportedMember,
        actorId: UUID,
    ) {
        identifiers(member, imported, actorId)
        imported.relatedParties.forEach {
            relatedParties.insert(member.organisationId, member.id, it, actorId)
        }
        employments(member, imported, actorId)
        consent(member, imported, actorId)
    }

    private fun identifiers(
        member: MemberRecord,
        imported: ImportedMember,
        actorId: UUID,
    ) {
        if (imported.identifiers.isEmpty()) return
        val inputs =
            imported.identifiers.map {
                MemberIdentifierInput(it.type, it.value, it.expiresOn)
            }
        identifiers.apply(member, identifiers.plan(member, inputs), actorId)
        if (!imported.exited) liveness.markLive(member.organisationId, member.id, actorId)
    }

    private fun employments(
        member: MemberRecord,
        imported: ImportedMember,
        actorId: UUID,
    ) {
        if (imported.employments.isEmpty()) return
        val wanted =
            employmentRules.prepare(
                member,
                imported.employments.map {
                    MemberEmploymentInput(it.employerId, it.payrollNumber, it.fromDate, it.toDate)
                },
            )
        // Holds each employer, so none is deactivated before the import commits.
        employmentRules.requireEmployersTakeThem(
            member.organisationId,
            wanted,
            wanted,
            emptyList(),
        )
        wanted.forEach {
            employments.insert(
                member.organisationId,
                member.id,
                it,
                actorId,
                ended = imported.exited,
            )
        }
    }

    private fun consent(
        member: MemberRecord,
        imported: ImportedMember,
        actorId: UUID,
    ) {
        val stated = imported.consent ?: return
        consents.insert(
            NewMemberConsent(
                organisationId = member.organisationId,
                memberId = member.id,
                purpose = ConsentPurpose.PROCESSING,
                channel = null,
                granted = true,
                method = stated.method,
                wordingVersion = LEGACY_WORDING,
                recordedBy = actorId,
                givenOn = stated.givenOn,
            ),
        )
    }
}
