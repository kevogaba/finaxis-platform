package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.jooq.tables.records.MemberRevisionRecord
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT_DROPPED_CANCELLATION
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_REASON
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberEmployment
import com.finaxis.platform.member.application.MemberIdentifier
import com.finaxis.platform.member.application.acknowledgement.MemberAcknowledgementStore
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.SignatoryValues
import com.finaxis.platform.member.application.privacy.HeldAcknowledgement
import com.finaxis.platform.member.application.privacy.HeldAddress
import com.finaxis.platform.member.application.privacy.HeldChange
import com.finaxis.platform.member.application.privacy.HeldDocument
import com.finaxis.platform.member.application.privacy.HeldDroppedCancellation
import com.finaxis.platform.member.application.privacy.HeldEmployment
import com.finaxis.platform.member.application.privacy.HeldExit
import com.finaxis.platform.member.application.privacy.HeldIdentifier
import com.finaxis.platform.member.application.privacy.HeldKycReview
import com.finaxis.platform.member.application.privacy.HeldMemberFacts
import com.finaxis.platform.member.application.privacy.HeldRecords
import com.finaxis.platform.member.application.privacy.HeldRelatedParty
import com.finaxis.platform.member.application.privacy.HeldSignatoryChange
import com.finaxis.platform.member.application.privacy.HeldSigning
import com.finaxis.platform.member.application.privacy.HeldStatusChange
import com.finaxis.platform.member.application.privacy.HeldStatusRequest
import com.finaxis.platform.member.application.privacy.HeldVerification
import com.finaxis.platform.member.application.privacy.MemberExportStore
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import com.finaxis.platform.member.domain.VerificationStatus
import org.jooq.DSLContext
import org.jooq.TableField
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Every row held of one member, for an access request's export: the only read that includes ended
 * and replaced rows. Each statement is restricted to one tenant.
 */
