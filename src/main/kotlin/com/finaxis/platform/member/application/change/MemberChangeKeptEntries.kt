package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.RelatedParty
import org.springframework.stereotype.Component
import java.util.UUID

private const val MAX_IDENTIFIERS = 6
private const val MAX_PARTIES = 20
private const val MAX_EMPLOYMENTS = 20

/** The current related party [id] as it is to be; a hidden value left out stays as it is held. */
data class AmendedParty(
    val id: UUID,
    val party: RelatedParty,
)

/**
 * The current employment [id] as it is to be. A payroll number left out stays as it is held while
 * the employer is the same, unless [removesPayrollNumber].
 */
data class AmendedEmployment(
    val id: UUID,
    val employment: MemberEmploymentInput,
    val removesPayrollNumber: Boolean,
)

/**
 * The entries a section leaves as they are, by the id its read gives them, so that a proposer who
 * sees a value masked does not have to type it again. Null or empty: the section names none.
 */
data class KeptEntries(
    val identifiers: List<UUID>? = null,
    val relatedParties: List<UUID>? = null,
    val amendedParties: List<AmendedParty>? = null,
    val employments: List<UUID>? = null,
    val amendedEmployments: List<AmendedEmployment>? = null,
)

/** Puts the entries a proposal keeps beside those it states. */
@Component
class MemberChangeKeptEntries(
    private val held: MemberHeldSections,
) {
    /**
     * [proposal] with each amended, then each kept entry as the locked [member] holds it, after the
     * stated ones, so a refusal still names a stated entry by its own position. An id the member
     * does not currently hold in that section, or named twice, is refused.
     */
    fun resolve(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): MemberChangeProposal {
        val kept = proposal.kept
        val organisationId = member.organisationId
        return proposal.copy(
            identifiers =
                combined(
                    proposal.identifiers,
                    kept.identifiers,
                    Section("identifiers", "kept_identifier_ids", MAX_IDENTIFIERS),
                ) {
                    held.identifiers.current(organisationId, member.id).associate {
                        it.id to MemberIdentifierInput(it.type, it.value, it.expiresOn)
                    }
                },
            relatedParties = relatedParties(member, proposal),
            employments = employments(member, proposal),
        )
    }

    private fun relatedParties(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): List<RelatedParty>? {
        val amended = proposal.kept.amendedParties.orEmpty()
        val current by lazy {
            held.relatedParties
                .current(member.organisationId, member.id)
                .associate { it.id to it.party }
        }
        val changed =
            heldEntries(amended.map { it.id }, "amended_related_parties") { current }
                .zip(amended) { party, (_, stated) -> stated.keepingFrom(party) }
        return combined(
            proposal.relatedParties.with(changed),
            proposal.kept.relatedParties,
            Section("related_parties", "kept_related_party_ids", MAX_PARTIES),
        ) { current - amended.map { it.id }.toSet() }
    }

    private fun employments(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): List<MemberEmploymentInput>? {
        val amended = proposal.kept.amendedEmployments.orEmpty()
        val current by lazy {
            held.employments.current(member.organisationId, member.id).associate {
                it.id to
                    MemberEmploymentInput(it.employerId, it.payrollNumber, it.fromDate, it.toDate)
            }
        }
        val changed =
            heldEntries(amended.map { it.id }, "amended_employments") { current }
                .zip(amended) { employment, stated -> stated.keepingFrom(employment) }
        return combined(
            proposal.employments.with(changed),
            proposal.kept.employments,
            Section("employments", "kept_employment_ids", MAX_EMPLOYMENTS),
        ) { current - amended.map { it.id }.toSet() }
    }

    private fun <T : Any> combined(
        stated: List<T>?,
        kept: List<UUID>?,
        section: Section,
        current: () -> Map<UUID, T>,
    ): List<T>? {
        val all = stated.with(heldEntries(kept.orEmpty(), section.keptField, current))
        if (all != null && all.size > section.maximum) {
            refuse(
                MemberErrors.TOO_MANY_ENTRIES,
                "The entries stated and kept are more than the section holds.",
                section.field,
            )
        }
        return all
    }

    /** The section with [entries] after what it states; null while neither names any. */
    private fun <T> List<T>?.with(entries: List<T>): List<T>? =
        if (entries.isEmpty()) this else orEmpty() + entries

    /** The held entry each of [ids] names, which the request lists in [field]. */
    private fun <T : Any> heldEntries(
        ids: List<UUID>,
        field: String,
        current: () -> Map<UUID, T>,
    ): List<T> {
        val rows = if (ids.isEmpty()) emptyMap() else current()
        return ids.mapIndexed { position, id ->
            rows[id].takeIf { ids.indexOf(id) == position } ?: refuseUnknown("$field[$position]")
        }
    }

    private fun refuseUnknown(field: String): Nothing =
        refuse(
            MemberErrors.KEPT_ENTRY_UNKNOWN,
            "An entry to keep or change is not one the member holds, or is named twice.",
            field,
        )

    private fun refuse(
        code: String,
        detail: String,
        field: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

    /** How a request names a section and its kept ids, and the most entries it holds. */
    private data class Section(
        val field: String,
        val keptField: String,
        val maximum: Int,
    )
}

/** This entry with each hidden value it leaves out as [held] has it. */
private fun RelatedParty.keepingFrom(held: RelatedParty) =
    copy(
        contact = contact ?: held.contact,
        guardianContact = guardianContact ?: held.guardianContact.takeIf { guardianName != null },
        identificationNumber =
            identificationNumber
                ?: held.identificationNumber.takeIf {
                    identificationType == held.identificationType
                },
    )

/** This employment with the payroll number [held] has where it names none and removes none. */
private fun AmendedEmployment.keepingFrom(held: MemberEmploymentInput): MemberEmploymentInput {
    val keeps = !removesPayrollNumber && employment.employerId == held.employerId
    return employment.copy(
        payrollNumber = employment.payrollNumber ?: held.payrollNumber.takeIf { keeps },
    )
}
