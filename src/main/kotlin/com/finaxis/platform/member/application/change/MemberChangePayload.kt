package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.RelatedParty
import java.time.LocalDate
import java.util.UUID

/**
 * The old and new values of each section of a proposed change (`member_revision.payload_enc`).
 *
 * **This is a stored format**: rows sealed by an earlier release are read by a later one, so a
 * property is never renamed or removed here or in [MemberPerson], [MemberAddress],
 * [RelatedParty] and [DocumentReplacement]; a new one is optional.
 * `MemberChangePayloadCodecTests` pins the names.
 *
 * Personal data: never logged, audited or returned by a mutation (ADR 0062 P11).
 */
data class MemberChangePayload(
    val version: Int = VERSION,
    val homeBranch: SectionChange<UUID>? = null,
    val identity: SectionChange<IdentityValues>? = null,
    val addresses: SectionChange<List<MemberAddress>>? = null,
    val language: SectionChange<String>? = null,
    val identifiers: SectionChange<List<IdentifierValues>>? = null,
    val relatedParties: SectionChange<List<RelatedParty>>? = null,
    val employments: SectionChange<List<EmploymentValues>>? = null,
    val signatories: SectionChange<SignatoryValues>? = null,
    /** The member's documents each proposed file replaces, as its proposer named them. */
    val documentReplacements: List<DocumentReplacement> = emptyList(),
) {
    override fun toString(): String = "MemberChangePayload([redacted])"

    /** The ids the proposed files [documentIds] replace. */
    fun replacedBy(documentIds: Collection<UUID>): Set<UUID> =
        documentReplacements
            .filter { it.documentId in documentIds }
            .flatMap { it.replaces }
            .toSet()

    /**
     * This payload once the proposed files [removed] are gone and [added] names what it
     * replaces, if anything.
     */
    fun withReplacements(
        removed: Collection<UUID>,
        added: DocumentReplacement? = null,
    ): MemberChangePayload =
        copy(
            documentReplacements =
                documentReplacements.filterNot { it.documentId in removed } +
                    listOfNotNull(added?.takeIf { it.replaces.isNotEmpty() }),
        )

    /**
     * This payload with [role] as the role of [memberId] on both sides of the signatories, or
     * null when neither side gives them another role.
     */
    fun withSignatoryRole(
        memberId: UUID,
        role: String,
    ): MemberChangePayload? {
        val change = signatories ?: return null

        fun SignatoryValues.redacted() =
            copy(
                signatories =
                    signatories.map {
                        if (it.memberId == memberId) it.copy(role = role) else it
                    },
            )
        val redacted = SectionChange(change.before.redacted(), change.after.redacted())
        return copy(signatories = redacted).takeIf { redacted != change }
    }

    /** The sections stated, in their order; [documents] adds the one that holds no value. */
    fun sections(documents: Boolean): List<ChangeSection> =
        listOfNotNull(
            ChangeSection.HOME_BRANCH.takeIf { homeBranch != null },
            ChangeSection.IDENTITY.takeIf { identity != null },
            ChangeSection.ADDRESSES.takeIf { addresses != null },
            ChangeSection.LANGUAGE.takeIf { language != null },
            ChangeSection.IDENTIFIERS.takeIf { identifiers != null },
            ChangeSection.RELATED_PARTIES.takeIf { relatedParties != null },
            ChangeSection.EMPLOYMENT.takeIf { employments != null },
            ChangeSection.SIGNATORIES.takeIf { signatories != null },
            ChangeSection.DOCUMENTS.takeIf { documents },
        )

    /** The format of this class. */
    companion object {
        /** The current version of the stored format. */
        const val VERSION = 1
    }
}

/** A proposed file and the current documents of the same type it is to replace. */
data class DocumentReplacement(
    val documentId: UUID,
    val replaces: List<UUID>,
)

/** One section as the member held it at proposal, and as it is to be. */
data class SectionChange<T>(
    val before: T,
    val after: T,
)

/** An individual's personal details, or an entity's [name]. */
data class IdentityValues(
    val name: String?,
    val person: MemberPerson?,
) {
    override fun toString(): String = "IdentityValues([redacted])"
}

/** An identifier in its normalised form. */
data class IdentifierValues(
    val type: IdentifierType,
    val value: String,
    val expiresOn: LocalDate?,
) {
    override fun toString(): String = "IdentifierValues(type=$type, [redacted])"
}

/** An employment in its normalised form. */
data class EmploymentValues(
    val employerId: UUID,
    val payrollNumber: String?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    override fun toString(): String = "EmploymentValues(employerId=$employerId, [redacted])"
}

/** A mandate rule and who signs under it. */
data class SignatoryValues(
    val mandateRule: MandateRule?,
    val signatories: List<SignatoryValue>,
)

/** One signatory. The role is free text about a person. */
data class SignatoryValue(
    val memberId: UUID,
    val role: String,
) {
    override fun toString(): String = "SignatoryValue(member=$memberId)"
}