@Component
class JooqMemberExportStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
    private val relatedParties: JooqMemberRelatedPartyStore,
    private val acknowledgements: MemberAcknowledgementStore,
) : MemberExportStore {
    override fun records(
        organisationId: UUID,
        memberId: UUID,
    ): HeldRecords {
        val own = Subject(organisationId, memberId)
        return HeldRecords(
            facts = facts(own),
            identifiers = identifiers(own),
            verifications = verifications(own),
            addresses = addresses(own),
            relatedParties = relatedParties(own),
            employments = employments(own),
            documents = documents(own),
            signatories = signings(own, of = MEMBER_SIGNATORY.MEMBER_ID),
            signatoryFor = signings(own, of = MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID),
            statusHistory = statusHistory(own),
            changes = changes(own),
            signatoryChanges = signatoryChanges(own),
            kycReviews = kycReviews(own),
            statusRequests = statusRequests(own),
            exits = exits(own),
            acknowledgements = acknowledgements(own),
        )
    }

    private companion object {
        /** A document that is the member's, or waits to be. */
        val UNENDED = setOf(MemberDocumentStatus.CURRENT, MemberDocumentStatus.PROPOSED)
    }

    private data class Subject(
        val organisationId: UUID,
        val memberId: UUID,
    )

    private fun facts(own: Subject): HeldMemberFacts =
        dsl
            .selectFrom(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER.ID.eq(own.memberId))
            .fetchSingle()
            .let {
                HeldMemberFacts(
                    it.statusReason,
                    it.admittedOn,
                    it.exitedOn,
                    it.importedExitReason,
                )
            }

    private fun identifiers(own: Subject): List<HeldIdentifier> =
        dsl
            .selectFrom(MEMBER_IDENTIFIER)
            .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_IDENTIFIER.ID)
            .fetch { row ->
                val id = checkNotNull(row.id)
                HeldIdentifier(
                    MemberIdentifier(
                        id = id,
                        type = IdentifierType.valueOf(checkNotNull(row.identifierType)),
                        value =
                            cipher.decryptText(
                                own.organisationId,
                                MemberIdentifierCiphertextSource.valueContext(id),
                                checkNotNull(row.valueEnc),
                            ),
                        verificationStatus =
                            VerificationStatus.valueOf(checkNotNull(row.verificationStatus)),
                        expiresOn = row.expiresOn,
                    ),
                    checkNotNull(row.createdAt).toInstant(),
                    row.supersededAt?.toInstant(),
                )
            }

    private fun verifications(own: Subject): List<HeldVerification> =
        dsl
            .select(IDENTITY_VERIFICATION.asterisk(), MEMBER_IDENTIFIER.IDENTIFIER_TYPE)
            .from(IDENTITY_VERIFICATION)
            .join(MEMBER_IDENTIFIER)
            .on(
                MEMBER_IDENTIFIER.ORGANISATION_ID.eq(IDENTITY_VERIFICATION.ORGANISATION_ID),
                MEMBER_IDENTIFIER.ID.eq(IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID),
            ).where(IDENTITY_VERIFICATION.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(own.memberId))
            .orderBy(IDENTITY_VERIFICATION.ID)
            .fetch { row ->
                val check = row.into(IDENTITY_VERIFICATION)
                HeldVerification(
                    IdentifierType.valueOf(checkNotNull(row[MEMBER_IDENTIFIER.IDENTIFIER_TYPE])),
                    checkNotNull(check.source),
                    checkNotNull(check.outcome),
                    check.documentSeen,
                    check.externalReference,
                    check.fallbackReason,
                    checkNotNull(check.verifiedAt).toInstant(),
                )
            }

    private fun addresses(own: Subject): List<HeldAddress> =
        dsl
            .selectFrom(MEMBER_ADDRESS)
            .where(MEMBER_ADDRESS.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_ADDRESS.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_ADDRESS.ID)
            .fetch { row ->
                HeldAddress(
                    MemberAddress(
                        type = AddressType.valueOf(checkNotNull(row.addressType)),
                        line1 = checkNotNull(row.line_1),
                        line2 = row.line_2,
                        locality = row.locality,
                        region = row.region,
                        postalCode = row.postalCode,
                        countryCode = checkNotNull(row.countryCode),
                    ),
                    checkNotNull(row.createdAt).toInstant(),
                    row.endedAt?.toInstant(),
                )
            }

    private fun relatedParties(own: Subject): List<HeldRelatedParty> =
        dsl
            .selectFrom(MEMBER_RELATED_PARTY)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_RELATED_PARTY.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_RELATED_PARTY.ID)
            .fetch { row ->
                HeldRelatedParty(
                    relatedParties.open(own.organisationId, row),
                    checkNotNull(row.createdAt).toInstant(),
                    row.endedAt?.toInstant(),
                )
            }

    private fun employments(own: Subject): List<HeldEmployment> =
        dsl
            .select(MEMBER_EMPLOYMENT.asterisk(), EMPLOYER.CODE, EMPLOYER.NAME)
            .from(MEMBER_EMPLOYMENT)
            .join(EMPLOYER)
            .on(
                EMPLOYER.ORGANISATION_ID.eq(MEMBER_EMPLOYMENT.ORGANISATION_ID),
                EMPLOYER.ID.eq(MEMBER_EMPLOYMENT.EMPLOYER_ID),
            ).where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_EMPLOYMENT.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_EMPLOYMENT.ID)
            .fetch { row ->
                val employment = row.into(MEMBER_EMPLOYMENT)
                val id = checkNotNull(employment.id)
                HeldEmployment(
                    MemberEmployment(
                        id = id,
                        employerId = checkNotNull(employment.employerId),
                        employerCode = checkNotNull(row[EMPLOYER.CODE]),
                        employerName = checkNotNull(row[EMPLOYER.NAME]),
                        payrollNumber =
                            employment.payrollNumberEnc?.let {
                                cipher.decryptText(
                                    own.organisationId,
                                    MemberEmploymentCiphertextSource.payrollContext(id),
                                    it,
                                )
                            },
                        fromDate = checkNotNull(employment.fromDate),
                        toDate = employment.toDate,
                    ),
                    checkNotNull(employment.createdAt).toInstant(),
                    employment.endedAt?.toInstant(),
                )
            }

    private fun documents(own: Subject): List<HeldDocument> =
        dsl
            .selectFrom(MEMBER_DOCUMENT)
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_DOCUMENT.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_DOCUMENT.ID)
            .fetch { row ->
                val status = MemberDocumentStatus.valueOf(checkNotNull(row.status))
                HeldDocument(
                    MemberDocumentType.valueOf(checkNotNull(row.documentType)),
                    status,
                    row.paymentReference,
                    row.expiresOn,
                    checkNotNull(row.createdAt).toInstant(),
                    // An ended row is not written again, so its last update is when it ended.
                    row.updatedAt?.toInstant().takeIf { status !in UNENDED },
                )
            }

    private fun changes(own: Subject): List<HeldChange> =
        dsl
            .selectFrom(MEMBER_REVISION)
            .where(MEMBER_REVISION.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_REVISION.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_REVISION.ID)
            .fetch { row ->
                HeldChange(
                    checkNotNull(row.sections).map { ChangeSection.valueOf(checkNotNull(it)) },
                    MemberRevisionStatus.valueOf(checkNotNull(row.status)),
                    checkNotNull(row.createdAt).toInstant(),
                    row.decidedAt?.toInstant(),
                    row.decisionReason,
                    values(own.organisationId, row),
                )
            }

    /**
     * The subject's side of other members' changes. Their values are sealed, so every change with
     * signatories is opened, as an erasure does.
     */
    private fun signatoryChanges(own: Subject): List<HeldSignatoryChange> =
        dsl
            .selectFrom(MEMBER_REVISION)
            .where(MEMBER_REVISION.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_REVISION.MEMBER_ID.ne(own.memberId))
            .and(
                MEMBER_REVISION.SECTIONS.contains(
                    arrayOf<String?>(ChangeSection.SIGNATORIES.name),
                ),
            ).orderBy(MEMBER_REVISION.ID)
            .fetch()
            .mapNotNull { row ->
                val change = values(own.organisationId, row)?.signatories
                val old = change?.before?.roleOf(own.memberId)
                val new = change?.after?.roleOf(own.memberId)
                if (old == null && new == null) {
                    null
                } else {
                    HeldSignatoryChange(
                        checkNotNull(row.memberId),
                        MemberRevisionStatus.valueOf(checkNotNull(row.status)),
                        checkNotNull(row.createdAt).toInstant(),
                        row.decidedAt?.toInstant(),
                        old,
                        new,
                    )
                }
            }

    private fun SignatoryValues.roleOf(memberId: UUID): String? =
        signatories.firstOrNull { it.memberId == memberId }?.role

    /** The values of a change, or null once its member is erased. */
    private fun values(
        organisationId: UUID,
        row: MemberRevisionRecord,
    ): MemberChangePayload? =
        cipher
            .decryptText(
                organisationId,
                MemberRevisionCiphertextSource.payloadContext(checkNotNull(row.id)),
                checkNotNull(row.payloadEnc),
            ).takeIf { it.isNotEmpty() }
            ?.let(MemberChangePayloadCodec::decode)

    private fun acknowledgements(own: Subject): List<HeldAcknowledgement> =
        acknowledgements.allOfMember(own.organisationId, own.memberId).map {
            HeldAcknowledgement(
                it.purpose,
                it.status,
                it.method,
                it.requestedAt,
                it.expiresAt,
                it.decidedAt,
            )
        }

    private fun kycReviews(own: Subject): List<HeldKycReview> =
        dsl
            .selectFrom(KYC_REVIEW)
            .where(KYC_REVIEW.ORGANISATION_ID.eq(own.organisationId))
            .and(KYC_REVIEW.MEMBER_ID.eq(own.memberId))
            .orderBy(KYC_REVIEW.ID)
            .fetch { row ->
                HeldKycReview(
                    checkNotNull(row.dueOn),
                    KycReviewStatus.valueOf(checkNotNull(row.status)),
                    row.completedOn,
                    row.outcome?.let(KycReviewOutcome::valueOf),
                    row.returnReason,
                    checkNotNull(row.createdAt).toInstant(),
                )
            }

    private fun statusRequests(own: Subject): List<HeldStatusRequest> =
        dsl
            .selectFrom(MEMBER_STATUS_REQUEST)
            .where(MEMBER_STATUS_REQUEST.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_STATUS_REQUEST.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_STATUS_REQUEST.ID)
            .fetch { row ->
                HeldStatusRequest(
                    MemberStatusChangeKind.valueOf(checkNotNull(row.kind)),
                    MemberStatusRequestStatus.valueOf(checkNotNull(row.status)),
                    checkNotNull(row.reason),
                    checkNotNull(row.createdAt).toInstant(),
                    row.decidedAt?.toInstant(),
                    row.decisionReason,
                )
            }

    private fun exits(own: Subject): List<HeldExit> {
        val dropped = droppedCancellations(own)
        return dsl
            .selectFrom(MEMBER_EXIT)
            .where(MEMBER_EXIT.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_EXIT.MEMBER_ID.eq(own.memberId))
            .orderBy(MEMBER_EXIT.ID)
            .fetch { row ->
                HeldExit(
                    checkNotNull(row.exitKind),
                    checkNotNull(row.status),
                    checkNotNull(row.noticeGivenOn),
                    checkNotNull(row.effectiveOn),
                    checkNotNull(row.previousStatus),
                    row.resolutionReference,
                    row.withdrawalReason,
                    checkNotNull(row.createdAt).toInstant(),
                    row.decidedAt?.toInstant(),
                    dropped[row.id].orEmpty(),
                )
            }
    }

    private fun droppedCancellations(own: Subject): Map<UUID?, List<HeldDroppedCancellation>> {
        val table = MEMBER_EXIT_DROPPED_CANCELLATION
        return dsl
            .selectFrom(table)
            .where(table.ORGANISATION_ID.eq(own.organisationId))
            .and(table.MEMBER_ID.eq(own.memberId))
            .orderBy(table.ID)
            .fetch()
            .groupBy({ it.memberExitId }) { row ->
                HeldDroppedCancellation(
                    checkNotNull(row.outcome),
                    row.requestReason,
                    checkNotNull(row.requestedAt).toInstant(),
                    row.rejectionReason,
                    checkNotNull(row.decidedAt).toInstant(),
                )
            }
    }

    /** The rows whose [of] is the subject; the other column is the other side. */
    private fun signings(
        own: Subject,
        of: TableField<*, UUID?>,
    ): List<HeldSigning> =
        dsl
            .selectFrom(MEMBER_SIGNATORY)
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(own.organisationId))
            .and(of.eq(own.memberId))
            .orderBy(MEMBER_SIGNATORY.ID)
            .fetch { row ->
                val member = checkNotNull(row.memberId)
                val signatory = checkNotNull(row.signatoryMemberId)
                HeldSigning(
                    if (member == own.memberId) signatory else member,
                    checkNotNull(row.role),
                    checkNotNull(row.createdAt).toInstant(),
                    row.endedAt?.toInstant(),
                )
            }

    private fun statusHistory(own: Subject): List<HeldStatusChange> =
        dsl
            .select(MEMBER_TRANSITION_LOG.asterisk(), MEMBER_TRANSITION_REASON.REASON)
            .from(MEMBER_TRANSITION_LOG)
            .leftJoin(MEMBER_TRANSITION_REASON)
            .on(
                MEMBER_TRANSITION_REASON.ORGANISATION_ID.eq(MEMBER_TRANSITION_LOG.ORGANISATION_ID),
                MEMBER_TRANSITION_REASON.MEMBER_TRANSITION_LOG_ID.eq(MEMBER_TRANSITION_LOG.ID),
            ).where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(own.organisationId))
            .and(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(own.memberId))
            .orderBy(MEMBER_TRANSITION_LOG.ID)
            .fetch { record ->
                val row = record.into(MEMBER_TRANSITION_LOG)
                HeldStatusChange(
                    checkNotNull(row.transitionName),
                    checkNotNull(row.statusFrom),
                    checkNotNull(row.statusTo),
                    checkNotNull(row.createdAt).toInstant(),
                    record[MEMBER_TRANSITION_REASON.REASON],
                )
            }
}
